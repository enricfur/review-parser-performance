package ru.student.reviewparser.metrics;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.parser.AppleFeedParser;
import ru.student.reviewparser.parser.DostupnoePravoReviewParser;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ParserMetricsTest {

    private static final String APP_URL =
            "https://apps.apple.com/ru/app/test/id123456789";

    private static final String REVIEW_URL =
            "https://dostupnoepravo.ru/survey/97150-test";

    private static final String OBJECT_URL =
            "https://dostupnoepravo.ru/review/companies/310-test";

    private static final String VALID_JSON = """
            {
              "feed": {
                "entry": [
                  {
                    "id": {"label": "review-1"},
                    "author": {
                      "name": {"label": "Test Author"}
                    },
                    "title": {"label": "Test Title"},
                    "content": {"label": "Test Content"},
                    "im:rating": {"label": "5"},
                    "updated": {
                      "label": "2026-10-29T00:41:43-07:00"
                    }
                  }
                ]
              }
            }
            """;

    private static final String VALID_HTML = """
            <div id="single-review-page-v2">
              <div class="single-review-v3">
                <span class="review-rating-stars-number">5</span>
                <h1 class="title-reviews">Test Title</h1>
                <div class="review-text">Test Content</div>
                <div class="client-name">Test Author</div>
                <div class="review-date-city">
                  <span>21.04.2026</span>
                </div>
              </div>
            </div>
            """;

    private static final String VALID_CARD_HTML = """
            <div class="review-single" data-id="97149">
              <span class="review-rating-stars-number">5</span>
              <div class="review-text">Test Content</div>
              <span class="review-object-name">Test Title</span>
              <div class="client-name">Test Author</div>
              <div class="review-date-city">
                <span>21.04.2026</span>
              </div>
            </div>
            """;

    private final MockClock clock = new MockClock();

    private final SimpleMeterRegistry registry =
            new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);

    private final ParserMetrics metrics =
            new ParserMetrics(registry);

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void registersTimersAndCounters() {
        assertEquals(7, registry.getMeters().size());

        assertEquals(
                0L,
                timer("review.collection.duration").count()
        );

        assertEquals(
                0L,
                timer("review.parser.duration").count()
        );

        assertEquals(
                0.0,
                counter("review.collection.success")
        );

        assertEquals(
                0.0,
                counter("review.collection.failure")
        );

        assertEquals(
                0.0,
                counter("review.parser.success")
        );

        assertEquals(
                0.0,
                counter("review.parser.failure")
        );

        assertEquals(
                0.0,
                counter("review.db.records.written")
        );
    }

    @Test
    void recordsSuccessfulParsing() {
        String result = metrics.recordParsing(() -> {
            clock.add(Duration.ofMillis(25));
            return "parsed";
        });

        assertEquals("parsed", result);

        assertEquals(
                1.0,
                counter("review.parser.success")
        );

        assertEquals(
                0.0,
                counter("review.parser.failure")
        );

        Timer timer = timer("review.parser.duration");

        assertEquals(1L, timer.count());

        assertEquals(
                25.0,
                timer.totalTime(TimeUnit.MILLISECONDS),
                0.001
        );
    }

    @Test
    void recordsFailedParsingAndPreservesException() {
        IllegalArgumentException expected =
                new IllegalArgumentException("Invalid input");

        IllegalArgumentException actual = assertThrows(
                IllegalArgumentException.class,
                () -> metrics.recordParsing(() -> {
                    clock.add(Duration.ofMillis(15));
                    throw expected;
                })
        );

        assertSame(expected, actual);

        assertEquals(
                0.0,
                counter("review.parser.success")
        );

        assertEquals(
                1.0,
                counter("review.parser.failure")
        );

        Timer timer = timer("review.parser.duration");

        assertEquals(1L, timer.count());

        assertEquals(
                15.0,
                timer.totalTime(TimeUnit.MILLISECONDS),
                0.001
        );
    }

    @Test
    void recordsSuccessfulAndFailedCollections() {
        Timer.Sample successful = metrics.startCollection();

        clock.add(Duration.ofMillis(100));

        metrics.finishCollection(successful, true);

        Timer.Sample failed = metrics.startCollection();

        clock.add(Duration.ofMillis(50));

        metrics.finishCollection(failed, false);

        assertEquals(
                1.0,
                counter("review.collection.success")
        );

        assertEquals(
                1.0,
                counter("review.collection.failure")
        );

        Timer timer = timer("review.collection.duration");

        assertEquals(2L, timer.count());

        assertEquals(
                150.0,
                timer.totalTime(TimeUnit.MILLISECONDS),
                0.001
        );
    }

    @Test
    void countsOnlyPositiveDatabaseWrites() {
        metrics.recordDatabaseWrites(3);
        metrics.recordDatabaseWrites(2);
        metrics.recordDatabaseWrites(0);
        metrics.recordDatabaseWrites(-1);

        assertEquals(
                5.0,
                counter("review.db.records.written")
        );
    }

    @Test
    void recordsAppleParserSuccessAndFailure() {
        AppleFeedParser parser = new AppleFeedParser(metrics);

        List<ParsedReview> reviews =
                parser.parse(VALID_JSON, APP_URL);

        assertEquals(1, reviews.size());

        assertEquals(
                "review-1",
                reviews.getFirst().externalId()
        );

        assertEquals(
                List.of(),
                parser.parse(
                        """
                        {"feed": {"entry": []}}
                        """,
                        APP_URL
                )
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> parser.parse("{invalid json", APP_URL)
        );

        assertEquals(
                2.0,
                counter("review.parser.success")
        );

        assertEquals(
                1.0,
                counter("review.parser.failure")
        );

        assertEquals(
                3L,
                timer("review.parser.duration").count()
        );
    }

    @Test
    void recordsHtmlParserSuccessAndFailure() {
        DostupnoePravoReviewParser parser =
                new DostupnoePravoReviewParser(metrics);

        ParsedReview review =
                parser.parse(VALID_HTML, REVIEW_URL);

        assertEquals("Test Author", review.author());
        assertEquals("Test Title", review.title());

        assertThrows(
                IllegalArgumentException.class,
                () -> parser.parse("<html></html>", REVIEW_URL)
        );

        assertEquals(
                1.0,
                counter("review.parser.success")
        );

        assertEquals(
                1.0,
                counter("review.parser.failure")
        );

        assertEquals(
                2L,
                timer("review.parser.duration").count()
        );
    }

    @Test
    void recordsHtmlCardParserSuccessAndFailure() {
        DostupnoePravoReviewParser parser =
                new DostupnoePravoReviewParser(metrics);

        ParsedReview review =
                parser.parseCard(VALID_CARD_HTML, OBJECT_URL);

        assertEquals("Test Author", review.author());
        assertEquals("Test Title", review.title());

        assertThrows(
                IllegalArgumentException.class,
                () -> parser.parseCard("<div></div>", OBJECT_URL)
        );

        assertEquals(
                1.0,
                counter("review.parser.success")
        );

        assertEquals(
                1.0,
                counter("review.parser.failure")
        );

        assertEquals(
                2L,
                timer("review.parser.duration").count()
        );
    }

    private double counter(String name) {
        return registry.get(name).counter().count();
    }

    private Timer timer(String name) {
        return registry.get(name).timer();
    }
}
