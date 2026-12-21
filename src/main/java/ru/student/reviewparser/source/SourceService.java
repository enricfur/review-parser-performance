package ru.student.reviewparser.source;

import jakarta.annotation.PreDestroy;
import ru.student.reviewparser.collector.ReviewCollectionService;
import ru.student.reviewparser.collector.ReviewCollector;
import ru.student.reviewparser.collector.ReviewStorage;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.query.ReviewQueryService;
import ru.student.reviewparser.tracing.ReviewTracing;
import ru.student.reviewparser.tracing.ReviewTracing.Outcome;
import ru.student.reviewparser.tracing.ReviewTracing.Stage;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * Coordinates source registration, review collection and queries.
 */
public class SourceService {

    private final SourceRegistry registry;
    private final ReviewCollectionService collectionService;
    private final ReviewQueryService queryService;
    private final ReviewTracing tracing;

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector
    ) {
        this(registry, collector, 0, null);
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds
    ) {
        this(registry, collector, scheduleIntervalSeconds, null);
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds,
            ReviewStorage reviewStorage
    ) {
        this(
                registry,
                collector,
                scheduleIntervalSeconds,
                reviewStorage,
                null
        );
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds,
            ReviewStorage reviewStorage,
            ParserMetrics metrics
    ) {
        this(
                registry,
                collector,
                scheduleIntervalSeconds,
                reviewStorage,
                metrics,
                ExecutorStatusLogger.DEFAULT_INTERVAL_SECONDS
        );
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds,
            ReviewStorage reviewStorage,
            ParserMetrics metrics,
            long statusLogIntervalSeconds
    ) {
        this(
                registry,
                collector,
                scheduleIntervalSeconds,
                reviewStorage,
                metrics,
                statusLogIntervalSeconds,
                ReviewTracing.disabled()
        );
    }

    public SourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            long scheduleIntervalSeconds,
            ReviewStorage reviewStorage,
            ParserMetrics metrics,
            long statusLogIntervalSeconds,
            ReviewTracing tracing
    ) {
        this.registry = Objects.requireNonNull(registry);
        Objects.requireNonNull(collector);
        this.tracing = Objects.requireNonNull(tracing);

        if (scheduleIntervalSeconds < 0) {
            throw new IllegalArgumentException(
                    "Schedule interval cannot be negative"
            );
        }

        ReviewSnapshotStore reviewSnapshots =
                new ReviewSnapshotStore(reviewStorage);

        this.queryService = new ReviewQueryService(
                id -> this.registry.findById(id) != null,
                reviewSnapshots
        );

        this.collectionService = new ReviewCollectionService(
                collector,
                () -> this.registry.findAll()
                        .stream()
                        .map(SourceService::toCollectionTarget)
                        .toList(),
                reviewSnapshots::replace,
                metrics,
                scheduleIntervalSeconds,
                statusLogIntervalSeconds,
                tracing
        );
    }

    public SourceRegistry.Source registerAndCollect(
            String url
    ) throws IOException, InterruptedException {

        SourceRegistry.Source source =
                registerSource(url);

        collectionService.collectSynchronously(
                toCollectionTarget(source)
        );

        return source;
    }

    public SourceRegistry.Source registerAndCollectAsync(
            String url
    ) {
        SourceRegistry.Source source =
                registerSource(url);

        collectionService.collectAsync(
                toCollectionTarget(source)
        );

        return source;
    }

    private SourceRegistry.Source registerSource(
            String url
    ) {
        Stage registrationStage =
                tracing.start("review.source.register");

        try (var scope = registrationStage.openScope()) {

            SourceRegistry.Source source =
                    registry.register(url);

            registrationStage.finish(Outcome.SUCCESS);

            return source;

        } catch (RuntimeException | Error failure) {
            registrationStage.fail(failure);

            throw failure;
        }
    }

    public String findCollectionStatus(long sourceId) {
        if (registry.findById(sourceId) == null) {
            throw new IllegalArgumentException(
                    "Unknown source ID: " + sourceId
            );
        }

        return collectionService.findCollectionStatus(sourceId);
    }

    public List<SourceRegistry.Source> findAllSources() {
        return registry.findAll();
    }

    public List<ParsedReview> findAllReviews() {
        return queryService.findAllReviews();
    }

    public List<ParsedReview> findReviewsBySource(
            long sourceId
    ) {
        return queryService.findReviewsBySource(sourceId);
    }

    public List<ParsedReview> findReviews(
            Long sourceId,
            BigDecimal minRating,
            String sortBy,
            String direction
    ) {
        return queryService.findReviews(
                sourceId,
                minRating,
                sortBy,
                direction
        );
    }

    private static ReviewCollectionService.CollectionTarget
    toCollectionTarget(SourceRegistry.Source source) {

        return new ReviewCollectionService.CollectionTarget(
                source.id(),
                source.url()
        );
    }

    @PreDestroy
    public void close() {
        collectionService.close();
    }
}