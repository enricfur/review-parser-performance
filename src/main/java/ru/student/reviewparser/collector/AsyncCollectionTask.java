package ru.student.reviewparser.collector;

import io.micrometer.core.instrument.Timer;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.tracing.ReviewTracing;
import ru.student.reviewparser.tracing.ReviewTracing.Outcome;
import ru.student.reviewparser.tracing.ReviewTracing.Stage;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

final class AsyncCollectionTask implements Runnable {

    private static final Logger LOGGER =
            Logger.getLogger(AsyncCollectionTask.class.getName());

    private static final long DISPATCH_RETRY_MILLIS = 10;
    private static final int MAX_LOGGED_CAUSES = 8;

    private final long sourceId;
    private final String sourceUrl;
    private final ReviewCollector collector;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService delayScheduler;
    private final Object stateLock;
    private final ParserMetrics metrics;
    private final Callbacks callbacks;
    private final Stage collectionStage;

    private CollectionStep nextStep;
    private Timer.Sample sample;
    private Stage waitingStage;

    private boolean started;
    private boolean finished;

    AsyncCollectionTask(
            long sourceId,
            String sourceUrl,
            ReviewCollector collector,
            ThreadPoolExecutor executor,
            ScheduledExecutorService delayScheduler,
            Object stateLock,
            ParserMetrics metrics,
            Callbacks callbacks
    ) {
        this(
                sourceId,
                sourceUrl,
                collector,
                executor,
                delayScheduler,
                stateLock,
                metrics,
                callbacks,
                ReviewTracing.disabled()
                        .start("review.collection")
        );
    }

    AsyncCollectionTask(
            long sourceId,
            String sourceUrl,
            ReviewCollector collector,
            ThreadPoolExecutor executor,
            ScheduledExecutorService delayScheduler,
            Object stateLock,
            ParserMetrics metrics,
            Callbacks callbacks,
            Stage collectionStage
    ) {
        this.sourceId = sourceId;
        this.sourceUrl = Objects.requireNonNull(sourceUrl);
        this.collector = Objects.requireNonNull(collector);
        this.executor = Objects.requireNonNull(executor);
        this.delayScheduler =
                Objects.requireNonNull(delayScheduler);
        this.stateLock = Objects.requireNonNull(stateLock);
        this.metrics = metrics;
        this.callbacks = Objects.requireNonNull(callbacks);

        this.collectionStage =
                Objects.requireNonNull(collectionStage);

        this.waitingStage =
                collectionStage.startChild(
                        "review.collection.queue"
                );
    }

    @Override
    public void run() {
        CollectionStep current;
        Stage queueStage;

        synchronized (stateLock) {
            if (finished) {
                return;
            }

            queueStage = waitingStage;
            waitingStage = null;

            if (!started) {
                started = true;

                sample = metrics == null
                        ? null
                        : metrics.startCollection();

                callbacks.onStarted();
            }

            current = nextStep;
        }

        try (var scope = collectionStage.openScope()) {

            if (queueStage != null) {
                queueStage.finish(Outcome.SUCCESS);
            }

            if (Thread.interrupted()) {
                throw new InterruptedException(
                        "Collection interrupted"
                );
            }

            if (current == null) {
                current = collector.startCollection(
                        Long.toString(sourceId),
                        sourceUrl
                );
            }

            switch (current.execute()) {
                case CollectionStep.Completed completed -> {
                    callbacks.store(completed.reviews());
                    finish(Outcome.SUCCESS);
                }

                case CollectionStep.Deferred deferred -> {
                    defer(deferred);
                }
            }

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            finish(Outcome.CANCELLED);

        } catch (IOException | RuntimeException exception) {
            fail(exception);

        } catch (Error error) {
            fail(error);
            throw error;
        }
    }

    private void fail(Throwable failure) {
        try (var scope = collectionStage.openScope()) {

            try {
                LOGGER.warning(() ->
                        "Collection failed for source "
                                + sourceId
                                + ". Cause chain: "
                                + diagnosticCauseChain(failure)
                );

            } finally {
                finish(Outcome.FAILED, failure);
            }
        }
    }

    private static String diagnosticCauseChain(
            Throwable failure
    ) {
        StringJoiner causes =
                new StringJoiner(" -> ");

        Throwable current = failure;
        int depth = 0;

        while (current != null
                && depth < MAX_LOGGED_CAUSES) {

            String description =
                    current.getClass().getName();

            StackTraceElement[] frames =
                    current.getStackTrace();

            if (frames.length > 0) {
                StackTraceElement frame = frames[0];

                description += " at "
                        + frame.getClassName()
                        + "."
                        + frame.getMethodName()
                        + ":"
                        + frame.getLineNumber();
            }

            causes.add(description);

            current = current.getCause();
            depth++;
        }

        if (current != null) {
            causes.add("...");
        }

        return causes.toString();
    }

    private void defer(CollectionStep.Deferred deferred) {
        synchronized (stateLock) {
            if (finished) {
                return;
            }

            nextStep = deferred.continuation();

            waitingStage = collectionStage.startChild(
                    "review.collection.deferred"
            );

            delayScheduler.schedule(
                    this::dispatchContinuation,
                    deferred.delayMillis(),
                    TimeUnit.MILLISECONDS
            );
        }
    }

    private void dispatchContinuation() {
        Stage completedDelay = null;

        synchronized (stateLock) {
            if (finished) {
                return;
            }

            Stage deferredStage = waitingStage;

            try (var scope = deferredStage == null
                    ? collectionStage.openScope()
                    : deferredStage.openScope()) {

                try {
                    executor.execute(this);

                    completedDelay = waitingStage;

                    waitingStage = collectionStage.startChild(
                            "review.collection.queue"
                    );

                } catch (RejectedExecutionException exception) {
                    if (executor.isShutdown()
                            || delayScheduler.isShutdown()) {

                        finish(Outcome.CANCELLED);
                        return;
                    }

                    // Retry dispatch without blocking
                    // the delay scheduler.
                    try {
                        delayScheduler.schedule(
                                this::dispatchContinuation,
                                DISPATCH_RETRY_MILLIS,
                                TimeUnit.MILLISECONDS
                        );

                    } catch (RejectedExecutionException rejected) {
                        finish(Outcome.REJECTED);
                    }
                }
            }
        }

        if (completedDelay != null) {
            completedDelay.finish(Outcome.SUCCESS);
        }
    }

    void cancel() {
        finish(Outcome.CANCELLED);
    }

    void reject() {
        finish(Outcome.REJECTED);
    }

    private void finish(Outcome outcome) {
        finish(outcome, null);
    }

    private void finish(
            Outcome outcome,
            Throwable failure
    ) {
        Stage pendingStage = null;
        boolean completing = false;

        try {
            synchronized (stateLock) {
                if (finished) {
                    return;
                }

                finished = true;
                completing = true;

                pendingStage = waitingStage;
                waitingStage = null;

                boolean successful =
                        outcome == Outcome.SUCCESS;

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
        } finally {
            if (completing) {
                try {
                    if (pendingStage != null) {
                        finishStage(
                                pendingStage,
                                outcome,
                                failure
                        );
                    }
                } finally {
                    finishStage(
                            collectionStage,
                            outcome,
                            failure
                    );
                }
            }
        }
    }

    private static void finishStage(
            Stage stage,
            Outcome outcome,
            Throwable failure
    ) {
        if (failure != null) {
            stage.fail(failure);
        } else {
            stage.finish(outcome);
        }
    }

    interface Callbacks {

        void onStarted();

        void store(List<ParsedReview> reviews)
                throws IOException;

        void onFinished(boolean successful);
    }
}