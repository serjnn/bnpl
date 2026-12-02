package com.bnpl.scoring.domain;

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

@Entity
@Table(name = "card_stop_list", schema = "scoring_schema")
public class CardStopListEntity implements Persistable<String> {

    @Id
    @Column(name = "card_blind_hash", nullable = false, updatable = false, length = 64)
    private String cardBlindHash;

    @Column(name = "reason", nullable = false, length = 255)
    private String reason;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected CardStopListEntity() {
        this.newEntity = false;
    }

    public CardStopListEntity(String cardBlindHash, String reason, Instant createdAt) {
        this.cardBlindHash = Objects.requireNonNull(cardBlindHash, "cardBlindHash must not be null");
        this.reason = Objects.requireNonNull(reason, "reason must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.updatedAt = this.createdAt;
        this.active = true;
    }

    public void deactivate(Instant now) {
        this.active = false;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void reactivate(String reason, Instant now) {
        this.reason = Objects.requireNonNull(reason, "reason must not be null");
        this.active = true;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public String getId() {
        return cardBlindHash;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    public String getCardBlindHash() {
        return cardBlindHash;
    }

    public String getReason() {
        return reason;
    }

    public boolean isActive() {
        return active;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
