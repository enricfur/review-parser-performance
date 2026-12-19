package ru.student.reviewparser.collector;

import ru.student.reviewparser.model.ParsedReview;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

@FunctionalInterface
public interface CollectionStep {

    Result execute() throws IOException, InterruptedException;

    sealed interface Result permits Completed, Deferred {
    }

    record Completed(
            List<ParsedReview> reviews
    ) implements Result {

        public Completed {
            reviews = List.copyOf(reviews);
        }
    }

    record Deferred(
            long delayMillis,
            CollectionStep continuation
    ) implements Result {

        public Deferred {
            if (delayMillis < 0) {
                throw new IllegalArgumentException(
                        "Collection delay must not be negative"
                );
            }

            Objects.requireNonNull(continuation);
        }
    }

    /**
     * Compatibility adapter for explicitly synchronous callers.
     * Must not be used by asynchronous collection workers.
     */
    static List<ParsedReview> runSynchronously(
            CollectionStep initialStep
    ) throws IOException, InterruptedException {

        CollectionStep current =
                Objects.requireNonNull(initialStep);

        while (true) {
            if (Thread.interrupted()) {
                throw new InterruptedException(
                        "Collection interrupted"
                );
            }

            switch (current.execute()) {
                case Completed completed -> {
                    return completed.reviews();
                }

                case Deferred deferred -> {
                    awaitDelay(deferred.delayMillis());
                    current = deferred.continuation();
                }
            }
        }
    }

    private static void awaitDelay(
            long delayMillis
    ) throws IOException, InterruptedException {

        if (delayMillis == 0) {
            return;
        }

        CompletableFuture<Void> ready =
                new CompletableFuture<>();

        CompletableFuture.delayedExecutor(
                delayMillis,
                TimeUnit.MILLISECONDS,
                Runnable::run
        ).execute(() -> ready.complete(null));

        try {
            ready.get();

        } catch (InterruptedException exception) {
            ready.cancel(false);
            throw exception;

        } catch (ExecutionException exception) {
            throw new IOException(
                    "Collection delay failed",
                    exception.getCause()
            );
        }
    }
}
