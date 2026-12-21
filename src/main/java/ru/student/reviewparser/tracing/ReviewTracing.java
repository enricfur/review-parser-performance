package ru.student.reviewparser.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Provides tracing for review processing stages.
 * A stage may outlive individual thread-local scopes.
 */
public final class ReviewTracing {

    private static final Logger LOGGER =
            Logger.getLogger(ReviewTracing.class.getName());

    private static final ReviewTracing DISABLED =
            new ReviewTracing();

    private static final Stage DISABLED_STAGE =
            new Stage(null, null, "");

    private static final Tracer.SpanInScope EMPTY_SCOPE =
            () -> {};

    private final Tracer tracer;

    public ReviewTracing(Tracer tracer) {
        this.tracer = Objects.requireNonNull(tracer);
    }

    private ReviewTracing() {
        this.tracer = null;
    }

    public static ReviewTracing disabled() {
        return DISABLED;
    }

    public Stage start(String name) {
        if (tracer == null) {
            return DISABLED_STAGE;
        }

        Span span = tracer.nextSpan()
                .name(name)
                .start();

        return new Stage(tracer, span, name);
    }

    public Stage startRoot(String name) {
        if (tracer == null) {
            return DISABLED_STAGE;
        }

        Span span = tracer.spanBuilder()
                .setNoParent()
                .name(name)
                .start();

        return new Stage(tracer, span, name);
    }

    public enum Outcome {
        SUCCESS,
        FAILED,
        REJECTED,
        CANCELLED
    }

    public static final class Stage {

        private final Tracer tracer;
        private final Span span;
        private final String name;
        private final long startedNanos;

        private final AtomicBoolean finished =
                new AtomicBoolean();

        private Stage(
                Tracer tracer,
                Span span,
                String name
        ) {
            this.tracer = tracer;
            this.span = span;
            this.name = name;
            this.startedNanos = System.nanoTime();
        }

        public Stage startChild(String name) {
            if (span == null) {
                return DISABLED_STAGE;
            }

            Span child = tracer.spanBuilder()
                    .setParent(span.context())
                    .name(name)
                    .start();

            return new Stage(tracer, child, name);
        }

        /**
         * Opens a scope in the current thread.
         * The caller must close it in the same thread.
         */
        public Tracer.SpanInScope openScope() {
            if (span == null) {
                return EMPTY_SCOPE;
            }

            return tracer.withSpan(span);
        }

        public void finish(Outcome outcome) {
            finish(outcome, null);
        }

        public void fail(Throwable failure) {
            finish(
                    Outcome.FAILED,
                    Objects.requireNonNull(failure)
            );
        }

        private void finish(
                Outcome outcome,
                Throwable failure
        ) {
            Objects.requireNonNull(outcome);

            if (span == null
                    || !finished.compareAndSet(false, true)) {
                return;
            }

            double durationMillis =
                    (System.nanoTime() - startedNanos)
                            / 1_000_000.0;

            try {
                span.tag("review.outcome", outcome.name());

                if (failure != null) {
                    span.tag(
                            "review.error.type",
                            failure.getClass().getName()
                    );
                }

                if (outcome == Outcome.FAILED
                        || outcome == Outcome.REJECTED) {

                    span.error(
                            new StageFailure(outcome.name())
                    );
                }

                LOGGER.info(() ->
                        "stage=" + name
                                + ", outcome=" + outcome
                                + ", durationMs=" + durationMillis
                                + ", traceId="
                                + span.context().traceId()
                                + ", spanId="
                                + span.context().spanId()
                );

            } finally {
                span.end();
            }
        }
    }

    /**
     * Records an error without exporting sensitive
     * exception messages or stack traces.
     */
    private static final class StageFailure
            extends RuntimeException {

        private StageFailure(String message) {
            super(message, null, false, false);
        }
    }
}