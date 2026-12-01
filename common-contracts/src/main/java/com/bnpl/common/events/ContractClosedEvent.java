package com.bnpl.common.events;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ContractClosedEvent(
        @NotNull UUID eventId,
        @NotNull UUID contractId,
        @NotNull UUID orderId,
        @NotNull UUID userId,
        @NotNull @Positive BigDecimal totalAmount,
        @NotNull Instant closedAt
) {}
