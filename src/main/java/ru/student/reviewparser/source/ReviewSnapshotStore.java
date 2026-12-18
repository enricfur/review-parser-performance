package ru.student.reviewparser.source;

import ru.student.reviewparser.collector.ReviewStorage;
import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages immutable review snapshots and their persistence.
 *
 * Writes must be serialized by the owning SourceService.
 * Reads can safely access the published snapshot independently.
 */
final class ReviewSnapshotStore {

    private final ReviewStorage storage;

    private volatile Map<Long, List<ParsedReview>> reviewsBySource;

    ReviewSnapshotStore(ReviewStorage storage) {
        this.storage = storage;

        Map<Long, List<ParsedReview>> initial =
                new LinkedHashMap<>();

        if (storage != null) {
            try {
                Map<Long, List<ParsedReview>> restored =
                        storage.load();

                for (Map.Entry<Long, List<ParsedReview>> entry
                        : restored.entrySet()) {

                    initial.put(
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

        this.reviewsBySource =
                Collections.unmodifiableMap(initial);
    }

    /**
     * Publishes a new snapshot only after successful persistence.
     * The supplied list must be immutable.
     */
    void replace(
            long sourceId,
            List<ParsedReview> snapshot
    ) throws IOException {

        Map<Long, List<ParsedReview>> updated =
                new LinkedHashMap<>(reviewsBySource);

        updated.put(sourceId, snapshot);

        Map<Long, List<ParsedReview>> nextSnapshot =
                Collections.unmodifiableMap(updated);

        if (storage != null) {
            storage.saveUpdatedSource(
                    sourceId,
                    nextSnapshot
            );
        }

        reviewsBySource = nextSnapshot;
    }

    List<ParsedReview> findAll() {
        Map<Long, List<ParsedReview>> current =
                reviewsBySource;

        List<ParsedReview> result = new ArrayList<>();

        for (List<ParsedReview> reviews : current.values()) {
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
