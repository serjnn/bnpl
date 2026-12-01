package com.bnpl.bki.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "bnpl.bki")
public record BkiProperties(
        @NotBlank String customerProfileUrl,
        @NotBlank String exportCron,
        @Positive int exportBatchSize,
        @Positive int timeoutMs,
        @NotBlank String gostSigningSecret
) {}
