package com.bnpl.bki.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "bnpl.bki")
public record BkiProperties(
        @NotBlank String customerProfileUrl,
        @NotBlank String exportCron,
        @Positive int exportBatchSize,
        @Positive int timeoutMs,
        @NotBlank String gostSigningSecret,
        @Positive int maxRetries,
        @Positive long retryBaseSeconds
) {
    @ConstructorBinding
    public BkiProperties {
        if (maxRetries <= 0) {
            maxRetries = 5;
        }
        if (retryBaseSeconds <= 0) {
            retryBaseSeconds = 60L;
        }
    }

    public BkiProperties(String customerProfileUrl,
                         String exportCron,
                         int exportBatchSize,
                         int timeoutMs,
                         String gostSigningSecret) {
        this(customerProfileUrl, exportCron, exportBatchSize, timeoutMs, gostSigningSecret, 5, 60L);
    }
}
