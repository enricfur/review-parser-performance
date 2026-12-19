package ru.student.reviewparser.source;

import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import ru.student.reviewparser.collector.ReviewCollector;
import ru.student.reviewparser.collector.ReviewStorage;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;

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
import java.util.logging.Level;
import java.util.logging.Logger;

public class SourceService {

    private static final Logger LOGGER =
            Logger.getLogger(SourceService.class.getName());

    private static final int WORKER_COUNT = 4;
    private static final int QUEUE_CAPACITY = 8;

    private static final int MAX_ASYNC_COLLECTIONS =
            WORKER_COUNT + QUEUE_CAPACITY;

    private final SourceRegistry registry;
    private final ReviewCollector collector;
    private final ReviewSnapshotStore reviewSnapshots;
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

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector
    ) {
        this(registry, collector, 0, null);
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds
    ) {
        this(registry, collector, scheduleIntervalSeconds, null);
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds,
            ReviewStorage reviewStorage
    ) {
        this(
                registry,
                collector,
                scheduleIntervalSeconds,
                reviewStorage,
                null
        );
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds,
            ReviewStorage reviewStorage,
            ParserMetrics metrics
    ) {
        this(
                registry,
                collector,
                scheduleIntervalSeconds,
                reviewStorage,
                metrics,
                ExecutorStatusLogger.DEFAULT_INTERVAL_SECONDS
        );
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds,
            ReviewStorage reviewStorage,
            ParserMetrics metrics,
            long statusLogIntervalSeconds
    ) {
        this.registry = Objects.requireNonNull(registry);
        this.collector = Objects.requireNonNull(collector);
        this.metrics = metrics;

        if (scheduleIntervalSeconds < 0) {
            throw new IllegalArgumentException(
                    "Schedule interval cannot be negative"
            );
        }

        this.reviewSnapshots =
                new ReviewSnapshotStore(reviewStorage);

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
            for (SourceRegistry.Source source : registry.findAll()) {
                synchronized (stateLock) {
                    if (closed) {
                        return;
                    }

                    if (isCollectionActive(source.id())) {
                        continue;
                    }
                }

                try {
                    registerAndCollectAsync(source.url());

                } catch (RejectedExecutionException exception) {
                    LOGGER.log(
                            Level.WARNING,
                            "Scheduled collection rejected for source "
                                    + source.id(),
                            exception
                    );

                } catch (RuntimeException exception) {
                    LOGGER.log(
                            Level.WARNING,
                            "Could not schedule source "
                                    + source.id(),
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

    public SourceRegistry.Source registerAndCollect(
            String url
    ) throws IOException, InterruptedException {

        SourceRegistry.Source source = registry.register(url);

        synchronized (stateLock) {
            if (closed) {
                throw new RejectedExecutionException(
                        "Collection service is shutting down"
                );
            }

            if (isCollectionActive(source.id())) {
                throw new IllegalStateException(
                        "Collection is already active for source "
                                + source.id()
                );
            }

            collectionStatuses.put(source.id(), "RUNNING");
        }

        try {
            executeCollection(source);

        } catch (IOException | InterruptedException exception) {
            markFailed(source.id());
            throw exception;

        } catch (RuntimeException exception) {
            markFailed(source.id());
            throw exception;
        }

        return source;
    }

    public SourceRegistry.Source registerAndCollectAsync(
            String url
    ) {
        SourceRegistry.Source source = registry.register(url);

        synchronized (stateLock) {
            if (closed) {
                throw new RejectedExecutionException(
                        "Collection service is shutting down"
                );
            }

            if (isCollectionActive(source.id())) {
                return source;
            }

            if (asyncCollections.size() >= MAX_ASYNC_COLLECTIONS) {
                collectionStatuses.put(source.id(), "FAILED");

                throw new RejectedExecutionException(
                        "Collection service is busy"
                );
            }

            collectionStatuses.put(source.id(), "QUEUED");

            AsyncCollectionTask task =
                    createAsyncCollectionTask(source);

            asyncCollections.put(source.id(), task);

            try {
                executor.execute(task);

            } catch (RejectedExecutionException exception) {
                task.cancel();
                throw exception;
            }
        }

        return source;
    }

    private AsyncCollectionTask createAsyncCollectionTask(
            SourceRegistry.Source source
    ) {
        return new AsyncCollectionTask(
                source,
                collector,
                executor,
                delayScheduler,
                stateLock,
                metrics,
                new AsyncCollectionTask.Callbacks() {

                    @Override
                    public void onStarted() {
                        collectionStatuses.put(
                                source.id(),
                                "RUNNING"
                        );
                    }

                    @Override
                    public void store(
                            List<ParsedReview> reviews
                    ) throws IOException {

                        storeReviews(source, reviews);
                    }

                    @Override
                    public void onFinished(boolean successful) {
                        asyncCollections.remove(source.id());

                        collectionStatuses.put(
                                source.id(),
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
            SourceRegistry.Source source
    ) throws IOException, InterruptedException {

        Timer.Sample sample =
                metrics == null ? null : metrics.startCollection();

        boolean successful = false;

        try {
            List<ParsedReview> reviews =
                    collector.collectFromObject(
                            Long.toString(source.id()),
                            source.url()
                    );

            storeReviews(source, reviews);

            synchronized (stateLock) {
                successful = !closed;

                collectionStatuses.put(
                        source.id(),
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
            SourceRegistry.Source source,
            List<ParsedReview> reviews
    ) throws IOException {

        List<ParsedReview> snapshot = List.copyOf(reviews);

        synchronized (persistenceLock) {
            synchronized (stateLock) {
                if (closed) {
                    return;
                }
            }

            reviewSnapshots.replace(source.id(), snapshot);
        }
    }

    private void markFailed(long sourceId) {
        synchronized (stateLock) {
            collectionStatuses.put(sourceId, "FAILED");
        }
    }

    public String findCollectionStatus(long sourceId) {
        if (registry.findById(sourceId) == null) {
            throw new IllegalArgumentException(
                    "Unknown source ID: " + sourceId
            );
        }

        synchronized (stateLock) {
            return collectionStatuses.get(sourceId);
        }
    }

    public List<SourceRegistry.Source> findAllSources() {
        return registry.findAll();
    }

    public List<ParsedReview> findAllReviews() {
        return reviewSnapshots.findAll();
    }

    public List<ParsedReview> findReviewsBySource(
            long sourceId
    ) {
        if (registry.findById(sourceId) == null) {
            throw new IllegalArgumentException(
                    "Unknown source ID: " + sourceId
            );
        }

        return reviewSnapshots.findBySource(sourceId);
    }

    @PreDestroy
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
}
