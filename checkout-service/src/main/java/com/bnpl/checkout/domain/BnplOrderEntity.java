package com.bnpl.checkout.domain;

import com.bnpl.common.enums.OrderStatus;
import com.bnpl.common.money.InstallmentPlanCalculator;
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
@Table(name = "bnpl_orders", schema = "checkout_schema")
public class BnplOrderEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "merchant_order_id", nullable = false, unique = true, length = 128)
    private String merchantOrderId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "total_amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal totalAmount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "request_hash", length = 64)
    private String requestHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private OrderStatus status;

    @Column(name = "payment_intent_id")
    private UUID paymentIntentId;

    @Column(name = "payment_external_tx_id", length = 128)
    private String paymentExternalTxId;

    @Column(name = "card_token", length = 128)
    private String cardToken;

    @Column(name = "rejection_reason", length = 256)
    private String rejectionReason;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected BnplOrderEntity() {
        this.newEntity = false;
    }

    public BnplOrderEntity(UUID id,
                           String merchantOrderId,
                           UUID userId,
                           BigDecimal totalAmount,
                           OrderStatus status,
                           Instant createdAt) {
        this(id, merchantOrderId, userId, totalAmount, InstallmentPlanCalculator.DEFAULT_CURRENCY,
                null, status, createdAt);
    }

    public BnplOrderEntity(UUID id,
                           String merchantOrderId,
                           UUID userId,
                           BigDecimal totalAmount,
                           String currency,
                           String requestHash,
                           OrderStatus status,
                           Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.merchantOrderId = Objects.requireNonNull(merchantOrderId, "merchantOrderId must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.totalAmount = Objects.requireNonNull(totalAmount, "totalAmount must not be null");
        this.currency = Objects.requireNonNull(currency, "currency must not be null");
        this.requestHash = requestHash;
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.updatedAt = this.createdAt;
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

    public void markAuthorized(UUID paymentIntentId,
                               String paymentExternalTxId,
                               String cardToken,
                               Instant now) {
        this.status = OrderStatus.AUTHORIZED;
        this.paymentIntentId = paymentIntentId;
        this.paymentExternalTxId = paymentExternalTxId;
        this.cardToken = cardToken;
        this.rejectionReason = null;
        this.updatedAt = now;
    }

    public void markAuthorized() {
        this.status = OrderStatus.AUTHORIZED;
    }

    public void markPaymentUnknown(UUID paymentIntentId, String reason, Instant now) {
        this.status = OrderStatus.PAYMENT_UNKNOWN;
        if (paymentIntentId != null) {
            this.paymentIntentId = paymentIntentId;
        }
        this.rejectionReason = reason;
        this.updatedAt = now;
    }

    public void markRejected(UUID paymentIntentId, String reason, Instant now) {
        this.status = OrderStatus.REJECTED;
        if (paymentIntentId != null) {
            this.paymentIntentId = paymentIntentId;
        }
        this.rejectionReason = reason;
        this.updatedAt = now;
    }

    public void markRejected() {
        this.status = OrderStatus.REJECTED;
    }

    public String getMerchantOrderId() {
        return merchantOrderId;
    }

    public UUID getUserId() {
        return userId;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public UUID getPaymentIntentId() {
        return paymentIntentId;
    }

    public String getPaymentExternalTxId() {
        return paymentExternalTxId;
    }

    public String getCardToken() {
        return cardToken;
    }

    public String getRejectionReason() {
        return rejectionReason;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
