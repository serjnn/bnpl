package com.bnpl.common.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Compact HS256 JWT codec for internal service-to-service and admin authorization.
 */
public final class BnplServiceTokenCodec {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final long CLOCK_SKEW_SECONDS = 30L;
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(5);
    private static final String ENCODED_HEADER = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private static final ObjectMapper TOKEN_MAPPER = new ObjectMapper();

    public record ServiceClaims(
            String sub,
            List<String> roles,
            long iat,
            long exp
    ) {}

    private BnplServiceTokenCodec() {}

    public static String issueToken(String serviceName,
                                    List<String> roles,
                                    String secret,
                                    Clock clock) {
        return issueToken(serviceName, roles, secret, clock, DEFAULT_TTL);
    }

    public static String issueToken(String serviceName,
                                    List<String> roles,
                                    String secret,
                                    Clock clock,
                                    Duration ttl) {
        if (serviceName == null || serviceName.isBlank()) {
            throw new IllegalArgumentException("serviceName must not be blank");
        }
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("internal auth secret must not be blank");
        }
        long nowSeconds = clock.instant().getEpochSecond();
        long expSeconds = nowSeconds + Math.max(1L, ttl.toSeconds());
        List<String> normalizedRoles = (roles == null || roles.isEmpty())
                ? List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE)
                : roles.stream().map(BnplServiceTokenCodec::normalizeRole).toList();

        try {
            ServiceClaims claims = new ServiceClaims(serviceName.trim(), normalizedRoles, nowSeconds, expSeconds);
            byte[] payloadBytes = TOKEN_MAPPER.writeValueAsBytes(claims);
            String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
            String signingInput = ENCODED_HEADER + "." + encodedPayload;
            String signature = signHmacSha256Base64Url(signingInput, secret);
            return signingInput + "." + signature;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to issue service auth JWT", e);
        }
    }

    public static Optional<ServiceClaims> verifyToken(String token, String secret, Clock clock) {
        if (token == null || token.isBlank() || secret == null || secret.isBlank()) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        if (!ENCODED_HEADER.equals(parts[0])) {
            return Optional.empty();
        }
        try {
            String signingInput = parts[0] + "." + parts[1];
            String expectedSig = signHmacSha256Base64Url(signingInput, secret);
            byte[] actualBytes = parts[2].getBytes(StandardCharsets.UTF_8);
            byte[] expectedBytes = expectedSig.getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
                return Optional.empty();
            }

            byte[] payloadJson = Base64.getUrlDecoder().decode(parts[1]);
            ServiceClaims claims = TOKEN_MAPPER.readValue(payloadJson, ServiceClaims.class);
            if (claims.sub() == null || claims.sub().isBlank() || claims.roles() == null || claims.roles().isEmpty()) {
                return Optional.empty();
            }

            long nowSeconds = clock.instant().getEpochSecond();
            if (claims.exp() < nowSeconds - CLOCK_SKEW_SECONDS) {
                return Optional.empty();
            }
            if (claims.iat() > nowSeconds + CLOCK_SKEW_SECONDS) {
                return Optional.empty();
            }

            List<String> normalizedRoles = claims.roles().stream()
                    .filter(r -> r != null && !r.isBlank())
                    .map(BnplServiceTokenCodec::normalizeRole)
                    .toList();
            if (normalizedRoles.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new ServiceClaims(claims.sub().trim(), normalizedRoles, claims.iat(), claims.exp()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static String signHmacSha256Base64Url(String data, String secret) throws Exception {
        Mac mac = Mac.getInstance(HMAC_SHA256);
        SecretKeySpec keySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256);
        mac.init(keySpec);
        byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    private static String normalizeRole(String role) {
        String trimmed = role.trim();
        return trimmed.startsWith("ROLE_") ? trimmed : "ROLE_" + trimmed;
    }
}
