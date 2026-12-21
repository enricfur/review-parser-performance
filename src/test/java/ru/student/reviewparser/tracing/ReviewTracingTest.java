package ru.student.reviewparser.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewTracingTest {

    private final Tracer tracer = mock(Tracer.class);

    private final Span span = mock(
            Span.class,
            RETURNS_SELF
    );

    private final TraceContext context =
            mock(TraceContext.class);

    @BeforeEach
    void configureTracer() {
        when(tracer.nextSpan()).thenReturn(span);
        when(span.context()).thenReturn(context);

        when(context.traceId()).thenReturn(
                "0123456789abcdef0123456789abcdef"
        );

        when(context.spanId()).thenReturn(
                "0123456789abcdef"
        );
    }

    @Test
    void finishesStageOnlyOnceWhenThreadsCompete()
            throws Exception {

        ReviewTracing tracing =
                new ReviewTracing(tracer);

        ReviewTracing.Stage stage =
                tracing.start("review.collection");

        CountDownLatch startGate =
                new CountDownLatch(1);

        try (var executor =
                     Executors.newFixedThreadPool(2)) {

            var success = executor.submit(() -> {
                startGate.await();

                stage.finish(
                        ReviewTracing.Outcome.SUCCESS
                );

                return null;
            });

            var cancellation = executor.submit(() -> {
                startGate.await();

                stage.finish(
                        ReviewTracing.Outcome.CANCELLED
                );

                return null;
            });

            startGate.countDown();

            success.get(5, TimeUnit.SECONDS);
            cancellation.get(5, TimeUnit.SECONDS);
        }

        verify(span, times(1)).tag(
                eq("review.outcome"),
                anyString()
        );

        verify(span, times(1)).end();
    }

    @Test
    void recordsFailureWithoutExportingSensitiveDetails() {

        ReviewTracing tracing =
                new ReviewTracing(tracer);

        ReviewTracing.Stage stage =
                tracing.start("review.load");

        IOException failure = new IOException(
                "https://example.invalid/?token=test-secret"
        );

        stage.fail(failure);

        ArgumentCaptor<Throwable> capturedError =
                ArgumentCaptor.forClass(Throwable.class);

        verify(span).error(capturedError.capture());

        Throwable exportedError =
                capturedError.getValue();

        assertEquals(
                "FAILED",
                exportedError.getMessage()
        );

        assertNull(exportedError.getCause());

        assertEquals(
                0,
                exportedError.getStackTrace().length
        );

        verify(span).tag(
                "review.outcome",
                "FAILED"
        );

        verify(span).tag(
                "review.error.type",
                IOException.class.getName()
        );

        verify(span, times(1)).end();
    }
}