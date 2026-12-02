package com.bnpl.schedule.service;

import com.bnpl.common.outbox.BnplOutboxSqlSupport;
import com.bnpl.common.outbox.OutboxClaimedMessage;
import com.bnpl.common.outbox.OutboxStore;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class OutboxTransactionService implements OutboxStore {

    private static final String TABLE_NAME = "schedule_schema.outbox_messages";

    private final EntityManager entityManager;

    public OutboxTransactionService(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    @Transactional
    public List<OutboxClaimedMessage> claimBatch(int batchSize, Instant now, Instant staleClaimBefore) {
        return BnplOutboxSqlSupport.claimBatch(entityManager, TABLE_NAME, batchSize, now, staleClaimBefore);
    }

    @Override
    @Transactional
    public void markSent(UUID messageId, Instant publishedAt) {
        BnplOutboxSqlSupport.markSent(entityManager, TABLE_NAME, messageId, publishedAt);
    }

    @Override
    @Transactional
    public void markRetryOrFailed(UUID messageId,
                                  int nextRetryCount,
                                  Instant nextAttemptAt,
                                  String lastError,
                                  boolean terminalFailure) {
        BnplOutboxSqlSupport.markRetryOrFailed(
                entityManager, TABLE_NAME, messageId, nextRetryCount, nextAttemptAt, lastError, terminalFailure);
    }
}
