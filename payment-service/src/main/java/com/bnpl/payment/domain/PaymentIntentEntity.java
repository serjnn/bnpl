package com.bnpl.payment.domain;

import com.bnpl.common.enums.PaymentStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "payment_intents", schema = "payment_schema")
public class PaymentIntentEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "idempotency_key", nullable = false, unique = true, length = 128)
    private String idempotencyKey;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "installment_id")
    private UUID installmentId;

    @Column(name = "installment_number")
    private Integer installmentNumber;

    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "card_mask", nullable = false, length = 32)
    private String cardMask;

    @Column(name = "card_token", nullable = false, length = 128)
    private String cardToken;

    @Column(name = "card_blind_hash", nullable = false, length = 128)
    private String cardBlindHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private PaymentStatus status;

    @Column(name = "external_tx_id", length = 128)
    private String externalTxId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Transient
    private boolean newEntity = true;

    protected PaymentIntentEntity() {
        this.newEntity = false;
    }

    public PaymentIntentEntity(UUID id,
                               String idempotencyKey,
                               UUID orderId,
                               UUID userId,
                               UUID installmentId,
                               Integer installmentNumber,
                               BigDecimal amount,
                               String currency,
                               String cardMask,
                               String cardToken,
                               String cardBlindHash,
                               PaymentStatus status,
                               Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        this.orderId = Objects.requireNonNull(orderId, "orderId must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.installmentId = installmentId;
        this.installmentNumber = installmentNumber;
        this.amount = Objects.requireNonNull(amount, "amount must not be null");
        this.currency = Objects.requireNonNull(currency, "currency must not be null");
        this.cardMask = Objects.requireNonNull(cardMask, "cardMask must not be null");
        this.cardToken = Objects.requireNonNull(cardToken, "cardToken must not be null");
        this.cardBlindHash = Objects.requireNonNull(cardBlindHash, "cardBlindHash must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.version = 0L;
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    public void markSucceeded(String externalTxId) {
        this.status = PaymentStatus.SUCCEEDED;
        this.externalTxId = externalTxId;
    }

    public void markFailed(String externalTxId) {
        this.status = PaymentStatus.FAILED;
        this.externalTxId = externalTxId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getInstallmentId() {
        return installmentId;
    }

    public Integer getInstallmentNumber() {
        return installmentNumber;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getCardMask() {
        return cardMask;
    }

    public String getCardToken() {
        return cardToken;
    }

    public String getCardBlindHash() {
        return cardBlindHash;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getExternalTxId() {
        return externalTxId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Long getVersion() {
        return version;
    }
}
