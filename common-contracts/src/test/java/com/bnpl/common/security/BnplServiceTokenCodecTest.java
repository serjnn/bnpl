package com.bnpl.common.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class BnplServiceTokenCodecTest {

    private static final String SECRET = "bnpl_test_internal_secret_2026_strong_key";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void shouldIssueAndVerifyValidToken() {
        String token = BnplServiceTokenCodec.issueToken(
                "bki-gateway-service",
                List.of("INTERNAL_SERVICE", "ADMIN"),
                SECRET,
                FIXED_CLOCK
        );

        Optional<BnplServiceTokenCodec.ServiceClaims> verified =
                BnplServiceTokenCodec.verifyToken(token, SECRET, FIXED_CLOCK);

        assertThat(verified).isPresent();
        assertThat(verified.get().sub()).isEqualTo("bki-gateway-service");
        assertThat(verified.get().roles()).containsExactly("ROLE_INTERNAL_SERVICE", "ROLE_ADMIN");
    }

    @Test
    void shouldRejectTamperedWrongSecretAndExpiredTokens() {
        String token = BnplServiceTokenCodec.issueToken(
                "checkout-service",
                List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE),
                SECRET,
                FIXED_CLOCK,
                Duration.ofSeconds(60)
        );

        String tampered = token.substring(0, token.length() - 2) + "xx";
        assertThat(BnplServiceTokenCodec.verifyToken(tampered, SECRET, FIXED_CLOCK)).isEmpty();
        assertThat(BnplServiceTokenCodec.verifyToken(token, "wrong_secret", FIXED_CLOCK)).isEmpty();

        Clock expiredClock = Clock.fixed(FIXED_CLOCK.instant().plusSeconds(120), ZoneOffset.UTC);
        assertThat(BnplServiceTokenCodec.verifyToken(token, SECRET, expiredClock)).isEmpty();
    }
}
