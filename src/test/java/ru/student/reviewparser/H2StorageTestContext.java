package ru.student.reviewparser;

import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import ru.student.reviewparser.collector.ReviewH2Storage;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.source.SourceH2Storage;

import javax.sql.DataSource;

public final class H2StorageTestContext {

    private H2StorageTestContext() {
    }

    public static AnnotationConfigApplicationContext create(
            DataSource dataSource,
            ParserMetrics metrics
    ) {
        AnnotationConfigApplicationContext context =
                new AnnotationConfigApplicationContext();

        context.register(TransactionConfiguration.class);

        context.registerBean(
                "transactionManager",
                PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource)
        );

        context.registerBean(
                "sourceStorage",
                SourceH2Storage.class,
                () -> new SourceH2Storage(
                        new JdbcTemplate(dataSource)
                )
        );

        context.registerBean(
                "reviewStorage",
                ReviewH2Storage.class,
                () -> new ReviewH2Storage(
                        new JdbcTemplate(dataSource),
                        metrics
                )
        );

        try {
            context.refresh();
            return context;

        } catch (RuntimeException | Error exception) {
            context.close();
            throw exception;
        }
    }

    @EnableTransactionManagement
    static class TransactionConfiguration {
    }
}
