package ru.student.reviewparser.source;

import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import ru.student.reviewparser.H2StorageTestContext;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceH2StorageTest {

    @Test
    void savesSourcesWithoutDuplicatesAndRollsBackConflicts()
            throws Exception {

        EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("schema.sql")
                .build();

        try (var context =
                     H2StorageTestContext.create(database, null)) {

            SourceStorage storage =
                    context.getBean(SourceStorage.class);

            assertTrue(AopUtils.isAopProxy(storage));
            assertTrue(storage.load().isEmpty());

            List<SourceRegistry.Source> sources = List.of(
                    new SourceRegistry.Source(
                            1,
                            "https://apps.apple.com/ru/app/test/id123456789"
                    ),
                    new SourceRegistry.Source(
                            2,
                            "https://dostupnoepravo.ru/"
                    )
            );

            storage.save(sources);
            assertEquals(sources, storage.load());

            storage.save(sources);
            assertEquals(sources, storage.load());

            List<SourceRegistry.Source> conflictingSources =
                    List.of(
                            new SourceRegistry.Source(
                                    3,
                                    "https://apps.apple.com/ru/app/test/id987654321"
                            ),
                            new SourceRegistry.Source(
                                    1,
                                    "https://apps.apple.com/ru/app/conflict/id111111111"
                            )
                    );

            assertThrows(
                    IOException.class,
                    () -> storage.save(conflictingSources)
            );

            assertEquals(sources, storage.load());

        } finally {
            database.shutdown();
        }
    }
}
