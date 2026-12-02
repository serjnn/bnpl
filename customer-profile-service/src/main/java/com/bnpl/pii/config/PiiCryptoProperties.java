package com.bnpl.pii.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

import java.util.Collections;
import java.util.Map;

@Validated
@ConfigurationProperties(prefix = "bnpl.pii")
public record PiiCryptoProperties(
        @NotBlank String masterKekBase64,
        @NotBlank String blindIndexPepper,
        String activeKekVersion,
        Map<String, String> kekRing
) {
    @ConstructorBinding
    public PiiCryptoProperties {
        activeKekVersion = (activeKekVersion == null || activeKekVersion.isBlank()) ? "v1" : activeKekVersion;
        kekRing = kekRing == null ? Collections.emptyMap() : Map.copyOf(kekRing);
    }

    public PiiCryptoProperties(String masterKekBase64, String blindIndexPepper) {
        this(masterKekBase64, blindIndexPepper, "v1", Collections.emptyMap());
    }
}
