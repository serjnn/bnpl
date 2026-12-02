package com.bnpl.notification.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "bnpl.notification")
public record NotificationProperties(
        @NotBlank String smsProviderName,
        @NotBlank String pushProviderName,
        @Positive int maxRetries,
        @Positive long retryBaseSeconds,
        @Positive int retryBatchSize
) {
    @ConstructorBinding
    public NotificationProperties {
        if (maxRetries <= 0) {
            maxRetries = 5;
        }
        if (retryBaseSeconds <= 0) {
            retryBaseSeconds = 30L;
        }
        if (retryBatchSize <= 0) {
            retryBatchSize = 50;
        }
    }

    public NotificationProperties(String smsProviderName, String pushProviderName) {
        this(smsProviderName, pushProviderName, 5, 30L, 50);
    }
}
