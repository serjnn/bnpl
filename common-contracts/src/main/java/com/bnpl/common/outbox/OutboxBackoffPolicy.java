package com.bnpl.common.outbox;

import java.time.Duration;
import java.time.Instant;

/**
 * Exponential retry backoff helper for transactional outbox dispatchers.
 */
public final class OutboxBackoffPolicy {

    public static final int DEFAULT_MAX_RETRIES = 10;
    private static final long MAX_BACKOFF_SECONDS = 600L;

    private OutboxBackoffPolicy() {}

    public static Instant computeNextAttemptAt(Instant now, int newRetryCount) {
        int clampedShift = Math.min(Math.max(newRetryCount, 1), 10);
        long delaySeconds = Math.min(MAX_BACKOFF_SECONDS, 1L << clampedShift);
        return now.plus(Duration.ofSeconds(delaySeconds));
    }

    public static String truncateError(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= 1000 ? message : message.substring(0, 1000);
    }
}
