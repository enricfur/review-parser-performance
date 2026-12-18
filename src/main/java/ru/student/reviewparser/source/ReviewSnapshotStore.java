package ru.student.reviewparser.source;

import ru.student.reviewparser.collector.ReviewStorage;
import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages review snapshots and their persistence.
 *
 * Access must be synchronized by the owning SourceService.
 */
final class ReviewSnapshotStore {

    private final ReviewStorage storage;

    private final Map<Long, List<ParsedReview>> reviewsBySource =
            new LinkedHashMap<>();

    ReviewSnapshotStore(ReviewStorage storage) {
        this.storage = storage;

        if (storage != null) {
            try {
                Map<Long, List<ParsedReview>> restored =
                        storage.load();

                for (Map.Entry<Long, List<ParsedReview>> entry
                        : restored.entrySet()) {

                    reviewsBySource.put(
                            entry.getKey(),
                            List.copyOf(entry.getValue())
                    );
                }

            } catch (IOException exception) {
                throw new UncheckedIOException(
                        "Could not load saved reviews",
                        exception
                );
            }
        }
    }

    /**
     * Replaces a source snapshot after successful persistence.
     * The supplied snapshot must be immutable.
     */
    void replace(
            long sourceId,
            List<ParsedReview> snapshot
    ) throws IOException {

        if (storage != null) {
            Map<Long, List<ParsedReview>> updated =
                    new LinkedHashMap<>(reviewsBySource);

            updated.put(sourceId, snapshot);

            storage.saveUpdatedSource(sourceId, updated);
        }

        reviewsBySource.put(sourceId, snapshot);
    }

    List<ParsedReview> findAll() {
        List<ParsedReview> result = new ArrayList<>();

        for (List<ParsedReview> reviews : reviewsBySource.values()) {
            result.addAll(reviews);
        }

        return List.copyOf(result);
    }

    List<ParsedReview> findBySource(long sourceId) {
        return reviewsBySource.getOrDefault(
                sourceId,
                List.of()
        );
    }
}
