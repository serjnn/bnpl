package com.bnpl.ledger.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;

@Validated
@ConfigurationProperties(prefix = "bnpl.ledger")
public record LedgerProperties(
        @NotNull @DecimalMin("0.00") @DecimalMax("1.00") BigDecimal mdrRate,
        @NotBlank String paymentServiceUrl,
        @NotBlank String reconciliationCron,
        @Positive int reconciliationBatchSize,
        @Positive int timeoutMs
) {}
