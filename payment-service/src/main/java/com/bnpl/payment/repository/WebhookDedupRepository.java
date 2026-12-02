package com.bnpl.payment.repository;

import com.bnpl.payment.domain.WebhookDedupEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.UUID;

@Repository
public interface WebhookDedupRepository extends JpaRepository<WebhookDedupEntity, String> {

    @Modifying
    @Query(value = "INSERT INTO payment_schema.webhook_dedup (dedup_key, payment_intent_id, processed_at) "
            + "VALUES (:dedupKey, :paymentIntentId, :processedAt) ON CONFLICT (dedup_key) DO NOTHING",
            nativeQuery = true)
    int claimWebhook(@Param("dedupKey") String dedupKey,
                     @Param("paymentIntentId") UUID paymentIntentId,
                     @Param("processedAt") Instant processedAt);
}
