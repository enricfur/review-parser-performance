package ru.student.reviewparser.collector;

import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.parser.AppleFeedParser;
import ru.student.reviewparser.source.SourceUrlPolicy;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AppleReviewCollector implements ReviewCollector {

    private static final Pattern APP_PATH = Pattern.compile(
            "^/([a-z]{2})/app/[^/]+/id([0-9]+)$"
    );

    private static final int MAX_PAGES = 3;
    private static final int MAX_ROUNDS = 3;

    private static final Duration DEFAULT_RETRY_PAUSE =
            Duration.ofSeconds(2);

    private final JsonLoader loader;
    private final AppleFeedParser parser;
    private final Duration retryPause;

    public AppleReviewCollector(
            JsonLoader loader,
            AppleFeedParser parser
    ) {
        this(loader, parser, DEFAULT_RETRY_PAUSE);
    }

    AppleReviewCollector(
            JsonLoader loader,
            AppleFeedParser parser,
            Duration retryPause
    ) {
        this.loader = Objects.requireNonNull(loader);
        this.parser = Objects.requireNonNull(parser);
        this.retryPause = Objects.requireNonNull(retryPause);

        if (retryPause.isNegative()) {
            throw new IllegalArgumentException(
                    "Retry pause must not be negative"
            );
        }
    }

    @Override
    public List<ParsedReview> collectFromObject(
            String sourceKey,
            String objectUrl
    ) throws IOException, InterruptedException {

        return CollectionStep.runSynchronously(
                startCollection(sourceKey, objectUrl)
        );
    }

    @Override
    public CollectionStep startCollection(
            String sourceKey,
            String objectUrl
    ) {
        if (sourceKey == null || sourceKey.isBlank()) {
            throw new IllegalArgumentException(
                    "Source key must not be blank"
            );
        }

        URI appUri = SourceUrlPolicy
                .validateAndNormalize(objectUrl);

        if (!"apps.apple.com".equals(appUri.getHost())
                || appUri.getRawQuery() != null) {
            throw new IllegalArgumentException(
                    "Expected an App Store application URL"
            );
        }

        Matcher matcher = APP_PATH.matcher(appUri.getRawPath());

        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    "Invalid App Store application path"
            );
        }

        String country = matcher.group(1);
        String appId = matcher.group(2);

        String feedBase =
                "https://itunes.apple.com/"
                        + country
                        + "/rss/customerreviews/";

        String feedSuffix =
                "id=" + appId + "/sortby=mostrecent/json";

        return new AppleCollection(
                feedBase,
                feedSuffix,
                appUri.toASCIIString()
        );
    }

    private final class AppleCollection implements CollectionStep {

        private final String feedBase;
        private final String feedSuffix;
        private final String appUrl;

        private final Map<String, ParsedReview> uniqueReviews =
                new LinkedHashMap<>();

        private int page = 1;
        private int round = 0;
        private Exception lastFailure;

        private AppleCollection(
                String feedBase,
                String feedSuffix,
                String appUrl
        ) {
            this.feedBase = feedBase;
            this.feedSuffix = feedSuffix;
            this.appUrl = appUrl;
        }

        @Override
        public CollectionStep.Result execute()
                throws IOException, InterruptedException {

            while (page <= MAX_PAGES) {
                if (Thread.interrupted()) {
                    throw new InterruptedException(
                            "Apple collection interrupted"
                    );
                }

                List<ParsedReview> pageReviews =
                        loadCurrentRound();

                if (pageReviews != null) {
                    for (ParsedReview review : pageReviews) {
                        uniqueReviews.putIfAbsent(
                                review.externalId(),
                                review
                        );
                    }

                    page++;
                    round = 0;
                    lastFailure = null;

                    continue;
                }

                round++;

                if (round >= MAX_ROUNDS) {
                    throw new IOException(
                            "Apple feed returned no usable reviews after "
                                    + MAX_ROUNDS
                                    + " rounds",
                            lastFailure
                    );
                }

                long delayMillis = retryPause.toMillis();

                if (delayMillis > 0) {
                    return new CollectionStep.Deferred(
                            delayMillis,
                            this
                    );
                }
            }

            return new CollectionStep.Completed(
                    List.copyOf(uniqueReviews.values())
            );
        }

        private List<ParsedReview> loadCurrentRound()
                throws InterruptedException {

            for (String feedUrl : currentFeedUrls()) {
                if (Thread.interrupted()) {
                    throw new InterruptedException(
                            "Apple collection interrupted"
                    );
                }

                try {
                    List<ParsedReview> reviews =
                            parser.parse(
                                    loader.load(feedUrl),
                                    appUrl
                            );

                    if (!reviews.isEmpty()) {
                        return reviews;
                    }

                } catch (IOException | IllegalArgumentException exception) {
                    lastFailure = exception;
                }
            }

            return null;
        }

        private List<String> currentFeedUrls() {
            if (page == 1) {
                return List.of(
                        feedBase + feedSuffix,
                        feedBase + "page=1/" + feedSuffix
                );
            }

            return List.of(
                    feedBase + "page=" + page + "/"
                            + feedSuffix
            );
        }
    }
}
