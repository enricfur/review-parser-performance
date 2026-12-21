package ru.student.reviewparser.collector;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import ru.student.reviewparser.model.ParsedReview;
import ru.student.reviewparser.parser.DostupnoePravoReviewParser;
import ru.student.reviewparser.source.SourceUrlPolicy;
import ru.student.reviewparser.tracing.ReviewTracing;
import ru.student.reviewparser.tracing.ReviewTracing.Outcome;
import ru.student.reviewparser.tracing.ReviewTracing.Stage;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public class DostupnoePravoReviewCollector implements ReviewCollector {

    private static final String HOST = "dostupnoepravo.ru";

    private static final int MAX_PAGES = 3;
    private static final long PAGE_PAUSE_MILLIS = 400;

    private static final String REVIEW_LINK_SELECTOR =
            "a.review-text-dark[href]";

    private static final String REVIEW_CARD_SELECTOR =
            ".review-single[data-id]";

    private static final String NEXT_PAGE_SELECTOR =
            "li.page-item.next:not(.disabled) a.page-link[href]";

    private final HtmlLoader loader;
    private final DostupnoePravoReviewParser parser;
    private final ReviewTracing tracing;

    public DostupnoePravoReviewCollector(
            HtmlLoader loader,
            DostupnoePravoReviewParser parser
    ) {
        this(
                loader,
                parser,
                ReviewTracing.disabled()
        );
    }

    public DostupnoePravoReviewCollector(
            HtmlLoader loader,
            DostupnoePravoReviewParser parser,
            ReviewTracing tracing
    ) {
        this.loader = Objects.requireNonNull(loader);
        this.parser = Objects.requireNonNull(parser);
        this.tracing = Objects.requireNonNull(tracing);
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

        return new HtmlCollection(
                validateObjectUrl(objectUrl)
        );
    }

    private String loadHtml(String url)
            throws IOException, InterruptedException {

        Stage loadStage =
                tracing.start("review.load.html");

        try (var scope = loadStage.openScope()) {

            String html = loader.load(url);

            loadStage.finish(Outcome.SUCCESS);

            return html;

        } catch (InterruptedException exception) {
            loadStage.finish(Outcome.CANCELLED);
            throw exception;

        } catch (IOException | RuntimeException | Error exception) {
            loadStage.fail(exception);
            throw exception;
        }
    }

    private ParsedReview parseReview(
            String html,
            String reviewUrl
    ) {
        Stage parseStage =
                tracing.start("review.parse.html.detail");

        try (var scope = parseStage.openScope()) {

            ParsedReview review =
                    parser.parse(html, reviewUrl);

            parseStage.finish(Outcome.SUCCESS);

            return review;

        } catch (RuntimeException | Error exception) {
            parseStage.fail(exception);
            throw exception;
        }
    }

    private ParsedReview parseReviewCard(
            Element card,
            String objectUrl
    ) {
        Stage parseStage =
                tracing.start("review.parse.html.card");

        try (var scope = parseStage.openScope()) {

            ParsedReview review =
                    parser.parseCardElement(card, objectUrl);

            parseStage.finish(Outcome.SUCCESS);

            return review;

        } catch (RuntimeException | Error exception) {
            parseStage.fail(exception);
            throw exception;
        }
    }

    private final class HtmlCollection implements CollectionStep {

        private final URI objectUri;

        private final List<ParsedReview> allReviews =
                new ArrayList<>();

        private final Set<String> processedIds =
                new LinkedHashSet<>();

        private URI currentPageUri;
        private int pageNumber = 1;

        private HtmlCollection(URI objectUri) {
            this.objectUri = objectUri;
            this.currentPageUri = objectUri;
        }

        @Override
        public CollectionStep.Result execute()
                throws IOException, InterruptedException {

            if (Thread.interrupted()) {
                throw new InterruptedException(
                        "Dostupnoe Pravo collection interrupted"
                );
            }

            String html = loadHtml(
                    currentPageUri.toString()
            );

            Document document = parseObjectHtml(
                    html,
                    currentPageUri
            );

            collectPageReviews(
                    document,
                    objectUri,
                    currentPageUri,
                    processedIds,
                    allReviews
            );

            if (pageNumber == MAX_PAGES) {
                return new CollectionStep.Completed(allReviews);
            }

            URI nextPageUri = findNextPage(
                    document,
                    objectUri,
                    currentPageUri,
                    pageNumber + 1
            );

            if (nextPageUri == null) {
                return new CollectionStep.Completed(allReviews);
            }

            currentPageUri = nextPageUri;
            pageNumber++;

            return new CollectionStep.Deferred(
                    PAGE_PAUSE_MILLIS,
                    this
            );
        }
    }

    private Document parseObjectHtml(
            String html,
            URI pageUri
    ) {
        Stage parseStage =
                tracing.start("review.parse.html.document");

        try (var scope = parseStage.openScope()) {

            if (html == null || html.isBlank()) {
                throw new IllegalArgumentException(
                        "Dostupnoe Pravo object HTML is empty"
                );
            }

            Document document = Jsoup.parse(
                    html,
                    pageUri.toString()
            );

            parseStage.finish(Outcome.SUCCESS);

            return document;

        } catch (RuntimeException | Error exception) {
            parseStage.fail(exception);
            throw exception;
        }
    }

    private void collectPageReviews(
            Document document,
            URI objectUri,
            URI pageUri,
            Set<String> processedIds,
            List<ParsedReview> allReviews
    ) throws IOException, InterruptedException {

        List<Element> cards = document.select(
                REVIEW_CARD_SELECTOR
        );

        if (!cards.isEmpty()) {
            collectFromCards(
                    cards,
                    objectUri,
                    processedIds,
                    allReviews
            );
            return;
        }

        List<String> reviewUrls = extractReviewUrls(
                document,
                pageUri
        );

        for (String reviewUrl : reviewUrls) {
            String reviewHtml = loadHtml(reviewUrl);

            ParsedReview review = parseReview(
                    reviewHtml,
                    reviewUrl
            );

            if (processedIds.add(review.externalId())) {
                allReviews.add(review);
            }
        }
    }

    private void collectFromCards(
            List<Element> cards,
            URI objectUri,
            Set<String> processedIds,
            List<ParsedReview> allReviews
    ) throws IOException, InterruptedException {

        for (Element card : cards) {
            String id = card.attr("data-id").strip();

            if (!id.matches("[0-9]+")) {
                throw new IllegalArgumentException(
                        "Invalid Dostupnoe Pravo review ID"
                );
            }

            if (!processedIds.add(id)) {
                continue;
            }

            String reviewUrl = findReviewUrl(
                    card,
                    objectUri
            );

            ParsedReview review;

            if (reviewUrl != null) {
                String reviewHtml = loadHtml(reviewUrl);

                review = parseReview(
                        reviewHtml,
                        reviewUrl
                );
            } else {
                review = parseReviewCard(
                        card,
                        objectUri.toString()
                );
            }

            allReviews.add(review);
        }
    }

    private URI findNextPage(
            Document document,
            URI objectUri,
            URI currentPageUri,
            int expectedPage
    ) {
        Element link = document.selectFirst(
                NEXT_PAGE_SELECTOR
        );

        if (link == null) {
            return null;
        }

        final URI nextUri;

        try {
            nextUri = currentPageUri.resolve(
                    link.attr("href").strip()
            ).normalize();
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "Invalid Dostupnoe Pravo next page URL",
                    exception
            );
        }

        String expectedQuery = "page=" + expectedPage;

        if (!isAllowedUri(nextUri)
                || !Objects.equals(
                objectUri.getRawPath(),
                nextUri.getRawPath()
        )
                || !expectedQuery.equals(
                nextUri.getRawQuery()
        )
                || nextUri.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "Unsupported Dostupnoe Pravo next page URL"
            );
        }

        return nextUri;
    }

    private String findReviewUrl(
            Element card,
            URI objectUri
    ) {
        for (Element link : card.select(
                REVIEW_LINK_SELECTOR
        )) {
            String reviewUrl = resolveReviewUrl(
                    link.attr("href"),
                    objectUri
            );

            if (reviewUrl != null) {
                return reviewUrl;
            }
        }

        return null;
    }

    private List<String> extractReviewUrls(
            Document document,
            URI pageUri
    ) {
        Set<String> links = new LinkedHashSet<>();

        for (Element element : document.select(
                REVIEW_LINK_SELECTOR
        )) {
            String reviewUrl = resolveReviewUrl(
                    element.attr("href"),
                    pageUri
            );

            if (reviewUrl != null) {
                links.add(reviewUrl);
            }
        }

        if (links.isEmpty()) {
            throw new IllegalArgumentException(
                    "No supported Dostupnoe Pravo review links found"
            );
        }

        return List.copyOf(links);
    }

    private String resolveReviewUrl(
            String href,
            URI objectUri
    ) {
        if (href == null || href.isBlank()) {
            return null;
        }

        final URI resolved;

        try {
            resolved = objectUri.resolve(
                    href.strip()
            ).normalize();
        } catch (IllegalArgumentException exception) {
            return null;
        }

        if (!isReviewUrl(resolved)) {
            return null;
        }

        return "https://" + HOST
                + resolved.getRawPath();
    }

    private URI validateObjectUrl(String objectUrl) {
        URI uri = SourceUrlPolicy.validateAndNormalize(
                objectUrl
        );

        if (!isAllowedUri(uri)
                || uri.getRawQuery() != null
                || uri.getRawPath() == null
                || !uri.getRawPath().matches(
                "/review/(?:companies|lawyers)/"
                        + "[0-9]+-[a-zA-Z0-9-]+/?"
        )) {
            throw new IllegalArgumentException(
                    "Unsupported Dostupnoe Pravo object URL"
            );
        }

        return uri;
    }

    private boolean isReviewUrl(URI uri) {
        return isAllowedUri(uri)
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null
                && uri.getRawPath() != null
                && uri.getRawPath().matches(
                "/survey/[0-9]+-[a-zA-Z0-9-]+/?"
        );
    }

    private boolean isAllowedUri(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme())
                && HOST.equalsIgnoreCase(uri.getHost())
                && uri.getRawUserInfo() == null
                && uri.getPort() == -1
                && uri.getRawFragment() == null;
    }
}