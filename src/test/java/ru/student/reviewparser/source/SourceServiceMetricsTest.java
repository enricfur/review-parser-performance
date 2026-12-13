package ru.student.reviewparser.source;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ru.student.reviewparser.collector.ReviewCollector;
import ru.student.reviewparser.collector.ReviewStorage;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceServiceMetricsTest {

    private final SimpleMeterRegistry registry =
            new SimpleMeterRegistry();

    private final ParserMetrics metrics =
            new ParserMetrics(registry);

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void recordsSuccessfulSynchronousCollection()
            throws Exception {

        SourceService service = createService(
                (sourceKey, url) -> List.of()
        );

        try {
            SourceRegistry.Source source =
                    service.registerAndCollect(url(1));

            assertEquals(
                    "COMPLETED",
                    service.findCollectionStatus(source.id())
            );

            assertCollectionMetrics(1, 0);

        } finally {
            service.close();
        }
    }

    @Test
    void recordsFailedSynchronousCollection() {
        IOException expected =
                new IOException("Synthetic collection failure");

        SourceService service = createService(
                (sourceKey, url) -> {
                    throw expected;
                }
        );

        try {
            IOException actual = assertThrows(
                    IOException.class,
                    () -> service.registerAndCollect(url(1))
            );

            assertSame(expected, actual);

            long sourceId =
                    service.findAllSources().getFirst().id();

            assertEquals(
                    "FAILED",
                    service.findCollectionStatus(sourceId)
            );

            assertCollectionMetrics(0, 1);

        } finally {
            service.close();
        }
    }

    @Test
    void recordsStorageFailure() {
        IOException expected =
                new IOException("Synthetic storage failure");

        ReviewStorage storage = new ReviewStorage() {

            @Override
            public Map<Long, List<ParsedReview>> load() {
                return Map.of();
            }

            @Override
            public void save(
                    Map<Long, List<ParsedReview>> snapshots
            ) throws IOException {
                throw expected;
            }
        };

        SourceService service = new SourceService(
                new SourceRegistry(),
                (sourceKey, url) -> List.of(),
                0,
                storage,
                metrics
        );

        try {
            IOException actual = assertThrows(
                    IOException.class,
                    () -> service.registerAndCollect(url(1))
            );

            assertSame(expected, actual);

            long sourceId =
                    service.findAllSources().getFirst().id();

            assertEquals(
                    "FAILED",
                    service.findCollectionStatus(sourceId)
            );

            assertCollectionMetrics(0, 1);

        } finally {
            service.close();
        }
    }

    @Test
    void recordsAsynchronousSuccessAndFailure()
            throws Exception {

        SourceService service = createService(
                (sourceKey, sourceUrl) -> {
                    if (sourceUrl.equals(url(2))) {
                        throw new IOException(
                                "Synthetic asynchronous failure"
                        );
                    }

                    return List.of();
                }
        );

        try {
            SourceRegistry.Source successful =
                    service.registerAndCollectAsync(url(1));

            SourceRegistry.Source failed =
                    service.registerAndCollectAsync(url(2));

            awaitCondition(() ->
                    "COMPLETED".equals(
                            service.findCollectionStatus(
                                    successful.id()
                            )
                    )
                            && "FAILED".equals(
                            service.findCollectionStatus(
                                    failed.id()
                            )
                    )
                            && counter("review.collection.success") == 1
                            && counter("review.collection.failure") == 1
            );

            assertCollectionMetrics(1, 1);

        } finally {
            service.close();
        }
    }

    @Test
    void exposesWorkerPoolAndQueueMetrics()
            throws Exception {

        CountDownLatch fourStarted =
                new CountDownLatch(4);

        CountDownLatch releaseCollections =
                new CountDownLatch(1);

        SourceService service = createService(
                (sourceKey, url) -> {
                    fourStarted.countDown();

                    if (!releaseCollections.await(
                            15, TimeUnit.SECONDS
                    )) {
                        throw new IOException(
                                "Collection timed out"
                        );
                    }

                    return List.of();
                }
        );

        try {
            assertEquals(0.0, gauge("review.executor.active"));
            assertEquals(0.0, gauge("review.executor.queued"));
            assertEquals(0.0, gauge("review.executor.pool.size"));

            for (int i = 1; i <= 4; i++) {
                service.registerAndCollectAsync(url(i));
            }

            assertTrue(
                    fourStarted.await(5, TimeUnit.SECONDS),
                    "Four workers must start"
            );

            for (int i = 5; i <= 12; i++) {
                service.registerAndCollectAsync(url(i));
            }

            assertEquals(
                    4.0,
                    gauge("review.executor.active")
            );

            assertEquals(
                    8.0,
                    gauge("review.executor.queued")
            );

            assertEquals(
                    4.0,
                    gauge("review.executor.pool.size")
            );

            assertThrows(
                    RejectedExecutionException.class,
                    () -> service.registerAndCollectAsync(url(13))
            );

            assertCollectionMetrics(0, 0);

            releaseCollections.countDown();

            awaitCondition(() ->
                    counter("review.collection.success") == 12
                            && gauge("review.executor.active") == 0
                            && gauge("review.executor.queued") == 0
            );

            assertCollectionMetrics(12, 0);

        } finally {
            releaseCollections.countDown();
            service.close();
        }
    }

    @Test
    void doesNotCountDuplicateActiveCollection()
            throws Exception {

        CountDownLatch started =
                new CountDownLatch(1);

        CountDownLatch releaseCollection =
                new CountDownLatch(1);

        SourceService service = createService(
                (sourceKey, url) -> {
                    started.countDown();

                    if (!releaseCollection.await(
                            15, TimeUnit.SECONDS
                    )) {
                        throw new IOException(
                                "Collection timed out"
                        );
                    }

                    return List.of();
                }
        );

        try {
            SourceRegistry.Source first =
                    service.registerAndCollectAsync(url(1));

            assertTrue(
                    started.await(5, TimeUnit.SECONDS)
            );

            SourceRegistry.Source duplicate =
                    service.registerAndCollectAsync(url(1));

            assertEquals(first, duplicate);

            assertEquals(
                    1.0,
                    gauge("review.executor.active")
            );

            assertEquals(
                    0.0,
                    gauge("review.executor.queued")
            );

            assertCollectionMetrics(0, 0);

            releaseCollection.countDown();

            awaitCondition(() ->
                    counter("review.collection.success") == 1
                            && gauge("review.executor.active") == 0
                            && gauge("review.executor.queued") == 0
            );

            assertCollectionMetrics(1, 0);

        } finally {
            releaseCollection.countDown();
            service.close();
        }
    }

    @Test
    void countsInterruptedButNotCancelledQueuedCollections()
            throws Exception {

        CountDownLatch fourStarted =
                new CountDownLatch(4);

        CountDownLatch releaseCollections =
                new CountDownLatch(1);

        SourceService service = createService(
                (sourceKey, url) -> {
                    fourStarted.countDown();
                    releaseCollections.await();
                    return List.of();
                }
        );

        List<SourceRegistry.Source> sources =
                new ArrayList<>();

        try {
            for (int i = 1; i <= 4; i++) {
                sources.add(
                        service.registerAndCollectAsync(url(i))
                );
            }

            assertTrue(
                    fourStarted.await(5, TimeUnit.SECONDS)
            );

            for (int i = 5; i <= 12; i++) {
                sources.add(
                        service.registerAndCollectAsync(url(i))
                );
            }

            assertEquals(
                    4.0,
                    gauge("review.executor.active")
            );

            assertEquals(
                    8.0,
                    gauge("review.executor.queued")
            );

            service.close();

            awaitCondition(() ->
                    counter("review.collection.failure") == 4
                            && gauge("review.executor.active") == 0
                            && gauge("review.executor.queued") == 0
                            && gauge("review.executor.pool.size") == 0
            );

            assertCollectionMetrics(0, 4);

            for (SourceRegistry.Source source : sources) {
                assertEquals(
                        "FAILED",
                        service.findCollectionStatus(source.id())
                );
            }

            service.close();

            assertCollectionMetrics(0, 4);

        } finally {
            releaseCollections.countDown();
            service.close();
        }
    }

    private SourceService createService(
            ReviewCollector collector
    ) {
        return new SourceService(
                new SourceRegistry(),
                collector,
                0,
                null,
                metrics
        );
    }

    private void assertCollectionMetrics(
            long successful,
            long failed
    ) {
        assertEquals(
                (double) successful,
                counter("review.collection.success")
        );

        assertEquals(
                (double) failed,
                counter("review.collection.failure")
        );

        assertEquals(
                successful + failed,
                registry.get("review.collection.duration")
                        .timer()
                        .count()
        );
    }

    private double counter(String name) {
        return registry.get(name).counter().count();
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    private static void awaitCondition(
            BooleanSupplier condition
    ) throws InterruptedException {

        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(5);

        while (!condition.getAsBoolean()
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        assertTrue(
                condition.getAsBoolean(),
                "Expected metric state was not reached"
        );
    }

    private static String url(int number) {
        return "https://apps.apple.com/ru/app/test/id"
                + (300000000 + number);
    }
}
