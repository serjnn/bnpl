package com.bnpl.scoring.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;

@Validated
@ConfigurationProperties(prefix = "bnpl.scoring")
public record ScoringProperties(
        @NotNull @Positive BigDecimal heavyTrackThreshold,
        @NotNull @DecimalMin("0.01") @DecimalMax("1.00") BigDecimal maxPdnRatio,
        @Positive int bkiCacheTtlHours,
        @Positive int velocityWindowSeconds,
        @Positive int maxVelocityAttempts,
        @NotBlank String bkiGatewayUrl,
        @NotBlank String customerProfileUrl,
        @Positive int bkiTimeoutMs,
        @Positive int customerProfileTimeoutMs
) {}
