package com.bnpl.common.events;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.util.UUID;

public record ProcessPaymentCommand(
        @NotNull UUID eventId,
        @NotNull UUID paymentIntentId,
        @NotNull UUID orderId,
        @NotNull UUID userId,
        @NotNull UUID installmentId,
        @Positive int installmentNumber,
        @NotNull @Positive BigDecimal amount,
        @NotBlank String currency,
        @NotBlank String cardToken,
        @NotBlank String idempotencyKey
) {}
