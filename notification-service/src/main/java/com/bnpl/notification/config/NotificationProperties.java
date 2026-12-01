package com.bnpl.notification.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "bnpl.notification")
public record NotificationProperties(
        @NotBlank String smsProviderName,
        @NotBlank String pushProviderName
) {}
