package ru.student.reviewparser.query;

import ru.student.reviewparser.model.ParsedReview;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.LongPredicate;

public final class ReviewQueryService {

    private final LongPredicate sourceExists;
    private final SnapshotReader snapshots;

    public ReviewQueryService(
            LongPredicate sourceExists,
            SnapshotReader snapshots
    ) {
        this.sourceExists =
                Objects.requireNonNull(sourceExists);

        this.snapshots =
                Objects.requireNonNull(snapshots);
    }

    public List<ParsedReview> findAllReviews() {
        return snapshots.findAll();
    }

    public List<ParsedReview> findReviewsBySource(
            long sourceId
    ) {
        if (!sourceExists.test(sourceId)) {
            throw new IllegalArgumentException(
                    "Unknown source ID: " + sourceId
            );
        }

        return snapshots.findBySource(sourceId);
    }

    public List<ParsedReview> findReviews(
            Long sourceId,
            BigDecimal minRating,
            String sortBy,
            String direction
    ) {
        List<ParsedReview> reviews;

        if (sourceId != null) {
            reviews = findReviewsBySource(sourceId);
        } else {
            reviews = findAllReviews();
        }

        if (minRating != null) {
            reviews = reviews.parallelStream()
                    .filter(review ->
                            review.rating().compareTo(minRating) >= 0
                    )
                    .toList();
        }

        if (sortBy == null) {
            return reviews;
        }

        Comparator<ParsedReview> comparator = switch (sortBy) {
            case "publishedAt" ->
                    Comparator.comparing(ParsedReview::publishedAt);
            case "rating" ->
                    Comparator.comparing(ParsedReview::rating);
            default ->
                    throw new IllegalArgumentException(
                            "Unsupported sortBy: " + sortBy
                    );
        };

        if ("desc".equalsIgnoreCase(direction)) {
            comparator = comparator.reversed();
        } else if (!"asc".equalsIgnoreCase(direction)) {
            throw new IllegalArgumentException(
                    "Unsupported direction: " + direction
            );
        }

        return reviews.parallelStream()
                .sorted(comparator)
                .toList();
    }

    public interface SnapshotReader {

        List<ParsedReview> findAll();

        List<ParsedReview> findBySource(long sourceId);
    }
}
