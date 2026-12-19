package ru.student.reviewparser.collector;

import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import ru.student.reviewparser.H2StorageTestContext;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.source.SourceRegistry;
import ru.student.reviewparser.source.SourceStorage;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReviewH2StorageTest {

    @Test
    void savesAndRestoresReviewsInOrder() throws Exception {
        EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("schema.sql")
                .build();

        try (var context =
                     H2StorageTestContext.create(database, null)) {

            SourceStorage sourceStorage =
                    context.getBean(SourceStorage.class);

            ReviewStorage reviewStorage =
                    context.getBean(ReviewStorage.class);

            assertTrue(AopUtils.isAopProxy(reviewStorage));

            sourceStorage.save(List.of(
                    new SourceRegistry.Source(
                            1,
                            "https://dostupnoepravo.ru/"
                    ),
                    new SourceRegistry.Source(
                            2,
                            "https://apps.apple.com/ru/app/test/id123456789"
                    )
            ));

            assertTrue(reviewStorage.load().get(1L).isEmpty());

            ParsedReview firstReview = new ParsedReview(
                    "review-1",
                    "https://dostupnoepravo.ru/review/1",
                    "Первый автор",
                    "Первый отзыв",
                    "Текст первого отзыва",
                    new BigDecimal("5"),
                    LocalDate.of(2026, 10, 20)
            );

            ParsedReview secondReview = new ParsedReview(
                    "review-2",
                    "https://dostupnoepravo.ru/review/2",
                    "Второй автор",
                    "Второй отзыв",
                    "Текст второго отзыва",
                    new BigDecimal("4"),
                    LocalDate.of(2026, 10, 21)
            );

            ParsedReview otherSourceReview = new ParsedReview(
                    "review-3",
                    "https://apps.apple.com/ru/app/test/id123456789",
                    "Третий автор",
                    "Третий отзыв",
                    "Текст третьего отзыва",
                    new BigDecimal("5"),
                    LocalDate.of(2026, 10, 22)
            );

            Map<Long, List<ParsedReview>> snapshots =
                    new LinkedHashMap<>();

            snapshots.put(
                    1L,
                    List.of(firstReview, secondReview)
            );

            snapshots.put(
                    2L,
                    List.of(otherSourceReview)
            );

            reviewStorage.save(snapshots);

            assertEquals(
                    snapshots,
                    reviewStorage.load()
            );

            snapshots.put(1L, List.of(secondReview));

            reviewStorage.saveUpdatedSource(1L, snapshots);

            assertEquals(
                    snapshots,
                    reviewStorage.load()
            );

            snapshots.put(1L, List.of());

            reviewStorage.saveUpdatedSource(1L, snapshots);

            assertEquals(
                    snapshots,
                    reviewStorage.load()
            );

        } finally {
            database.shutdown();
        }
    }
}
