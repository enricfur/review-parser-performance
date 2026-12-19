package ru.student.reviewparser.collector;

import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.util.List;

@FunctionalInterface
public interface ReviewCollector {

    List<ParsedReview> collectFromObject(
            String sourceKey,
            String objectUrl
    ) throws IOException, InterruptedException;

    /**
     * Creates the initial step of a collection task.
     * Implementations may return deferred steps to release workers
     * during retry or pagination delays.
     */
    default CollectionStep startCollection(
            String sourceKey,
            String objectUrl
    ) {
        return () -> new CollectionStep.Completed(
                collectFromObject(sourceKey, objectUrl)
        );
    }
}
