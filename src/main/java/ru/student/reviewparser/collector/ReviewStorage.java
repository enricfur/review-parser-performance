package ru.student.reviewparser.collector;

import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.util.List;
import java.util.Map;

public interface ReviewStorage {

    Map<Long, List<ParsedReview>> load() throws IOException;

    void save(Map<Long, List<ParsedReview>> snapshots)
            throws IOException;

    /**
     * Persists an updated source using the supplied complete snapshot.
     * Implementations that support partial updates may persist only
     * the specified source.
     */
    default void saveUpdatedSource(
            long sourceId,
            Map<Long, List<ParsedReview>> snapshots
    ) throws IOException {

        if (!snapshots.containsKey(sourceId)) {
            throw new IllegalArgumentException(
                    "Snapshot is missing for source " + sourceId
            );
        }

        save(snapshots);
    }
}
