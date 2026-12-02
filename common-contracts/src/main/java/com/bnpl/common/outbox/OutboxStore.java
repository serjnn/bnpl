package com.bnpl.common.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * Persistence contract implemented by each service's short-transaction outbox repository service.
 */
public interface OutboxStore {

    java.util.List<OutboxClaimedMessage> claimBatch(int batchSize, Instant now, Instant staleClaimBefore);

    void markSent(UUID messageId, Instant publishedAt);

    void markRetryOrFailed(UUID messageId,
                           int nextRetryCount,
                           Instant nextAttemptAt,
                           String lastError,
                           boolean terminalFailure);
}
