package com.bnpl.ledger.dto;

import com.bnpl.ledger.domain.QuarantineStatus;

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
        Instant createdAt
) {}
