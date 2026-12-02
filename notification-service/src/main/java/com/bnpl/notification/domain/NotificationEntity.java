package com.bnpl.notification.domain;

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

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "notifications", schema = "notification_schema")
public class NotificationEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "event_id", nullable = false, unique = true, updatable = false)
    private UUID eventId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "channel", nullable = false, updatable = false, length = 16)
    private NotificationChannel channel;

    @Column(name = "template", nullable = false, updatable = false, length = 64)
    private String template;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private NotificationStatus status;

    @Column(name = "retry_count", nullable = false)
    private Integer retryCount;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_error", length = 512)
    private String lastError;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected NotificationEntity() {
        this.newEntity = false;
    }

    public NotificationEntity(UUID id,
                              UUID eventId,
                              UUID userId,
                              NotificationChannel channel,
                              String template,
                              NotificationStatus status,
                              Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.eventId = Objects.requireNonNull(eventId, "eventId must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.channel = Objects.requireNonNull(channel, "channel must not be null");
        this.template = Objects.requireNonNull(template, "template must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.retryCount = 0;
        this.nextAttemptAt = this.createdAt;
        this.updatedAt = this.createdAt;
    }

    public void markSent(Instant now) {
        this.status = NotificationStatus.SENT;
        this.lastError = null;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void recordDispatchFailure(String errorMessage, Instant now, int maxRetries, long retryBaseSeconds) {
        this.retryCount = (this.retryCount == null ? 0 : this.retryCount) + 1;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
        if (errorMessage != null && !errorMessage.isBlank()) {
            String trimmed = errorMessage.trim();
            this.lastError = trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
        }
        if (this.retryCount >= maxRetries) {
            this.status = NotificationStatus.FAILED;
        } else {
            long delaySeconds = retryBaseSeconds << Math.min(this.retryCount - 1, 6);
            this.status = NotificationStatus.RETRYING;
            this.nextAttemptAt = now.plusSeconds(delaySeconds);
        }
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

    public UUID getEventId() {
        return eventId;
    }

    public UUID getUserId() {
        return userId;
    }

    public NotificationChannel getChannel() {
        return channel;
    }

    public String getTemplate() {
        return template;
    }

    public NotificationStatus getStatus() {
        return status;
    }

    public int getRetryCount() {
        return retryCount == null ? 0 : retryCount;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public String getLastError() {
        return lastError;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
