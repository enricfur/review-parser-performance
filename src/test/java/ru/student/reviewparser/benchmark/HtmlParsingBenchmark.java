package ru.student.reviewparser.benchmark;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.openjdk.jmh.annotations.*;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.parser.DostupnoePravoReviewParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(
        value = 2,
        jvmArgsAppend = {
                "-Xms256m",
                "-Xmx1024m",
                "-XX:+UseG1GC"
        }
)
@Threads(1)
public class HtmlParsingBenchmark {

    private static final String SOURCE_URL =
            "https://dostupnoepravo.ru/review/companies/310-yuridicheskaya-kollegiya";

    private final DostupnoePravoReviewParser parser =
            new DostupnoePravoReviewParser();

    @Param({"100", "1000", "10000"})
    public int size;

    private List<String> cards;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        String fixture = Files.readString(
                Path.of(
                        "performance",
                        "fixtures",
                        "html",
                        "legal-college.html"
                ),
                StandardCharsets.UTF_8
        );

        var templates = Jsoup.parse(fixture)
                .select(".review-single[data-id]");

        List<String> generatedCards = new ArrayList<>();

        for (int i = 0; i < size; i++) {
            Element card = templates
                    .get(i % templates.size())
                    .clone();

            card.attr("data-id", Integer.toString(i + 1));

            generatedCards.add(card.outerHtml());
        }

        cards = List.copyOf(generatedCards);

        List<ParsedReview> expected = parseWithFor();

        if (expected.size() != size
                || !expected.equals(parseWithStream())
                || !expected.equals(parseWithParallelStream())) {

            throw new IllegalStateException(
                    "HTML benchmark results are not equivalent"
            );
        }
    }

    @Benchmark
    public List<ParsedReview> parseWithFor() {
        List<ParsedReview> reviews = new ArrayList<>();

        for (String card : cards) {
            reviews.add(parseCard(card));
        }

        return List.copyOf(reviews);
    }

    @Benchmark
    public List<ParsedReview> parseWithStream() {
        return cards.stream()
                .map(this::parseCard)
                .toList();
    }

    @Benchmark
    public List<ParsedReview> parseWithParallelStream() {
        return cards.parallelStream()
                .map(this::parseCard)
                .toList();
    }

    private ParsedReview parseCard(String cardHtml) {
        return parser.parseCard(cardHtml, SOURCE_URL);
    }
}
