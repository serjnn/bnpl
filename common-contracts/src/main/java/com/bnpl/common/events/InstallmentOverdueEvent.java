package com.bnpl.common.events;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record InstallmentOverdueEvent(
        @NotNull UUID eventId,
        @NotNull UUID contractId,
        @NotNull UUID orderId,
        @NotNull UUID userId,
        @NotNull UUID installmentId,
        @Positive int installmentNumber,
        @NotNull @Positive BigDecimal overdueAmount,
        @NotBlank String reason,
        @NotNull Instant occurredAt
) {}
