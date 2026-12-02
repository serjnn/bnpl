package com.bnpl.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "webhook_dedup", schema = "payment_schema")
public class WebhookDedupEntity {

    @Id
    @Column(name = "dedup_key", nullable = false, updatable = false, length = 128)
    private String dedupKey;

    @Column(name = "payment_intent_id", nullable = false)
    private UUID paymentIntentId;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    protected WebhookDedupEntity() {}
}
