package ru.student.reviewparser.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.Objects;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;

public final class ParserMetrics {

    private final MeterRegistry registry;

    private final Timer collectionDuration;
    private final Timer parserDuration;

    private final Counter collectionSuccess;
    private final Counter collectionFailure;
    private final Counter parserSuccess;
    private final Counter parserFailure;
    private final Counter recordsWritten;

    public ParserMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry);

        this.collectionDuration = Timer.builder(
                        "review.collection.duration")
                .description("Duration of review collection")
                .publishPercentileHistogram()
                .register(registry);

        this.parserDuration = Timer.builder(
                        "review.parser.duration")
                .description("Duration of JSON and HTML parsing")
                .publishPercentileHistogram()
                .register(registry);

        this.collectionSuccess = Counter.builder(
                        "review.collection.success")
                .description("Successful review collections")
                .register(registry);

        this.collectionFailure = Counter.builder(
                        "review.collection.failure")
                .description("Failed review collections")
                .register(registry);

        this.parserSuccess = Counter.builder(
                        "review.parser.success")
                .description("Successful parser invocations")
                .register(registry);

        this.parserFailure = Counter.builder(
                        "review.parser.failure")
                .description("Failed parser invocations")
                .register(registry);

        this.recordsWritten = Counter.builder(
                        "review.db.records.written")
                .description("Committed review rows written to H2")
                .register(registry);
    }

    public Timer.Sample startCollection() {
        return Timer.start(registry);
    }

    public void finishCollection(
            Timer.Sample sample,
            boolean successful
    ) {
        sample.stop(collectionDuration);

        if (successful) {
            collectionSuccess.increment();
        } else {
            collectionFailure.increment();
        }
    }

    public <T> T recordParsing(Supplier<T> operation) {
        Objects.requireNonNull(operation);

        boolean successful = false;

        try {
            T result = parserDuration.record(operation);
            successful = true;
            return result;
        } finally {
            if (successful) {
                parserSuccess.increment();
            } else {
                parserFailure.increment();
            }
        }
    }

    public void recordDatabaseWrites(long count) {
        if (count > 0) {
            recordsWritten.increment(count);
        }
    }

    public void bindExecutor(ThreadPoolExecutor executor) {
        Objects.requireNonNull(executor);

        Gauge.builder(
                        "review.executor.active",
                        executor,
                        ThreadPoolExecutor::getActiveCount)
                .description("Active review worker threads")
                .register(registry);

        Gauge.builder(
                        "review.executor.queued",
                        executor,
                        pool -> pool.getQueue().size())
                .description("Queued review collection tasks")
                .register(registry);

        Gauge.builder(
                        "review.executor.pool.size",
                        executor,
                        ThreadPoolExecutor::getPoolSize)
                .description("Current review worker pool size")
                .register(registry);
    }
}
