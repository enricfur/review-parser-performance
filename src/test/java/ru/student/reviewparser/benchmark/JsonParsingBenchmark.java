package ru.student.reviewparser.benchmark;

import org.openjdk.jmh.annotations.*;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.parser.AppleFeedParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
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
public class JsonParsingBenchmark {

    private static final String SOURCE_URL =
            "https://apps.apple.com/ru/app/telegram/id686449807";

    private final JsonMapper mapper =
            JsonMapper.builder().build();

    @Param({"100", "1000", "10000"})
    public int size;

    private String json;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        String fixture = Files.readString(
                Path.of(
                        "performance",
                        "fixtures",
                        "json",
                        "telegram.json"
                ),
                StandardCharsets.UTF_8
        );

        JsonNode templates = mapper.readTree(fixture)
                .path("feed")
                .path("entry");

        ObjectNode root = mapper.createObjectNode();

        var entries = root
                .putObject("feed")
                .putArray("entry");

        for (int i = 0; i < size; i++) {
            ObjectNode review = (ObjectNode) templates
                    .get(i % templates.size())
                    .deepCopy();

            review.putObject("id")
                    .put("label", "benchmark-review-" + i);

            entries.add(review);
        }

        json = mapper.writeValueAsString(root);

        List<ParsedReview> expected =
                new AppleFeedParser().parse(json, SOURCE_URL);

        if (expected.size() != size
                || !expected.equals(parseWithFor())
                || !expected.equals(parseWithStream())
                || !expected.equals(parseWithParallelStream())) {

            throw new IllegalStateException(
                    "JSON benchmark results are not equivalent"
            );
        }
    }

    @Benchmark
    public List<ParsedReview> parseWithFor() {
        List<JsonNode> entries = readEntries();

        List<ParsedReview> reviews = new ArrayList<>();

        for (JsonNode entry : entries) {
            if (isReview(entry)) {
                reviews.add(parseEntry(entry));
            }
        }

        return List.copyOf(reviews);
    }

    @Benchmark
    public List<ParsedReview> parseWithStream() {
        return readEntries().stream()
                .filter(this::isReview)
                .map(this::parseEntry)
                .toList();
    }

    @Benchmark
    public List<ParsedReview> parseWithParallelStream() {
        return readEntries().parallelStream()
                .filter(this::isReview)
                .map(this::parseEntry)
                .toList();
    }

    private List<JsonNode> readEntries() {
        JsonNode entries = mapper.readTree(json)
                .path("feed")
                .path("entry");

        List<JsonNode> result = new ArrayList<>();

        for (JsonNode entry : entries) {
            result.add(entry);
        }

        return result;
    }

    private boolean isReview(JsonNode entry) {
        return !entry.path("im:rating").isMissingNode();
    }

    private ParsedReview parseEntry(JsonNode entry) {
        return new ParsedReview(
                requiredLabel(entry, "id"),
                SOURCE_URL,
                requiredLabel(entry.path("author"), "name"),
                requiredLabel(entry, "title"),
                requiredLabel(entry, "content"),
                new BigDecimal(
                        requiredLabel(entry, "im:rating")
                ),
                OffsetDateTime.parse(
                        requiredLabel(entry, "updated")
                ).toLocalDate()
        );
    }

    private String requiredLabel(
            JsonNode parent,
            String field
    ) {
        JsonNode label = parent.path(field).path("label");

        if (!label.isTextual()
                || label.asText().isBlank()) {

            throw new IllegalArgumentException(
                    "Missing or invalid Apple review field: "
                            + field
            );
        }

        return label.asText();
    }
}