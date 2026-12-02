package com.bnpl.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "payment_methods", schema = "payment_schema")
public class PaymentMethodEntity implements Persistable<String> {

    @Id
    @Column(name = "card_token", nullable = false, updatable = false, length = 128)
    private String cardToken;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "card_mask", nullable = false, length = 32)
    private String cardMask;

    @Column(name = "card_blind_hash", nullable = false, length = 128)
    private String cardBlindHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected PaymentMethodEntity() {
        this.newEntity = false;
    }

    public PaymentMethodEntity(String cardToken,
                               UUID userId,
                               String cardMask,
                               String cardBlindHash,
                               Instant createdAt) {
        this.cardToken = Objects.requireNonNull(cardToken, "cardToken must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.cardMask = Objects.requireNonNull(cardMask, "cardMask must not be null");
        this.cardBlindHash = Objects.requireNonNull(cardBlindHash, "cardBlindHash must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public String getId() {
        return cardToken;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    public String getCardToken() {
        return cardToken;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getCardMask() {
        return cardMask;
    }

    public String getCardBlindHash() {
        return cardBlindHash;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
