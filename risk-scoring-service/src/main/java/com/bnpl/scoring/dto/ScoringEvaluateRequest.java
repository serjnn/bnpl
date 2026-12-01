package com.bnpl.scoring.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.util.UUID;

public record ScoringEvaluateRequest(
        @NotNull UUID orderId,
        @NotNull UUID userId,
        @NotNull @Positive BigDecimal orderAmount,
        @NotBlank String cardBlindHash,
        String passportNumber,
        @Positive BigDecimal monthlyIncome
) {}
