package com.bnpl.pii.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "bnpl.pii")
public record PiiCryptoProperties(
        @NotBlank String masterKekBase64,
        @NotBlank String blindIndexPepper
) {}
