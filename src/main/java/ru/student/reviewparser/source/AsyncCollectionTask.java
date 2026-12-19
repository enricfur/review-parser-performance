package ru.student.reviewparser.source;

import io.micrometer.core.instrument.Timer;
import ru.student.reviewparser.collector.CollectionStep;
import ru.student.reviewparser.collector.ReviewCollector;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

final class AsyncCollectionTask implements Runnable {

    private static final Logger LOGGER =
            Logger.getLogger(AsyncCollectionTask.class.getName());

    private static final long DISPATCH_RETRY_MILLIS = 10;

    private final SourceRegistry.Source source;
    private final ReviewCollector collector;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService delayScheduler;
    private final Object stateLock;
    private final ParserMetrics metrics;
    private final Callbacks callbacks;

    private CollectionStep nextStep;
    private Timer.Sample sample;

    private boolean started;
    private boolean finished;

    AsyncCollectionTask(
            SourceRegistry.Source source,
            ReviewCollector collector,
            ThreadPoolExecutor executor,
            ScheduledExecutorService delayScheduler,
            Object stateLock,
            ParserMetrics metrics,
            Callbacks callbacks
    ) {
        this.source = Objects.requireNonNull(source);
        this.collector = Objects.requireNonNull(collector);
        this.executor = Objects.requireNonNull(executor);
        this.delayScheduler =
                Objects.requireNonNull(delayScheduler);
        this.stateLock = Objects.requireNonNull(stateLock);
        this.metrics = metrics;
        this.callbacks = Objects.requireNonNull(callbacks);
    }

    @Override
    public void run() {
        CollectionStep current;

        synchronized (stateLock) {
            if (finished) {
                return;
            }

            if (!started) {
                started = true;

                sample = metrics == null
                        ? null
                        : metrics.startCollection();

                callbacks.onStarted();
            }

            current = nextStep;
        }

        try {
            if (Thread.interrupted()) {
                throw new InterruptedException(
                        "Collection interrupted"
                );
            }

            if (current == null) {
                current = collector.startCollection(
                        Long.toString(source.id()),
                        source.url()
                );
            }

            switch (current.execute()) {
                case CollectionStep.Completed completed -> {
                    callbacks.store(completed.reviews());
                    finish(true);
                }

                case CollectionStep.Deferred deferred -> {
                    defer(deferred);
                }
            }

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            finish(false);

        } catch (IOException | RuntimeException exception) {
            LOGGER.log(
                    Level.WARNING,
                    "Collection failed for source " + source.id(),
                    exception
            );

            finish(false);
        }
    }

    private void defer(CollectionStep.Deferred deferred) {
        synchronized (stateLock) {
            if (finished) {
                return;
            }

            nextStep = deferred.continuation();

            delayScheduler.schedule(
                    this::dispatchContinuation,
                    deferred.delayMillis(),
                    TimeUnit.MILLISECONDS
            );
        }
    }

    private void dispatchContinuation() {
        synchronized (stateLock) {
            if (finished) {
                return;
            }

            try {
                executor.execute(this);

            } catch (RejectedExecutionException exception) {
                if (executor.isShutdown()
                        || delayScheduler.isShutdown()) {

                    finish(false);
                    return;
                }

                // The bounded worker queue may temporarily be full.
                // Retry dispatch without blocking the scheduler.
                try {
                    delayScheduler.schedule(
                            this::dispatchContinuation,
                            DISPATCH_RETRY_MILLIS,
                            TimeUnit.MILLISECONDS
                    );

                } catch (RejectedExecutionException rejected) {
                    finish(false);
                }
            }
        }
    }

    void cancel() {
        finish(false);
    }

    private void finish(boolean successful) {
        synchronized (stateLock) {
            if (finished) {
                return;
            }

            finished = true;

            try {
                if (started && metrics != null) {
                    metrics.finishCollection(
                            sample,
                            successful
                    );
                }
            } finally {
                callbacks.onFinished(successful);
            }
        }
    }

    interface Callbacks {

        void onStarted();

        void store(List<ParsedReview> reviews)
                throws IOException;

        void onFinished(boolean successful);
    }
}
