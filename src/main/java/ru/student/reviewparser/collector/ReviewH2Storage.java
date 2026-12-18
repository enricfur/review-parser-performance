package ru.student.reviewparser.collector;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class ReviewH2Storage implements ReviewStorage {

    private static final String INSERT_REVIEW_SQL = """
            INSERT INTO reviews (
                source_id,
                external_id,
                source_url,
                author,
                title,
                content,
                rating,
                published_at,
                review_position
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final ParserMetrics metrics;

    public ReviewH2Storage(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, null);
    }

    public ReviewH2Storage(
            JdbcTemplate jdbcTemplate,
            ParserMetrics metrics
    ) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.metrics = metrics;
    }

    @Override
    public Map<Long, List<ParsedReview>> load()
            throws IOException {

        try {
            Map<Long, List<ParsedReview>> restored =
                    new LinkedHashMap<>();

            jdbcTemplate.query(
                    "SELECT id FROM sources ORDER BY id",
                    rs -> {
                        restored.put(
                                rs.getLong("id"),
                                new ArrayList<>()
                        );
                    }
            );

            jdbcTemplate.query(
                    """
                    SELECT source_id, external_id, source_url,
                           author, title, content, rating,
                           published_at
                    FROM reviews
                    ORDER BY source_id, review_position, external_id
                    """,
                    rs -> {
                        long sourceId = rs.getLong("source_id");

                        Date publishedDate =
                                rs.getDate("published_at");

                        BigDecimal rating =
                                rs.getBigDecimal("rating");

                        if (rating != null) {
                            rating = rating.stripTrailingZeros();
                        }

                        ParsedReview review = new ParsedReview(
                                rs.getString("external_id"),
                                rs.getString("source_url"),
                                rs.getString("author"),
                                rs.getString("title"),
                                rs.getString("content"),
                                rating,
                                publishedDate == null
                                        ? null
                                        : publishedDate.toLocalDate()
                        );

                        restored.computeIfAbsent(
                                sourceId,
                                ignored -> new ArrayList<>()
                        ).add(review);
                    }
            );

            Map<Long, List<ParsedReview>> result =
                    new LinkedHashMap<>();

            for (Map.Entry<Long, List<ParsedReview>> entry
                    : restored.entrySet()) {

                result.put(
                        entry.getKey(),
                        List.copyOf(entry.getValue())
                );
            }

            return java.util.Collections.unmodifiableMap(result);

        } catch (DataAccessException exception) {
            throw new IOException(
                    "Could not load reviews from H2",
                    exception
            );
        }
    }

    @Override
    @Transactional(rollbackFor = IOException.class)
    public void save(
            Map<Long, List<ParsedReview>> snapshots
    ) throws IOException {

        saveSnapshots(snapshots);
    }

    @Override
    @Transactional(rollbackFor = IOException.class)
    public void saveUpdatedSource(
            long sourceId,
            Map<Long, List<ParsedReview>> snapshots
    ) throws IOException {

        Objects.requireNonNull(snapshots);

        if (!snapshots.containsKey(sourceId)) {
            throw new IllegalArgumentException(
                    "Snapshot is missing for source " + sourceId
            );
        }

        saveSnapshots(
                Map.of(sourceId, snapshots.get(sourceId))
        );
    }

    private void saveSnapshots(
            Map<Long, List<ParsedReview>> snapshots
    ) throws IOException {

        Objects.requireNonNull(snapshots);

        if (!TransactionSynchronizationManager
                .isActualTransactionActive()) {

            throw new IllegalStateException(
                    "Review persistence requires an active transaction"
            );
        }

        Map<Long, List<ParsedReview>> sourceReviews =
                new LinkedHashMap<>();

        for (Map.Entry<Long, List<ParsedReview>> entry
                : snapshots.entrySet()) {

            Long sourceId = entry.getKey();

            if (sourceId == null || sourceId <= 0) {
                throw new IOException(
                        "Invalid source ID: " + sourceId
                );
            }

            sourceReviews.put(
                    sourceId,
                    List.copyOf(entry.getValue())
            );
        }

        try {
            long writtenRows = 0;

            for (Map.Entry<Long, List<ParsedReview>> entry
                    : sourceReviews.entrySet()) {

                long sourceId = entry.getKey();

                jdbcTemplate.update(
                        "DELETE FROM reviews WHERE source_id = ?",
                        sourceId
                );

                writtenRows += insertReviews(
                        sourceId,
                        entry.getValue()
                );
            }

            if (metrics != null && writtenRows > 0) {
                long committedRows = writtenRows;

                TransactionSynchronizationManager
                        .registerSynchronization(
                                new TransactionSynchronization() {
                                    @Override
                                    public void afterCommit() {
                                        metrics.recordDatabaseWrites(
                                                committedRows
                                        );
                                    }
                                }
                        );
            }

        } catch (DataAccessException exception) {
            throw new IOException(
                    "Could not save reviews to H2",
                    exception
            );
        }
    }

    private long insertReviews(
            long sourceId,
            List<ParsedReview> reviews
    ) {
        if (reviews.isEmpty()) {
            return 0;
        }

        int[] updateCounts = jdbcTemplate.batchUpdate(
                INSERT_REVIEW_SQL,
                new BatchPreparedStatementSetter() {

                    @Override
                    public void setValues(
                            PreparedStatement statement,
                            int position
                    ) throws SQLException {

                        ParsedReview review = reviews.get(position);

                        statement.setLong(1, sourceId);
                        statement.setString(2, review.externalId());
                        statement.setString(3, review.sourceUrl());
                        statement.setString(4, review.author());
                        statement.setString(5, review.title());
                        statement.setString(6, review.content());
                        statement.setBigDecimal(7, review.rating());
                        statement.setObject(8, review.publishedAt());
                        statement.setInt(9, position);
                    }

                    @Override
                    public int getBatchSize() {
                        return reviews.size();
                    }
                }
        );

        if (updateCounts.length != reviews.size()) {
            throw new DataIntegrityViolationException(
                    "Unexpected number of review insert results"
            );
        }

        long writtenRows = 0;

        for (int count : updateCounts) {
            if (count == 1
                    || count == Statement.SUCCESS_NO_INFO) {

                writtenRows++;

            } else {
                throw new DataIntegrityViolationException(
                        "Unexpected review insert count: " + count
                );
            }
        }

        return writtenRows;
    }
}
