package ru.student.reviewparser.source;

import java.util.Objects;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.logging.Logger;

public class ExecutorStatusLogger implements AutoCloseable {

    private static final Logger LOGGER =
            Logger.getLogger(ExecutorStatusLogger.class.getName());

    static final long DEFAULT_INTERVAL_SECONDS = 30;

    private final ThreadPoolExecutor executor;
    private final long intervalMillis;
    private final Thread thread;

    public ExecutorStatusLogger(ThreadPoolExecutor executor) {
        this(executor, DEFAULT_INTERVAL_SECONDS);
    }

    public ExecutorStatusLogger(
            ThreadPoolExecutor executor,
            long intervalSeconds
    ) {
        this.executor = Objects.requireNonNull(executor);

        if (intervalSeconds <= 0
                || intervalSeconds > Long.MAX_VALUE / 1000) {

            throw new IllegalArgumentException(
                    "Executor status logging interval is out of range"
            );
        }

        this.intervalMillis = intervalSeconds * 1000;

        this.thread = new Thread(
                this::logPeriodically,
                "review-status-logger"
        );

        this.thread.setDaemon(true);
    }

    public void start() {
        thread.start();
    }

    private void logPeriodically() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(intervalMillis);

                LOGGER.info(
                        "Review executor: active="
                                + executor.getActiveCount()
                                + ", queued="
                                + executor.getQueue().size()
                                + ", completed="
                                + executor.getCompletedTaskCount()
                );

            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        thread.interrupt();
    }
}
