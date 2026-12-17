package ru.student.reviewparser.collector;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import ru.student.reviewparser.metrics.ParserMetrics;
import ru.student.reviewparser.parser.AppleFeedParser;
import ru.student.reviewparser.parser.DostupnoePravoReviewParser;
import ru.student.reviewparser.source.SourceFileStorage;
import ru.student.reviewparser.source.SourceH2Storage;
import ru.student.reviewparser.source.SourceRegistry;
import ru.student.reviewparser.source.SourceService;
import ru.student.reviewparser.source.SourceStorage;

import java.io.IOException;
import java.nio.file.Path;

@Configuration(proxyBeanMethods = false)
public class CollectorConfiguration {

    @Bean
    public ParserMetrics parserMetrics(MeterRegistry meterRegistry) {
        return new ParserMetrics(meterRegistry);
    }

    @Bean
    public JsonLoader jsonLoader() {
        return new WebClientJsonLoader();
    }

    @Bean
    public HtmlLoader htmlLoader() {
        return new WebClientHtmlLoader();
    }

    @Bean
    public AppleFeedParser appleFeedParser(
            ParserMetrics metrics
    ) {
        return new AppleFeedParser(metrics);
    }

    @Bean
    public DostupnoePravoReviewParser dostupnoePravoReviewParser(
            ParserMetrics metrics
    ) {
        return new DostupnoePravoReviewParser(metrics);
    }

    @Bean
    public AppleReviewCollector appleReviewCollector(
            JsonLoader loader,
            AppleFeedParser parser
    ) {
        return new AppleReviewCollector(loader, parser);
    }

    @Bean
    public DostupnoePravoReviewCollector dostupnoePravoReviewCollector(
            HtmlLoader loader,
            DostupnoePravoReviewParser parser
    ) {
        return new DostupnoePravoReviewCollector(loader, parser);
    }

    @Bean
    @Primary
    public ReviewCollector reviewCollector(
            AppleReviewCollector appleCollector,
            DostupnoePravoReviewCollector dostupnoePravoCollector
    ) {
        return new RoutingReviewCollector(
                appleCollector,
                dostupnoePravoCollector
        );
    }

    @Bean
    @ConditionalOnProperty(
            name = "review.storage.mode",
            havingValue = "json",
            matchIfMissing = true
    )
    public SourceStorage sourceFileStorage(
            @Value("${review.storage.sources-file}")
            String filePath
    ) {
        return new SourceFileStorage(Path.of(filePath));
    }

    @Bean
    @ConditionalOnProperty(
            name = "review.storage.mode",
            havingValue = "json",
            matchIfMissing = true
    )
    public ReviewStorage reviewFileStorage(
            @Value("${review.storage.reviews-file}")
            String filePath
    ) {
        return new ReviewFileStorage(Path.of(filePath));
    }

    @Bean
    @ConditionalOnProperty(
            name = "review.storage.mode",
            havingValue = "h2"
    )
    public SourceStorage sourceH2Storage(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate
    ) {
        return new SourceH2Storage(
                jdbcTemplate,
                transactionTemplate
        );
    }

    @Bean
    @ConditionalOnProperty(
            name = "review.storage.mode",
            havingValue = "h2"
    )
    public ReviewStorage reviewH2Storage(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            ParserMetrics metrics
    ) {
        return new ReviewH2Storage(
                jdbcTemplate,
                transactionTemplate,
                metrics
        );
    }

    @Bean
    public SourceRegistry sourceRegistry(
            SourceStorage sourceStorage
    ) throws IOException {
        return new SourceRegistry(sourceStorage);
    }

    @Bean
    public SourceService sourceService(
            SourceRegistry registry,
            ReviewCollector collector,
            ReviewStorage reviewStorage,
            ParserMetrics metrics,
            @Value("${review.collection.schedule-interval-seconds:60}")
            long scheduleIntervalSeconds,
            @Value("${review.executor.status-log-interval-seconds:30}")
            long statusLogIntervalSeconds
    ) {
        return new SourceService(
                registry,
                collector,
                scheduleIntervalSeconds,
                reviewStorage,
                metrics,
                statusLogIntervalSeconds
        );
    }
}
