package ru.student.reviewparser.collector;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.student.reviewparser.H2StorageTestContext;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.source.SourceRegistry;
import ru.student.reviewparser.source.SourceStorage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReviewH2StorageMetricsTest {

    private static final long SOURCE_ID = 1L;

    private static final String SOURCE_URL =
            "https://apps.apple.com/ru/app/test/id123456789";

    private EmbeddedDatabase database;

    private AnnotationConfigApplicationContext context;

    private JdbcTemplate jdbcTemplate;

    private TransactionTemplate transactionTemplate;

    private SimpleMeterRegistry registry;

    private ReviewStorage storage;

    @BeforeEach
    void setUp() throws IOException {
        database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("schema.sql")
                .build();

        jdbcTemplate = new JdbcTemplate(database);

        registry = new SimpleMeterRegistry();

        ParserMetrics metrics = new ParserMetrics(registry);

        context = H2StorageTestContext.create(database, metrics);

        transactionTemplate = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class)
        );

        SourceStorage sourceStorage =
                context.getBean(SourceStorage.class);

        storage = context.getBean(ReviewStorage.class);

        sourceStorage.save(
                List.of(
                        new SourceRegistry.Source(
                                SOURCE_ID,
                                SOURCE_URL
                        )
                )
        );
    }

    @AfterEach
    void tearDown() {
        try {
            if (context != null) {
                context.close();
            }
        } finally {
            try {
                if (registry != null) {
                    registry.close();
                }
            } finally {
                if (database != null) {
                    database.shutdown();
                }
            }
        }
    }

    @Test
    void countsCommittedReviewRows() throws IOException {
        assertEquals(0.0, recordsWritten());
        assertEquals(0L, storedRowCount());

        List<ParsedReview> reviews = List.of(
                review("review-1"),
                review("review-2")
        );

        storage.save(Map.of(SOURCE_ID, reviews));

        assertEquals(2.0, recordsWritten());
        assertEquals(2L, storedRowCount());

        assertEquals(
                reviews,
                storage.load().get(SOURCE_ID)
        );
    }

    @Test
    void countsRepeatedWritesButNotDeletes()
            throws IOException {

        List<ParsedReview> reviews = List.of(
                review("review-1"),
                review("review-2")
        );

        storage.save(Map.of(SOURCE_ID, reviews));

        assertEquals(2.0, recordsWritten());
        assertEquals(2L, storedRowCount());

        storage.save(Map.of(SOURCE_ID, reviews));

        assertEquals(4.0, recordsWritten());
        assertEquals(2L, storedRowCount());

        storage.save(Map.of(SOURCE_ID, List.of()));

        assertEquals(4.0, recordsWritten());
        assertEquals(0L, storedRowCount());
    }

    @Test
    void countsOnlyUpdatedSourceRows()
            throws IOException {

        long otherSourceId = 2L;

        SourceStorage sourceStorage =
                context.getBean(SourceStorage.class);

        sourceStorage.save(
                List.of(
                        new SourceRegistry.Source(
                                otherSourceId,
                                "https://apps.apple.com/ru/app/other/id987654321"
                        )
                )
        );

        List<ParsedReview> firstSource = List.of(
                review("review-1"),
                review("review-2")
        );

        List<ParsedReview> otherSource = List.of(
                review("other-review")
        );

        Map<Long, List<ParsedReview>> snapshots = Map.of(
                SOURCE_ID, firstSource,
                otherSourceId, otherSource
        );

        storage.save(snapshots);

        assertEquals(3.0, recordsWritten());
        assertEquals(3L, storedRowCount());

        storage.saveUpdatedSource(SOURCE_ID, snapshots);

        assertEquals(
                5.0,
                recordsWritten(),
                "Only the updated source must be written again"
        );

        assertEquals(3L, storedRowCount());
        assertEquals(snapshots, storage.load());
    }

    @Test
    void doesNotCountRowsFromFailedTransaction()
            throws IOException {

        ParsedReview original = review("original");

        storage.save(
                Map.of(SOURCE_ID, List.of(original))
        );

        assertEquals(1.0, recordsWritten());

        ParsedReview duplicate = review("duplicate");

        assertThrows(
                IOException.class,
                () -> storage.saveUpdatedSource(
                        SOURCE_ID,
                        Map.of(
                                SOURCE_ID,
                                List.of(duplicate, duplicate)
                        )
                )
        );

        assertEquals(1.0, recordsWritten());
        assertEquals(1L, storedRowCount());

        assertEquals(
                List.of(original),
                storage.load().get(SOURCE_ID)
        );
    }

    @Test
    void countsWritesOnlyAfterOuterTransactionCommits()
            throws IOException {

        List<ParsedReview> reviews = List.of(
                review("review-1"),
                review("review-2")
        );

        transactionTemplate.executeWithoutResult(status -> {
            saveInsideTransaction(
                    Map.of(SOURCE_ID, reviews)
            );

            assertEquals(2L, storedRowCount());

            assertEquals(
                    0.0,
                    recordsWritten(),
                    "Counter must not increase before commit"
            );
        });

        assertEquals(2.0, recordsWritten());
        assertEquals(2L, storedRowCount());

        assertEquals(
                reviews,
                storage.load().get(SOURCE_ID)
        );
    }

    @Test
    void doesNotCountWritesAfterOuterTransactionRollback()
            throws IOException {

        ParsedReview original = review("original");

        storage.save(
                Map.of(SOURCE_ID, List.of(original))
        );

        assertEquals(1.0, recordsWritten());

        transactionTemplate.executeWithoutResult(status -> {
            saveInsideTransaction(
                    Map.of(
                            SOURCE_ID,
                            List.of(
                                    review("review-1"),
                                    review("review-2")
                            )
                    )
            );

            assertEquals(2L, storedRowCount());
            assertEquals(1.0, recordsWritten());

            status.setRollbackOnly();
        });

        assertEquals(1.0, recordsWritten());
        assertEquals(1L, storedRowCount());

        assertEquals(
                List.of(original),
                storage.load().get(SOURCE_ID)
        );
    }

    private void saveInsideTransaction(
            Map<Long, List<ParsedReview>> snapshots
    ) {
        try {
            storage.save(snapshots);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private double recordsWritten() {
        return registry.get("review.db.records.written")
                .counter()
                .count();
    }

    private long storedRowCount() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reviews",
                Long.class
        );
    }

    private static ParsedReview review(String externalId) {
        return new ParsedReview(
                externalId,
                SOURCE_URL,
                "Test Author",
                "Test Title",
                "Test Content " + externalId,
                new BigDecimal("5"),
                LocalDate.of(2026, 10, 20)
        );
    }
}
