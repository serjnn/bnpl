package com.bnpl.scoring.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
@Table(name = "customer_exposure", schema = "scoring_schema")
public class CustomerExposureEntity implements Persistable<UUID> {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "active_exposure", nullable = false, precision = 19, scale = 2)
    private BigDecimal activeExposure;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Transient
    private boolean newEntity = true;

    protected CustomerExposureEntity() {
        this.newEntity = false;
    }

    public CustomerExposureEntity(UUID userId, BigDecimal activeExposure, Instant updatedAt) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.activeExposure = Objects.requireNonNull(activeExposure, "activeExposure must not be null");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public UUID getId() {
        return userId;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    public UUID getUserId() {
        return userId;
    }

    public BigDecimal getActiveExposure() {
        return activeExposure;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
