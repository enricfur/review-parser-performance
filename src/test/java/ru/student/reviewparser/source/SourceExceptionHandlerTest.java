package ru.student.reviewparser.source;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceExceptionHandlerTest {

    @Test
    void returnsServiceUnavailableWhenExecutorRejectsTask() {
        SourceExceptionHandler handler =
                new SourceExceptionHandler();

        var response = handler.handleCollectionRejected(
                new RejectedExecutionException(
                        "Executor queue is full"
                )
        );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                response.getStatusCode()
        );

        assertEquals(
                Map.of(
                        "error", "COLLECTION_UNAVAILABLE",
                        "message",
                        "Collection service is busy or unavailable"
                ),
                response.getBody()
        );
    }

    @Test
    void logsLoadingFailureWithoutExposingSensitiveData() {
        SourceExceptionHandler handler =
                new SourceExceptionHandler();

        Logger logger = Logger.getLogger(
                SourceExceptionHandler.class.getName()
        );

        AtomicReference<LogRecord> captured =
                new AtomicReference<>();

        Handler logHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                captured.set(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        Level previousLevel = logger.getLevel();

        logger.setLevel(Level.WARNING);
        logger.addHandler(logHandler);

        try {
            IOException exception = new IOException(
                    "secret-token-123",
                    new SocketTimeoutException(
                            "private-review-content"
                    )
            );

            var response =
                    handler.handleLoadingError(exception);

            assertEquals(
                    HttpStatus.BAD_GATEWAY,
                    response.getStatusCode()
            );

            assertEquals(
                    Map.of(
                            "error", "SOURCE_LOADING_FAILED",
                            "message",
                            "Could not load reviews from source"
                    ),
                    response.getBody()
            );

            LogRecord record = captured.get();

            assertNotNull(record);
            assertEquals(Level.WARNING, record.getLevel());

            String message = record.getMessage();

            assertTrue(
                    message.contains(IOException.class.getName())
            );

            assertTrue(
                    message.contains(
                            SocketTimeoutException.class.getName()
                    )
            );

            assertTrue(message.contains(" at "));

            assertFalse(message.contains("secret-token-123"));
            assertFalse(message.contains("private-review-content"));

            assertNull(record.getThrown());

        } finally {
            logger.removeHandler(logHandler);
            logger.setLevel(previousLevel);
            logHandler.close();
        }
    }
}
