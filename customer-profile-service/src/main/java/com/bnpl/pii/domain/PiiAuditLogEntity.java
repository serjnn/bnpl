package com.bnpl.pii.domain;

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
@Table(name = "pii_audit_logs", schema = "pii_schema")
public class PiiAuditLogEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "accessor_service", nullable = false, updatable = false, length = 128)
    private String accessorService;

    @Column(name = "reason", nullable = false, updatable = false, length = 255)
    private String reason;

    @Column(name = "outcome", nullable = false, updatable = false, length = 32)
    private String outcome;

    @Column(name = "trace_id", updatable = false, length = 128)
    private String traceId;

    @Column(name = "client_ip", updatable = false, length = 64)
    private String clientIp;

    @Column(name = "accessed_at", nullable = false, updatable = false)
    private Instant accessedAt;

    @Transient
    private boolean newEntity = true;

    protected PiiAuditLogEntity() {
        this.newEntity = false;
    }

    public PiiAuditLogEntity(UUID id,
                              UUID userId,
                              String accessorService,
                              String reason,
                              String outcome,
                              String traceId,
                              String clientIp,
                              Instant accessedAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.accessorService = Objects.requireNonNull(accessorService, "accessorService must not be null");
        this.reason = Objects.requireNonNull(reason, "reason must not be null");
        this.outcome = Objects.requireNonNull(outcome, "outcome must not be null");
        this.traceId = traceId;
        this.clientIp = clientIp;
        this.accessedAt = Objects.requireNonNull(accessedAt, "accessedAt must not be null");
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

    public UUID getUserId() {
        return userId;
    }

    public String getAccessorService() {
        return accessorService;
    }

    public String getReason() {
        return reason;
    }

    public String getOutcome() {
        return outcome;
    }

    public String getTraceId() {
        return traceId;
    }

    public String getClientIp() {
        return clientIp;
    }

    public Instant getAccessedAt() {
        return accessedAt;
    }
}
