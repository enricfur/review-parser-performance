package ru.student.reviewparser.benchmark;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import ru.student.reviewparser.collector.HtmlLoader;
import ru.student.reviewparser.collector.JsonLoader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

@Configuration(proxyBeanMethods = false)
@Profile("benchmark")
public class BenchmarkConfiguration {

    private static final Path FIXTURES =
            Path.of("performance", "fixtures");

    private static final int PAGES = 3;
    private static final int JSON_REVIEWS_PER_PAGE = 50;
    private static final int HTML_REVIEWS_PER_PAGE = 20;
    private static final int OVERLOAD_SOURCES = 20;

    private static final String APPLE_FEED_BASE =
            "https://itunes.apple.com/ru/rss/customerreviews/";

    private static final String OVERLOAD_URL_BASE =
            "https://dostupnoepravo.ru/review/companies/";

    private static final Map<String, String> JSON_FIXTURES = Map.of(
            "686449807", "telegram.json",
            "389801252", "instagram.json",
            "310633997", "whatsapp.json"
    );

    private static final Map<String, String> HTML_FIXTURES = Map.of(
            "https://dostupnoepravo.ru/review/companies/310-yuridicheskaya-kollegiya",
            "legal-college.html",

            "https://dostupnoepravo.ru/review/lawyers/5010-vasev-oleg-vadimovich",
            "vasev.html",

            "https://dostupnoepravo.ru/review/lawyers/5636-ayvazyan-artem-timurovich",
            "ayvazyan.html"
    );

    @Bean
    @Primary
    public JsonLoader benchmarkJsonLoader() throws IOException {
        JsonMapper mapper = JsonMapper.builder().build();
        Map<String, String> responses = new HashMap<>();

        for (var fixture : JSON_FIXTURES.entrySet()) {
            String appId = fixture.getKey();

            var templates = mapper.readTree(
                    readFixture("json", fixture.getValue())
            ).path("feed").path("entry");

            for (int page = 1; page <= PAGES; page++) {
                ObjectNode root = mapper.createObjectNode();

                var entries = root
                        .putObject("feed")
                        .putArray("entry");

                for (int i = 0; i < JSON_REVIEWS_PER_PAGE; i++) {
                    int number =
                            (page - 1) * JSON_REVIEWS_PER_PAGE + i + 1;

                    ObjectNode review = (ObjectNode) templates
                            .get(i % templates.size())
                            .deepCopy();

                    review.putObject("id")
                            .put("label", appId + "-review-" + number);

                    entries.add(review);
                }

                String json = mapper.writeValueAsString(root);

                String suffix =
                        "id=" + appId + "/sortby=mostrecent/json";

                responses.put(
                        APPLE_FEED_BASE + "page=" + page + "/" + suffix,
                        json
                );

                if (page == 1) {
                    responses.put(
                            APPLE_FEED_BASE + suffix,
                            json
                    );
                }
            }
        }

        Map<String, String> fixtures = Map.copyOf(responses);

        return sourceUrl -> requireFixture(fixtures, sourceUrl);
    }

    @Bean
    @Primary
    public HtmlLoader benchmarkHtmlLoader() throws IOException {
        Map<String, String> responses = new HashMap<>();

        Map<String, String> htmlSources =
                new HashMap<>(HTML_FIXTURES);

        for (int i = 1; i <= OVERLOAD_SOURCES; i++) {
            String objectUrl = OVERLOAD_URL_BASE
                    + (900000 + i)
                    + "-benchmark-" + i;

            htmlSources.put(
                    objectUrl,
                    "legal-college.html"
            );
        }

        for (var fixture : htmlSources.entrySet()) {
            String objectUrl = fixture.getKey();

            Document template = Jsoup.parse(
                    readFixture("html", fixture.getValue())
            );

            Elements cards = template.select(
                    ".review-single[data-id]"
            );

            int baseId = Integer.parseInt(
                    cards.getFirst().attr("data-id")
            );

            for (int page = 1; page <= PAGES; page++) {
                Document document = Jsoup.parse(
                        "<html><head><meta charset=\"UTF-8\">"
                                + "</head><body></body></html>"
                );

                for (int i = 0; i < HTML_REVIEWS_PER_PAGE; i++) {
                    int number =
                            (page - 1) * HTML_REVIEWS_PER_PAGE + i;

                    Element card = cards
                            .get(i % cards.size())
                            .clone();

                    card.attr(
                            "data-id",
                            Integer.toString(baseId + number)
                    );

                    document.body().appendChild(card);
                }

                if (page < PAGES) {
                    document.body()
                            .appendElement("ul")
                            .addClass("pagination")
                            .appendElement("li")
                            .addClass("page-item next")
                            .appendElement("a")
                            .addClass("page-link")
                            .attr(
                                    "href",
                                    objectUrl + "?page=" + (page + 1)
                            )
                            .text("Далее");
                }

                String pageUrl = page == 1
                        ? objectUrl
                        : objectUrl + "?page=" + page;

                responses.put(pageUrl, document.outerHtml());
            }
        }

        Map<String, String> fixtures = Map.copyOf(responses);

        return sourceUrl -> requireFixture(fixtures, sourceUrl);
    }

    private static String requireFixture(
            Map<String, String> fixtures,
            String sourceUrl
    ) throws IOException {

        String response = fixtures.get(sourceUrl);

        if (response == null) {
            throw new IOException(
                    "No benchmark fixture for URL: " + sourceUrl
            );
        }

        return response;
    }

    private static String readFixture(
            String directory,
            String fileName
    ) throws IOException {

        return Files.readString(
                FIXTURES.resolve(directory).resolve(fileName),
                StandardCharsets.UTF_8
        );
    }
}