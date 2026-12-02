package com.bnpl.common.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * Claimed outbox row returned atomically by PostgreSQL {@code FOR UPDATE SKIP LOCKED}.
 */
public record OutboxClaimedMessage(
        UUID id,
        String aggregateType,
        UUID aggregateId,
        String topic,
        String eventType,
        String eventKey,
        String payload,
        String headers,
        int retryCount,
        Instant createdAt
) {}
