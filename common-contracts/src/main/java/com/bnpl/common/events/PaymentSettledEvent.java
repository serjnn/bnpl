package com.bnpl.common.events;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentSettledEvent(
        @NotNull UUID eventId,
        @NotNull UUID paymentIntentId,
        @NotNull UUID orderId,
        @NotNull UUID userId,
        UUID installmentId,
        Integer installmentNumber,
        @NotNull @Positive BigDecimal amount,
        @NotBlank String currency,
        @NotBlank String externalTxId,
        @NotNull Instant settledAt
) {}
