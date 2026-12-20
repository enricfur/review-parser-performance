package ru.student.reviewparser.collector;

import org.junit.jupiter.api.Test;
import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReviewCollectionServiceTest {

    private static final String SOURCE_URL =
            "https://apps.apple.com/ru/app/test/id123456789";

    private final ReviewCollectionService.CollectionTarget target =
            new ReviewCollectionService.CollectionTarget(
                    1L,
                    SOURCE_URL
            );

    private final ParsedReview review = new ParsedReview(
            "review-1",
            SOURCE_URL,
            "Test author",
            "Test title",
            "Test content",
            BigDecimal.valueOf(5),
            LocalDate.of(2026, 1, 1)
    );

    @Test
    void collectsAndPublishesThroughResultWriter()
            throws Exception {

        AtomicLong writtenSourceId = new AtomicLong();

        AtomicReference<List<ParsedReview>> writtenReviews =
                new AtomicReference<>();

        ReviewCollector collector = (sourceKey, url) -> {
            assertEquals("1", sourceKey);
            assertEquals(SOURCE_URL, url);

            return List.of(review);
        };

        try (ReviewCollectionService service =
                     new ReviewCollectionService(
                             collector,
                             List::of,
                             (sourceId, reviews) -> {
                                 writtenSourceId.set(sourceId);
                                 writtenReviews.set(reviews);
                             },
                             null,
                             0,
                             30
                     )) {

            service.collectSynchronously(target);

            assertEquals(1L, writtenSourceId.get());

            assertEquals(
                    List.of(review),
                    writtenReviews.get()
            );

            assertEquals(
                    "COMPLETED",
                    service.findCollectionStatus(1L)
            );

            assertThrows(
                    UnsupportedOperationException.class,
                    () -> writtenReviews.get().clear()
            );
        }
    }

    @Test
    void marksCollectionFailedWhenResultWriterFails() {

        IOException failure =
                new IOException("Simulated storage failure");

        ReviewCollector collector =
                (sourceKey, url) -> List.of(review);

        try (ReviewCollectionService service =
                     new ReviewCollectionService(
                             collector,
                             List::of,
                             (sourceId, reviews) -> {
                                 throw failure;
                             },
                             null,
                             0,
                             30
                     )) {

            IOException actual = assertThrows(
                    IOException.class,
                    () -> service.collectSynchronously(target)
            );

            assertSame(failure, actual);

            assertEquals(
                    "FAILED",
                    service.findCollectionStatus(1L)
            );
        }
    }
}
