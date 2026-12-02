package com.bnpl.pii.dto;

import com.bnpl.pii.domain.PiiAuditLogEntity;

import java.time.Instant;
import java.util.UUID;

public record PiiAuditLogResponse(
        UUID id,
        UUID userId,
        String accessorService,
        String reason,
        String outcome,
        String traceId,
        String clientIp,
        Instant accessedAt
) {
    public static PiiAuditLogResponse fromEntity(PiiAuditLogEntity entity) {
        return new PiiAuditLogResponse(
                entity.getId(),
                entity.getUserId(),
                entity.getAccessorService(),
                entity.getReason(),
                entity.getOutcome(),
                entity.getTraceId(),
                entity.getClientIp(),
                entity.getAccessedAt()
        );
    }
}
