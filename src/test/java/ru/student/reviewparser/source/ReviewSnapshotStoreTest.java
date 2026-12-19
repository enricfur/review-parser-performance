package ru.student.reviewparser.source;

import org.junit.jupiter.api.Test;
import ru.student.reviewparser.model.ParsedReview;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReviewSnapshotStoreTest {

    @Test
    void reusesImmutableSnapshotUntilReviewsAreUpdated()
            throws Exception {

        ReviewSnapshotStore store =
                new ReviewSnapshotStore(null);

        ParsedReview first = review("first");
        ParsedReview second = review("second");
        ParsedReview updated = review("updated");

        store.replace(1, List.of(first));
        store.replace(2, List.of(second));

        List<ParsedReview> previous = store.findAll();

        assertEquals(
                List.of(first, second),
                previous
        );

        assertSame(previous, store.findAll());

        assertThrows(
                UnsupportedOperationException.class,
                () -> previous.add(updated)
        );

        store.replace(1, List.of(updated));

        List<ParsedReview> current = store.findAll();

        assertEquals(
                List.of(updated, second),
                current
        );

        assertEquals(
                List.of(updated),
                store.findBySource(1)
        );

        assertEquals(
                List.of(first, second),
                previous
        );

        assertSame(current, store.findAll());
    }

    private static ParsedReview review(String id) {
        return new ParsedReview(
                id,
                "https://apps.apple.com/ru/app/test/id123456789",
                "Author",
                "Title",
                "Content",
                BigDecimal.valueOf(5),
                LocalDate.of(2026, 1, 1)
        );
    }
}
