package com.bnpl.common.outbox;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * PostgreSQL {@code FOR UPDATE SKIP LOCKED} claim & status transition SQL helper shared across outbox services.
 */
public final class BnplOutboxSqlSupport {

    private BnplOutboxSqlSupport() {}

    @SuppressWarnings("unchecked")
    public static List<OutboxClaimedMessage> claimBatch(EntityManager entityManager,
                                                        String qualifiedTableName,
                                                        int batchSize,
                                                        Instant now,
                                                        Instant staleClaimBefore) {
        String sql = """
                WITH next_batch AS (
                    SELECT id
                    FROM %s
                    WHERE (status = 'PENDING' AND next_attempt_at <= :nowTs)
                       OR (status = 'IN_FLIGHT' AND claimed_at <= :staleTs)
                    ORDER BY created_at ASC, id ASC
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE %s o
                SET status = 'IN_FLIGHT',
                    claimed_at = :nowTs
                FROM next_batch
                WHERE o.id = next_batch.id
                RETURNING o.id, o.aggregate_type, o.aggregate_id, o.topic, o.event_type,
                          o.event_key, o.payload::text, o.headers::text, o.retry_count, o.created_at
                """.formatted(qualifiedTableName, qualifiedTableName);

        Query query = entityManager.createNativeQuery(sql);
        query.setParameter("nowTs", Timestamp.from(now));
        query.setParameter("staleTs", Timestamp.from(staleClaimBefore));
        query.setParameter("batchSize", batchSize);

        List<Object[]> rows = query.getResultList();
        List<OutboxClaimedMessage> result = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            result.add(new OutboxClaimedMessage(
                    toUuid(row[0]),
                    (String) row[1],
                    toUuid(row[2]),
                    (String) row[3],
                    (String) row[4],
                    (String) row[5],
                    (String) row[6],
                    (String) row[7],
                    ((Number) row[8]).intValue(),
                    toInstant(row[9])
            ));
        }
        return result;
    }

    public static void markSent(EntityManager entityManager,
                                String qualifiedTableName,
                                UUID messageId,
                                Instant publishedAt) {
        String sql = """
                UPDATE %s
                SET status = 'SENT',
                    published_at = :publishedAt,
                    claimed_at = NULL,
                    last_error = NULL
                WHERE id = :id
                """.formatted(qualifiedTableName);

        entityManager.createNativeQuery(sql)
                .setParameter("publishedAt", Timestamp.from(publishedAt))
                .setParameter("id", messageId)
                .executeUpdate();
    }

    public static void markRetryOrFailed(EntityManager entityManager,
                                         String qualifiedTableName,
                                         UUID messageId,
                                         int nextRetryCount,
                                         Instant nextAttemptAt,
                                         String lastError,
                                         boolean terminalFailure) {
        String nextStatus = terminalFailure ? "FAILED" : "PENDING";
        String sql = """
                UPDATE %s
                SET status = :status,
                    retry_count = :retryCount,
                    next_attempt_at = :nextAttemptAt,
                    claimed_at = NULL,
                    last_error = :lastError
                WHERE id = :id
                """.formatted(qualifiedTableName);

        entityManager.createNativeQuery(sql)
                .setParameter("status", nextStatus)
                .setParameter("retryCount", nextRetryCount)
                .setParameter("nextAttemptAt", Timestamp.from(nextAttemptAt))
                .setParameter("lastError", OutboxBackoffPolicy.truncateError(lastError))
                .setParameter("id", messageId)
                .executeUpdate();
    }

    private static UUID toUuid(Object value) {
        if (value instanceof UUID uuid) {
            return uuid;
        }
        return UUID.fromString(value.toString());
    }

    private static Instant toInstant(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        return Instant.parse(value.toString());
    }
}
