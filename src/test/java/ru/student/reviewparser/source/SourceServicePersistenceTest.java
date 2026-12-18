package ru.student.reviewparser.source;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.student.reviewparser.collector.ReviewCollector;
import ru.student.reviewparser.collector.ReviewFileStorage;
import ru.student.reviewparser.collector.ReviewStorage;
import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceServicePersistenceTest {

    @TempDir
    Path tempDir;

    @Test
    void restoresReviewsAndKeepsPreviousSnapshotAfterFailure()
            throws Exception {

        Path sourcesFile = tempDir.resolve("sources.json");
        Path reviewsFile = tempDir.resolve("reviews.json");

        String url =
                "https://apps.apple.com/ru/app/test/id123456789";

        ParsedReview review = new ParsedReview(
                "review-1",
                url,
                "Test Author",
                "Test Title",
                "Test review content",
                new BigDecimal("4.5"),
                LocalDate.of(2026, 10, 20)
        );

        AtomicInteger attempts = new AtomicInteger();

        ReviewCollector collector = (sourceKey, sourceUrl) -> {
            if (attempts.incrementAndGet() == 1) {
                return List.of(review);
            }

            throw new IOException("Synthetic collection failure");
        };

        SourceRegistry firstRegistry = new SourceRegistry(
                new SourceFileStorage(sourcesFile)
        );

        SourceService firstService = new SourceService(
                firstRegistry,
                collector,
                0,
                new ReviewFileStorage(reviewsFile)
        );

        long sourceId;

        try {
            SourceRegistry.Source source =
                    firstService.registerAndCollect(url);

            sourceId = source.id();

            assertEquals(
                    List.of(review),
                    firstService.findReviewsBySource(sourceId)
            );

            assertThrows(
                    IOException.class,
                    () -> firstService.registerAndCollect(url)
            );

            assertEquals(
                    "FAILED",
                    firstService.findCollectionStatus(sourceId)
            );

            assertEquals(
                    List.of(review),
                    firstService.findReviewsBySource(sourceId)
            );

        } finally {
            firstService.close();
        }

        // Simulate restarting the application.
        SourceRegistry restoredRegistry = new SourceRegistry(
                new SourceFileStorage(sourcesFile)
        );

        SourceService restoredService = new SourceService(
                restoredRegistry,
                collector,
                0,
                new ReviewFileStorage(reviewsFile)
        );

        try {
            assertEquals(
                    1,
                    restoredRegistry.findAll().size()
            );

            assertEquals(
                    sourceId,
                    restoredRegistry.findAll().get(0).id()
            );

            assertEquals(
                    List.of(review),
                    restoredService.findReviewsBySource(sourceId)
            );

            assertEquals(
                    List.of(review),
                    restoredService.findAllReviews()
            );

        } finally {
            restoredService.close();
        }
    }

    @Test
    void allowsReadsDuringPersistenceWithoutLosingUpdates()
            throws Exception {

        String firstUrl =
                "https://apps.apple.com/ru/app/test/id123456789";

        String secondUrl =
                "https://apps.apple.com/ru/app/test/id987654321";

        SourceRegistry registry = new SourceRegistry();

        SourceRegistry.Source first =
                registry.register(firstUrl);

        SourceRegistry.Source second =
                registry.register(secondUrl);

        ParsedReview previousReview =
                review("previous", firstUrl);

        ParsedReview firstReview =
                review("first", firstUrl);

        ParsedReview secondReview =
                review("second", secondUrl);

        CountDownLatch firstSaveStarted =
                new CountDownLatch(1);

        CountDownLatch allowFirstSave =
                new CountDownLatch(1);

        CountDownLatch secondCollected =
                new CountDownLatch(1);

        AtomicInteger saves = new AtomicInteger();

        AtomicReference<Map<Long, List<ParsedReview>>> persisted =
                new AtomicReference<>(
                        Map.of(
                                first.id(),
                                List.of(previousReview)
                        )
                );

        ReviewStorage storage = new ReviewStorage() {

            @Override
            public Map<Long, List<ParsedReview>> load() {
                return persisted.get();
            }

            @Override
            public void save(
                    Map<Long, List<ParsedReview>> snapshots
            ) throws IOException {

                if (saves.incrementAndGet() == 1) {
                    firstSaveStarted.countDown();

                    try {
                        allowFirstSave.await();

                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();

                        throw new IOException(
                                "Test persistence interrupted",
                                exception
                        );
                    }
                }

                persisted.set(Map.copyOf(snapshots));
            }
        };

        ReviewCollector collector = (sourceKey, url) -> {
            if (firstUrl.equals(url)) {
                return List.of(firstReview);
            }

            secondCollected.countDown();

            return List.of(secondReview);
        };

        SourceService service = new SourceService(
                registry,
                collector,
                0,
                storage
        );

        ExecutorService reader =
                Executors.newSingleThreadExecutor();

        try {
            service.registerAndCollectAsync(firstUrl);

            assertTrue(
                    firstSaveStarted.await(5, TimeUnit.SECONDS),
                    "The first write must start"
            );

            var readTask = reader.submit(() -> {
                assertEquals(
                        "RUNNING",
                        service.findCollectionStatus(first.id())
                );

                assertEquals(
                        List.of(previousReview),
                        service.findAllReviews()
                );

                assertEquals(
                        List.of(previousReview),
                        service.findReviewsBySource(first.id())
                );

                service.registerAndCollectAsync(secondUrl);

                return null;
            });

            readTask.get(5, TimeUnit.SECONDS);

            assertTrue(
                    secondCollected.await(5, TimeUnit.SECONDS),
                    "Second collection must run during persistence"
            );

            allowFirstSave.countDown();

            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(5);

            while (System.nanoTime() < deadline) {
                if ("COMPLETED".equals(
                        service.findCollectionStatus(first.id()))
                        && "COMPLETED".equals(
                        service.findCollectionStatus(second.id()))) {
                    break;
                }

                Thread.sleep(10);
            }

            assertEquals(
                    "COMPLETED",
                    service.findCollectionStatus(first.id())
            );

            assertEquals(
                    "COMPLETED",
                    service.findCollectionStatus(second.id())
            );

            assertEquals(
                    List.of(firstReview, secondReview),
                    service.findAllReviews()
            );

            assertEquals(
                    Map.of(
                            first.id(), List.of(firstReview),
                            second.id(), List.of(secondReview)
                    ),
                    persisted.get()
            );

            assertEquals(2, saves.get());

        } finally {
            allowFirstSave.countDown();
            reader.shutdownNow();
            service.close();
        }
    }

    private static ParsedReview review(
            String externalId,
            String url
    ) {
        return new ParsedReview(
                externalId,
                url,
                "Test Author",
                "Test Title",
                "Test review content",
                new BigDecimal("5"),
                LocalDate.of(2026, 10, 20)
        );
    }
}
