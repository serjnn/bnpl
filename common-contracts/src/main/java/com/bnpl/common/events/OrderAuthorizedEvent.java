package com.bnpl.common.events;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record OrderAuthorizedEvent(
        @NotNull UUID eventId,
        @NotNull UUID orderId,
        @NotNull UUID userId,
        @NotBlank String merchantOrderId,
        @NotNull @Positive BigDecimal totalAmount,
        @NotBlank String currency,
        @NotBlank String cardToken,
        @NotNull Instant createdAt
) {}
