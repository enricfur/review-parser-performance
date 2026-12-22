package ru.student.reviewparser.query;

import org.junit.jupiter.api.Test;
import ru.student.reviewparser.model.ParsedReview;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReviewQueryServiceTest {

    private final ParsedReview low =
            review("low", "2");

    private final ParsedReview medium =
            review("medium", "4");

    private final ParsedReview high =
            review("high", "5");

    private final List<ParsedReview> allReviews =
            List.of(low, medium, high);

    private final List<ParsedReview> sourceReviews =
            List.of(medium, high);

    private final ReviewQueryService service =
            new ReviewQueryService(
                    sourceId -> sourceId == 1L,
                    new ReviewQueryService.SnapshotReader() {

                        @Override
                        public List<ParsedReview> findAll() {
                            return allReviews;
                        }

                        @Override
                        public List<ParsedReview> findBySource(
                                long sourceId
                        ) {
                            assertEquals(1L, sourceId);
                            return sourceReviews;
                        }
                    }
            );

    @Test
    void returnsPublishedSnapshotsWithoutCopying() {
        assertSame(allReviews, service.findAllReviews());

        assertSame(
                sourceReviews,
                service.findReviewsBySource(1L)
        );

        assertSame(
                allReviews,
                service.findReviews(
                        null, null, null, "asc"
                )
        );
    }

    @Test
    void filtersAndSortsThroughReadContract() {
        List<ParsedReview> result = service.findReviews(
                1L,
                new BigDecimal("4"),
                "rating",
                "desc"
        );

        assertEquals(List.of(high, medium), result);

        assertEquals(
                List.of(low, medium, high),
                allReviews
        );
    }

    @Test
    void rejectsUnknownSource() {
        assertThrows(
                IllegalArgumentException.class,
                () -> service.findReviewsBySource(999L)
        );
    }

    @Test
    void rejectsUnsupportedSorting() {
        assertThrows(
                IllegalArgumentException.class,
                () -> service.findReviews(
                        null, null, "unknown", "asc"
                )
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> service.findReviews(
                        null, null, "rating", "invalid"
                )
        );
    }

    private static ParsedReview review(
            String id,
            String rating
    ) {
        return new ParsedReview(
                id,
                "https://apps.apple.com/ru/app/test/id123456789",
                "Test author",
                "Test title",
                "Test content",
                new BigDecimal(rating),
                LocalDate.of(2026, 1, 1)
        );
    }
}
