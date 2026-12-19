package ru.student.reviewparser.source;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import ru.student.reviewparser.collector.AppleReviewCollector;
import ru.student.reviewparser.collector.CollectionStep;
import ru.student.reviewparser.collector.ReviewCollector;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.parser.AppleFeedParser;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceServiceDeferredCollectionTest {

    @Test
    void releasesWorkersDuringDelayAndLimitsPendingCollections()
            throws Exception {

        SimpleMeterRegistry registry =
                new SimpleMeterRegistry();

        AtomicInteger resumed = new AtomicInteger();

        ReviewCollector collector = new ReviewCollector() {

            @Override
            public List<ParsedReview> collectFromObject(
                    String sourceKey,
                    String objectUrl
            ) {
                throw new IllegalStateException(
                        "Synchronous collection must not be used"
                );
            }

            @Override
            public CollectionStep startCollection(
                    String sourceKey,
                    String objectUrl
            ) {
                return () -> new CollectionStep.Deferred(
                        60_000,
                        () -> {
                            resumed.incrementAndGet();
                            return new CollectionStep.Completed(
                                    List.of()
                            );
                        }
                );
            }
        };

        SourceService service = new SourceService(
                new SourceRegistry(),
                collector,
                0,
                null,
                new ParserMetrics(registry)
        );

        List<SourceRegistry.Source> sources =
                new ArrayList<>();

        try {
            for (int i = 1; i <= 12; i++) {
                sources.add(
                        service.registerAndCollectAsync(url(i))
                );
            }

            awaitCondition(() ->
                    sources.stream().allMatch(source ->
                            "RUNNING".equals(
                                    service.findCollectionStatus(
                                            source.id()
                                    )
                            )
                    )
                            && registry.get("review.executor.active")
                            .gauge().value() == 0
                            && registry.get("review.executor.queued")
                            .gauge().value() == 0
            );

            assertEquals(0, resumed.get());

            assertThrows(
                    RejectedExecutionException.class,
                    () -> service.registerAndCollectAsync(url(13))
            );

            service.close();

            for (SourceRegistry.Source source : sources) {
                assertEquals(
                        "FAILED",
                        service.findCollectionStatus(source.id())
                );
            }

            assertEquals(0, resumed.get());

            assertEquals(
                    12.0,
                    registry.get("review.collection.failure")
                            .counter().count()
            );

            assertEquals(
                    0.0,
                    registry.get("review.collection.success")
                            .counter().count()
            );

            assertEquals(
                    12,
                    registry.get("review.collection.duration")
                            .timer().count()
            );

        } finally {
            service.close();
            registry.close();
        }
    }

    @Test
    void resumesAppleCollectionAndRecordsResultOnce()
            throws Exception {

        String json = """
                {
                  "feed": {
                    "entry": [
                      {
                        "id": {"label": "review-1"},
                        "author": {"name": {"label": "Author"}},
                        "title": {"label": "Review"},
                        "content": {"label": "Test content"},
                        "im:rating": {"label": "5"},
                        "updated": {
                          "label": "2026-01-01T00:00:00Z"
                        }
                      }
                    ]
                  }
                }
                """;

        AtomicInteger calls = new AtomicInteger();

        AppleReviewCollector collector =
                new AppleReviewCollector(
                        feedUrl -> {
                            if (calls.incrementAndGet() <= 2) {
                                return """
                                        {"feed":{"entry":[]}}
                                        """;
                            }

                            return json;
                        },
                        new AppleFeedParser()
                );

        SimpleMeterRegistry registry =
                new SimpleMeterRegistry();

        SourceService service = new SourceService(
                new SourceRegistry(),
                collector,
                0,
                null,
                new ParserMetrics(registry)
        );

        try {
            SourceRegistry.Source source =
                    service.registerAndCollectAsync(url(1));

            awaitCondition(() ->
                    "COMPLETED".equals(
                            service.findCollectionStatus(
                                    source.id()
                            )
                    )
            );

            assertEquals(5, calls.get());

            List<ParsedReview> reviews =
                    service.findReviewsBySource(source.id());

            assertEquals(1, reviews.size());
            assertEquals("review-1", reviews.getFirst().externalId());

            assertEquals(
                    1.0,
                    registry.get("review.collection.success")
                            .counter().count()
            );

            assertEquals(
                    0.0,
                    registry.get("review.collection.failure")
                            .counter().count()
            );

            assertEquals(
                    1,
                    registry.get("review.collection.duration")
                            .timer().count()
            );

        } finally {
            service.close();
            registry.close();
        }
    }

    private static void awaitCondition(
            BooleanSupplier condition
    ) throws InterruptedException {

        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(8);

        while (!condition.getAsBoolean()
                && System.nanoTime() < deadline) {

            Thread.sleep(10);
        }

        assertTrue(
                condition.getAsBoolean(),
                "Expected collection state was not reached"
        );
    }

    private static String url(int number) {
        return "https://apps.apple.com/ru/app/test/id"
                + (400000000 + number);
    }
}