package com.bnpl.scoring.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "scoring_decisions", schema = "scoring_schema")
public class ScoringDecisionEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "order_id", nullable = false, unique = true, updatable = false)
    private UUID orderId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "order_amount", nullable = false, updatable = false, precision = 19, scale = 2)
    private BigDecimal orderAmount;

    @Enumerated(EnumType.STRING)
    @Column(name = "track", nullable = false, updatable = false, length = 32)
    private ScoringTrack track;

    @Column(name = "pdn_ratio", updatable = false, precision = 9, scale = 4)
    private BigDecimal pdnRatio;

    @Column(name = "score", nullable = false, updatable = false)
    private int score;

    @Enumerated(EnumType.STRING)
    @Column(name = "decision", nullable = false, updatable = false, length = 32)
    private ScoringDecision decision;

    @Column(name = "rejection_reason", updatable = false, length = 255)
    private String rejectionReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected ScoringDecisionEntity() {
        this.newEntity = false;
    }

    public ScoringDecisionEntity(UUID id,
                                 UUID orderId,
                                 UUID userId,
                                 BigDecimal orderAmount,
                                 ScoringTrack track,
                                 BigDecimal pdnRatio,
                                 int score,
                                 ScoringDecision decision,
                                 String rejectionReason,
                                 Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.orderId = Objects.requireNonNull(orderId, "orderId must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.orderAmount = Objects.requireNonNull(orderAmount, "orderAmount must not be null");
        this.track = Objects.requireNonNull(track, "track must not be null");
        this.pdnRatio = pdnRatio;
        this.score = score;
        this.decision = Objects.requireNonNull(decision, "decision must not be null");
        this.rejectionReason = rejectionReason;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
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

    public UUID getOrderId() {
        return orderId;
    }

    public UUID getUserId() {
        return userId;
    }

    public BigDecimal getOrderAmount() {
        return orderAmount;
    }

    public ScoringTrack getTrack() {
        return track;
    }

    public BigDecimal getPdnRatio() {
        return pdnRatio;
    }

    public int getScore() {
        return score;
    }

    public ScoringDecision getDecision() {
        return decision;
    }

    public String getRejectionReason() {
        return rejectionReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
