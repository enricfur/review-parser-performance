package ru.student.reviewparser.collector;

import io.micrometer.core.instrument.Timer;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.source.ExecutorStatusLogger;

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
        this.collector = Objects.requireNonNull(collector);
        this.registeredSources =
                Objects.requireNonNull(registeredSources);
        this.resultWriter =
                Objects.requireNonNull(resultWriter);
        this.metrics = metrics;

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
                    collectAsync(target);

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

        try {
            executeCollection(target);

        } catch (IOException | InterruptedException exception) {
            markFailed(target.id());
            throw exception;

        } catch (RuntimeException exception) {
            markFailed(target.id());
            throw exception;
        }
    }

    public void collectAsync(CollectionTarget target) {
        Objects.requireNonNull(target);

        synchronized (stateLock) {
            if (closed) {
                throw new RejectedExecutionException(
                        "Collection service is shutting down"
                );
            }

            if (isCollectionActive(target.id())) {
                return;
            }

            if (asyncCollections.size() >= MAX_ASYNC_COLLECTIONS) {
                collectionStatuses.put(target.id(), "FAILED");

                throw new RejectedExecutionException(
                        "Collection service is busy"
                );
            }

            collectionStatuses.put(target.id(), "QUEUED");

            AsyncCollectionTask task =
                    createAsyncCollectionTask(target);

            asyncCollections.put(target.id(), task);

            try {
                executor.execute(task);

            } catch (RejectedExecutionException exception) {
                task.cancel();
                throw exception;
            }
        }
    }

    private AsyncCollectionTask createAsyncCollectionTask(
            CollectionTarget target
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
                }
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

    private void executeCollection(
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
    }

    private void storeReviews(
            long sourceId,
            List<ParsedReview> reviews
    ) throws IOException {

        List<ParsedReview> snapshot = List.copyOf(reviews);

        synchronized (persistenceLock) {
            synchronized (stateLock) {
                if (closed) {
                    return;
                }
            }

            resultWriter.replace(sourceId, snapshot);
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
