package ru.student.reviewparser.collector;

import io.micrometer.core.instrument.Timer;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.source.ExecutorStatusLogger;
import ru.student.reviewparser.tracing.ReviewTracing;
import ru.student.reviewparser.tracing.ReviewTracing.Outcome;
import ru.student.reviewparser.tracing.ReviewTracing.Stage;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class ReviewCollectionService
        implements AutoCloseable {

    private static final Logger LOGGER =
            Logger.getLogger(
                    ReviewCollectionService.class.getName()
            );

    private static final int WORKER_COUNT = 4;
    private static final int QUEUE_CAPACITY = 8;

    private static final int MAX_ASYNC_COLLECTIONS =
            WORKER_COUNT + QUEUE_CAPACITY;

    private final ReviewCollector collector;
    private final Supplier<List<CollectionTarget>>
            registeredSources;
    private final ResultWriter resultWriter;
    private final ParserMetrics metrics;
    private final ReviewTracing tracing;

    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService scheduler;
    private final ScheduledExecutorService delayScheduler;
    private final ExecutorStatusLogger statusLogger;

    private final Object stateLock = new Object();
    private final Object persistenceLock = new Object();

    private final Map<Long, String> collectionStatuses =
            new LinkedHashMap<>();

    private final Map<Long, AsyncCollectionTask> asyncCollections =
            new LinkedHashMap<>();

    private boolean closed;

    public ReviewCollectionService(
            ReviewCollector collector,
            Supplier<List<CollectionTarget>> registeredSources,
            ResultWriter resultWriter,
            ParserMetrics metrics,
            long scheduleIntervalSeconds,
            long statusLogIntervalSeconds
    ) {
        this(
                collector,
                registeredSources,
                resultWriter,
                metrics,
                scheduleIntervalSeconds,
                statusLogIntervalSeconds,
                ReviewTracing.disabled()
        );
    }

    public ReviewCollectionService(
            ReviewCollector collector,
            Supplier<List<CollectionTarget>> registeredSources,
            ResultWriter resultWriter,
            ParserMetrics metrics,
            long scheduleIntervalSeconds,
            long statusLogIntervalSeconds,
            ReviewTracing tracing
    ) {
        this.collector = Objects.requireNonNull(collector);
        this.registeredSources =
                Objects.requireNonNull(registeredSources);
        this.resultWriter =
                Objects.requireNonNull(resultWriter);
        this.metrics = metrics;
        this.tracing = Objects.requireNonNull(tracing);

        if (scheduleIntervalSeconds < 0) {
            throw new IllegalArgumentException(
                    "Schedule interval cannot be negative"
            );
        }

        AtomicInteger threadNumber = new AtomicInteger();

        this.executor = new ThreadPoolExecutor(
                WORKER_COUNT,
                WORKER_COUNT,
                1,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                task -> new Thread(
                        task,
                        "review-worker-" + threadNumber.incrementAndGet()
                ),
                new ThreadPoolExecutor.AbortPolicy()
        );

        this.executor.allowCoreThreadTimeOut(true);

        this.statusLogger = new ExecutorStatusLogger(
                executor,
                statusLogIntervalSeconds
        );

        if (metrics != null) {
            metrics.bindExecutor(executor);
        }

        this.delayScheduler =
                Executors.newSingleThreadScheduledExecutor(
                        task -> new Thread(
                                task,
                                "review-delay-scheduler"
                        )
                );

        if (scheduleIntervalSeconds > 0) {
            this.scheduler =
                    Executors.newSingleThreadScheduledExecutor(
                            task -> new Thread(
                                    task,
                                    "review-scheduler"
                            )
                    );

            scheduler.scheduleWithFixedDelay(
                    this::runScheduledCollections,
                    scheduleIntervalSeconds,
                    scheduleIntervalSeconds,
                    TimeUnit.SECONDS
            );
        } else {
            this.scheduler = null;
        }

        this.statusLogger.start();
    }

    private void runScheduledCollections() {
        try {
            for (CollectionTarget target
                    : registeredSources.get()) {

                synchronized (stateLock) {
                    if (closed) {
                        return;
                    }

                    if (isCollectionActive(target.id())) {
                        continue;
                    }
                }

                try {
                    collectAsync(target, true);

                } catch (RejectedExecutionException exception) {
                    LOGGER.log(
                            Level.WARNING,
                            "Scheduled collection rejected for source "
                                    + target.id(),
                            exception
                    );

                } catch (RuntimeException exception) {
                    LOGGER.log(
                            Level.WARNING,
                            "Could not schedule source "
                                    + target.id(),
                            exception
                    );
                }
            }

        } catch (RuntimeException exception) {
            LOGGER.log(
                    Level.SEVERE,
                    "Scheduled collection cycle failed",
                    exception
            );
        }
    }

    public void collectSynchronously(
            CollectionTarget target
    ) throws IOException, InterruptedException {

        Objects.requireNonNull(target);

        synchronized (stateLock) {
            if (closed) {
                tracing.start("review.collection")
                        .finish(Outcome.REJECTED);

                throw new RejectedExecutionException(
                        "Collection service is shutting down"
                );
            }

            if (isCollectionActive(target.id())) {
                throw new IllegalStateException(
                        "Collection is already active for source "
                                + target.id()
                );
            }

            collectionStatuses.put(target.id(), "RUNNING");
        }

        Stage collectionStage =
                tracing.start("review.collection");

        try (var scope = collectionStage.openScope()) {

            boolean successful = executeCollection(target);

            collectionStage.finish(
                    successful
                            ? Outcome.SUCCESS
                            : Outcome.CANCELLED
            );

        } catch (InterruptedException exception) {
            markFailed(target.id());
            collectionStage.finish(Outcome.CANCELLED);
            throw exception;

        } catch (IOException | RuntimeException exception) {
            markFailed(target.id());
            collectionStage.fail(exception);
            throw exception;

        } catch (Error error) {
            collectionStage.fail(error);
            throw error;
        }
    }

    public void collectAsync(CollectionTarget target) {
        collectAsync(target, false);
    }

    private void collectAsync(
            CollectionTarget target,
            boolean scheduled
    ) {
        Objects.requireNonNull(target);

        synchronized (stateLock) {
            if (closed) {
                startCollectionStage(scheduled)
                        .finish(Outcome.REJECTED);

                throw new RejectedExecutionException(
                        "Collection service is shutting down"
                );
            }

            if (isCollectionActive(target.id())) {
                return;
            }

            Stage collectionStage =
                    startCollectionStage(scheduled);

            if (asyncCollections.size() >= MAX_ASYNC_COLLECTIONS) {
                collectionStatuses.put(target.id(), "FAILED");

                collectionStage.finish(Outcome.REJECTED);

                throw new RejectedExecutionException(
                        "Collection service is busy"
                );
            }

            collectionStatuses.put(target.id(), "QUEUED");

            AsyncCollectionTask task =
                    createAsyncCollectionTask(
                            target,
                            collectionStage
                    );

            asyncCollections.put(target.id(), task);

            try {
                executor.execute(task);

            } catch (RejectedExecutionException exception) {
                task.reject();
                throw exception;
            }
        }
    }

    private Stage startCollectionStage(boolean scheduled) {
        return scheduled
                ? tracing.startRoot(
                "review.collection.scheduled"
        )
                : tracing.start("review.collection");
    }

    private AsyncCollectionTask createAsyncCollectionTask(
            CollectionTarget target,
            Stage collectionStage
    ) {
        return new AsyncCollectionTask(
                target.id(),
                target.url(),
                collector,
                executor,
                delayScheduler,
                stateLock,
                metrics,
                new AsyncCollectionTask.Callbacks() {

                    @Override
                    public void onStarted() {
                        collectionStatuses.put(
                                target.id(),
                                "RUNNING"
                        );
                    }

                    @Override
                    public void store(
                            List<ParsedReview> reviews
                    ) throws IOException {

                        storeReviews(target.id(), reviews);
                    }

                    @Override
                    public void onFinished(boolean successful) {
                        asyncCollections.remove(target.id());

                        collectionStatuses.put(
                                target.id(),
                                successful && !closed
                                        ? "COMPLETED"
                                        : "FAILED"
                        );
                    }
                },
                collectionStage
        );
    }

    /**
     * Must be called while holding stateLock.
     */
    private boolean isCollectionActive(long sourceId) {
        String status = collectionStatuses.get(sourceId);

        return "QUEUED".equals(status)
                || "RUNNING".equals(status);
    }

    private boolean executeCollection(
            CollectionTarget target
    ) throws IOException, InterruptedException {

        Timer.Sample sample =
                metrics == null ? null : metrics.startCollection();

        boolean successful = false;

        try {
            List<ParsedReview> reviews =
                    collector.collectFromObject(
                            Long.toString(target.id()),
                            target.url()
                    );

            storeReviews(target.id(), reviews);

            synchronized (stateLock) {
                successful = !closed;

                collectionStatuses.put(
                        target.id(),
                        successful ? "COMPLETED" : "FAILED"
                );
            }

        } finally {
            if (metrics != null) {
                metrics.finishCollection(sample, successful);
            }
        }

        return successful;
    }

    private void storeReviews(
            long sourceId,
            List<ParsedReview> reviews
    ) throws IOException {

        Stage saveStage =
                tracing.start("review.collection.save");

        boolean saved = false;
        Throwable failure = null;

        try (var scope = saveStage.openScope()) {

            List<ParsedReview> snapshot =
                    List.copyOf(reviews);

            synchronized (persistenceLock) {
                synchronized (stateLock) {
                    if (closed) {
                        return;
                    }
                }

                resultWriter.replace(sourceId, snapshot);

                saved = true;
            }

        } catch (IOException | RuntimeException | Error exception) {
            failure = exception;
            throw exception;

        } finally {
            if (failure != null) {
                saveStage.fail(failure);
            } else {
                saveStage.finish(
                        saved
                                ? Outcome.SUCCESS
                                : Outcome.CANCELLED
                );
            }
        }
    }

    private void markFailed(long sourceId) {
        synchronized (stateLock) {
            collectionStatuses.put(sourceId, "FAILED");
        }
    }

    public String findCollectionStatus(long sourceId) {
        synchronized (stateLock) {
            return collectionStatuses.get(sourceId);
        }
    }

    @Override
    public void close() {
        // Always acquire persistenceLock before stateLock
        // when both locks are required.
        synchronized (persistenceLock) {
            synchronized (stateLock) {
                if (closed) {
                    return;
                }

                closed = true;

                statusLogger.close();

                if (scheduler != null) {
                    scheduler.shutdownNow();
                }

                delayScheduler.shutdownNow();
                executor.shutdownNow();

                for (AsyncCollectionTask task :
                        List.copyOf(asyncCollections.values())) {

                    task.cancel();
                }

                collectionStatuses.replaceAll((id, status) ->
                        "QUEUED".equals(status) || "RUNNING".equals(status)
                                ? "FAILED"
                                : status
                );
            }
        }

        // Wait outside both locks so workers can finish.
        try {
            if (scheduler != null
                    && !scheduler.awaitTermination(
                    2, TimeUnit.SECONDS
            )) {
                LOGGER.warning(
                        "Collection scheduler did not stop within 2 seconds"
                );
            }

            if (!delayScheduler.awaitTermination(
                    2, TimeUnit.SECONDS
            )) {
                LOGGER.warning(
                        "Collection delay scheduler did not stop within 2 seconds"
                );
            }

            if (!executor.awaitTermination(
                    2, TimeUnit.SECONDS
            )) {
                LOGGER.warning(
                        "Collection executor did not stop within 2 seconds"
                );
            }

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            LOGGER.warning(
                    "Interrupted while stopping collection service"
            );
        }
    }

    public record CollectionTarget(
            long id,
            String url
    ) {
        public CollectionTarget {
            Objects.requireNonNull(url);
        }
    }

    @FunctionalInterface
    public interface ResultWriter {

        void replace(
                long sourceId,
                List<ParsedReview> reviews
        ) throws IOException;
    }
}