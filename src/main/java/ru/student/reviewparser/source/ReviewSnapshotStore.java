package ru.student.reviewparser.source;

import ru.student.reviewparser.collector.ReviewStorage;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.query.ReviewQueryService;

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
 * Writes are serialized by the collection service.
 * Reads can safely access the published snapshot independently.
 * The query service accesses snapshots through a read-only contract.
 */
final class ReviewSnapshotStore
        implements ReviewQueryService.SnapshotReader {

    private final ReviewStorage storage;

    private volatile Snapshot currentSnapshot;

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

        this.currentSnapshot = createSnapshot(initial);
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
                new LinkedHashMap<>(
                        currentSnapshot.reviewsBySource()
                );

        updated.put(sourceId, snapshot);

        Snapshot nextSnapshot = createSnapshot(updated);

        if (storage != null) {
            storage.saveUpdatedSource(
                    sourceId,
                    nextSnapshot.reviewsBySource()
            );
        }

        currentSnapshot = nextSnapshot;
    }

    @Override
    public List<ParsedReview> findAll() {
        return currentSnapshot.allReviews();
    }

    @Override
    public List<ParsedReview> findBySource(long sourceId) {
        return currentSnapshot.reviewsBySource()
                .getOrDefault(sourceId, List.of());
    }

    private static Snapshot createSnapshot(
            Map<Long, List<ParsedReview>> reviewsBySource
    ) {
        List<ParsedReview> allReviews = new ArrayList<>();

        for (List<ParsedReview> reviews : reviewsBySource.values()) {
            allReviews.addAll(reviews);
        }

        return new Snapshot(
                Collections.unmodifiableMap(reviewsBySource),
                List.copyOf(allReviews)
        );
    }

    private record Snapshot(
            Map<Long, List<ParsedReview>> reviewsBySource,
            List<ParsedReview> allReviews
    ) {
    }
}
