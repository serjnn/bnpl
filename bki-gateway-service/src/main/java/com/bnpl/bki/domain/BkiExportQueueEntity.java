package com.bnpl.bki.domain;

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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "bki_export_queue", schema = "bki_schema")
public class BkiExportQueueEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "contract_id", nullable = false, updatable = false)
    private UUID contractId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, updatable = false, length = 32)
    private BkiEventType eventType;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "JSONB")
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ExportStatus status;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "retry_count", nullable = false)
    private Integer retryCount;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_error", length = 512)
    private String lastError;

    @Column(name = "export_batch_id")
    private UUID exportBatchId;

    @Column(name = "gost_digest", length = 128)
    private String gostDigest;

    @Column(name = "exported_at")
    private Instant exportedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected BkiExportQueueEntity() {
        this.newEntity = false;
    }

    public BkiExportQueueEntity(UUID id,
                                UUID contractId,
                                UUID userId,
                                BkiEventType eventType,
                                String payload,
                                ExportStatus status,
                                Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.contractId = Objects.requireNonNull(contractId, "contractId must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.eventType = Objects.requireNonNull(eventType, "eventType must not be null");
        this.payload = Objects.requireNonNull(payload, "payload must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.nextAttemptAt = this.createdAt;
        this.retryCount = 0;
        this.version = 0L;
    }

    public void markExported(UUID exportBatchId, String gostDigest, Instant exportedAt) {
        this.status = ExportStatus.EXPORTED;
        this.exportBatchId = Objects.requireNonNull(exportBatchId, "exportBatchId must not be null");
        this.gostDigest = Objects.requireNonNull(gostDigest, "gostDigest must not be null");
        this.exportedAt = Objects.requireNonNull(exportedAt, "exportedAt must not be null");
        this.lastError = null;
    }

    public void recordExportFailure(String errorMessage, Instant now, int maxRetries, long retryBaseSeconds) {
        this.retryCount = (this.retryCount == null ? 0 : this.retryCount) + 1;
        if (errorMessage != null && !errorMessage.isBlank()) {
            String trimmed = errorMessage.trim();
            this.lastError = trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
        }
        if (this.retryCount >= maxRetries) {
            this.status = ExportStatus.FAILED;
        } else {
            long delaySeconds = retryBaseSeconds << Math.min(this.retryCount - 1, 6);
            this.status = ExportStatus.PENDING;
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

    public UUID getContractId() {
        return contractId;
    }

    public UUID getUserId() {
        return userId;
    }

    public BkiEventType getEventType() {
        return eventType;
    }

    public String getPayload() {
        return payload;
    }

    public ExportStatus getStatus() {
        return status;
    }

    public Long getVersion() {
        return version;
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

    public UUID getExportBatchId() {
        return exportBatchId;
    }

    public String getGostDigest() {
        return gostDigest;
    }

    public Instant getExportedAt() {
        return exportedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
