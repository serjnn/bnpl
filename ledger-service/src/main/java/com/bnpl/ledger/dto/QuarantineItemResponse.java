package com.bnpl.ledger.dto;

import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.domain.ReconciliationQuarantineEntity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record QuarantineItemResponse(
        UUID id,
        UUID orderId,
        BigDecimal expectedAmount,
        BigDecimal actualAmount,
        String reason,
        QuarantineStatus status,
        String resolvedBy,
        String resolutionNotes,
        Instant resolvedAt,
        Instant createdAt
) {
    public static QuarantineItemResponse fromEntity(ReconciliationQuarantineEntity entity) {
        return new QuarantineItemResponse(
                entity.getId(),
                entity.getOrderId(),
                entity.getExpectedAmount(),
                entity.getActualAmount(),
                entity.getReason(),
                entity.getStatus(),
                entity.getResolvedBy(),
                entity.getResolutionNotes(),
                entity.getResolvedAt(),
                entity.getCreatedAt()
        );
    }
}
