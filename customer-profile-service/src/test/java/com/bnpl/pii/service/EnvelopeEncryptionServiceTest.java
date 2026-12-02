package com.bnpl.pii.service;

import com.bnpl.pii.config.PiiCryptoProperties;
import com.bnpl.pii.dto.PiiPayload;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnvelopeEncryptionServiceTest {

    private static final String V1_KEK = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final String V2_KEK = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes());
    private static final String BLIND_PEPPER = "pii_pep_9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d";

    private EnvelopeEncryptionService encryptionService;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        PiiCryptoProperties properties = new PiiCryptoProperties(
                V1_KEK,
                BLIND_PEPPER
        );
        encryptionService = new EnvelopeEncryptionService(properties, objectMapper);
    }

    @Test
    void shouldEncryptAndDecryptWithDistinctRandomIvsAndCiphertexts() {
        UUID userId = UUID.randomUUID();
        PiiPayload payload = new PiiPayload(
                "Ivan Petrov",
                "4510 123456",
                "123-456-789 01",
                "770123456789",
                "+79991234567",
                LocalDate.of(1990, 5, 15),
                "Moscow, Tverskaya 1",
                new BigDecimal("150000.00")
        );

        EnvelopeEncryptionService.EncryptedEnvelope first = encryptionService.encrypt(userId, payload);
        EnvelopeEncryptionService.EncryptedEnvelope second = encryptionService.encrypt(userId, payload);

        // Fresh IVs and fresh per-record DEKs guarantee different ciphertexts for identical PII
        assertThat(first.kekVersion()).isEqualTo("v1");
        assertThat(first.iv()).hasSize(12);
        assertThat(first.iv()).isNotEqualTo(second.iv());
        assertThat(first.encryptedDek()).isNotEqualTo(second.encryptedDek());
        assertThat(first.encryptedPiiBlob()).isNotEqualTo(second.encryptedPiiBlob());

        PiiPayload decryptedFirst = encryptionService.decrypt(
                userId, first.kekVersion(), first.encryptedPiiBlob(), first.encryptedDek(), first.iv());
        PiiPayload decryptedSecond = encryptionService.decrypt(
                userId, second.kekVersion(), second.encryptedPiiBlob(), second.encryptedDek(), second.iv());

        assertThat(decryptedFirst).isEqualTo(payload);
        assertThat(decryptedSecond).isEqualTo(payload);
    }

    @Test
    void shouldZeroOutDekBytesAfterEncryption() {
        UUID userId = UUID.randomUUID();
        byte[] capturedDek = new byte[32];
        new SecureRandom().nextBytes(capturedDek);

        PiiPayload payload = new PiiPayload(
                "Anna Smirnova", "4511999888", "98765432100", "770999888777",
                "+79165554433", LocalDate.of(1992, 3, 10), "SPb, Nevsky 10", new BigDecimal("95000.00")
        );

        EnvelopeEncryptionService.EncryptedEnvelope envelope =
                encryptionService.encrypt(userId, payload, () -> capturedDek);

        assertThat(capturedDek).containsOnly((byte) 0);
        assertThat(encryptionService.decrypt(
                userId, envelope.kekVersion(), envelope.encryptedPiiBlob(), envelope.encryptedDek(), envelope.iv()))
                .isEqualTo(payload);
    }

    @Test
    void shouldFailAuthenticationOnTamperedCiphertext() {
        UUID userId = UUID.randomUUID();
        PiiPayload payload = new PiiPayload(
                "Ivan Petrov", "4510123456", "12345678901", "770123456789",
                "+79991234567", LocalDate.of(1990, 5, 15), "Moscow", new BigDecimal("120000.00")
        );

        EnvelopeEncryptionService.EncryptedEnvelope envelope = encryptionService.encrypt(userId, payload);
        byte[] tamperedBlob = envelope.encryptedPiiBlob().clone();
        tamperedBlob[0] ^= 0x01;

        assertThatThrownBy(() ->
                encryptionService.decrypt(
                        userId, envelope.kekVersion(), tamperedBlob, envelope.encryptedDek(), envelope.iv()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decrypt PII envelope");
    }

    @Test
    void shouldRejectCrossUserAadTamper() {
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        PiiPayload payload = new PiiPayload(
                "Ivan Petrov", "4510123456", "12345678901", "770123456789",
                "+79991234567", LocalDate.of(1990, 5, 15), "Moscow", new BigDecimal("120000.00")
        );

        EnvelopeEncryptionService.EncryptedEnvelope envelope = encryptionService.encrypt(userA, payload);

        assertThatThrownBy(() -> encryptionService.decrypt(
                userB, envelope.kekVersion(), envelope.encryptedPiiBlob(), envelope.encryptedDek(), envelope.iv()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decrypt PII envelope");
    }

    @Test
    void shouldSupportMultiVersionMasterKekRotation() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        UUID userId = UUID.randomUUID();
        PiiPayload payload = new PiiPayload(
                "Elena Krylova", "4512777666", "55566677788", "770555666777",
                "+79998887766", LocalDate.of(1995, 1, 20), "Moscow", new BigDecimal("175000.00")
        );

        EnvelopeEncryptionService.EncryptedEnvelope legacyEnvelope = encryptionService.encrypt(userId, payload);
        assertThat(legacyEnvelope.kekVersion()).isEqualTo("v1");

        PiiCryptoProperties rotatedProps = new PiiCryptoProperties(
                V2_KEK,
                BLIND_PEPPER,
                "v2",
                Map.of("v1", V1_KEK, "v2", V2_KEK)
        );
        EnvelopeEncryptionService rotatedService = new EnvelopeEncryptionService(rotatedProps, objectMapper);

        assertThat(rotatedService.decrypt(
                userId, legacyEnvelope.kekVersion(), legacyEnvelope.encryptedPiiBlob(),
                legacyEnvelope.encryptedDek(), legacyEnvelope.iv()))
                .isEqualTo(payload);

        EnvelopeEncryptionService.EncryptedEnvelope v2Envelope = rotatedService.encrypt(userId, payload);
        assertThat(v2Envelope.kekVersion()).isEqualTo("v2");
        assertThat(rotatedService.decrypt(
                userId, v2Envelope.kekVersion(), v2Envelope.encryptedPiiBlob(),
                v2Envelope.encryptedDek(), v2Envelope.iv()))
                .isEqualTo(payload);

        assertThatThrownBy(() -> encryptionService.decrypt(
                userId, v2Envelope.kekVersion(), v2Envelope.encryptedPiiBlob(),
                v2Envelope.encryptedDek(), v2Envelope.iv()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldComputeDeterministicNormalizedBlindHashesAndMaskPhone() {
        String hashWithSpaces = encryptionService.computePassportBlindHash("4510 123456");
        String hashCompact = encryptionService.computePassportBlindHash("4510123456");

        assertThat(hashWithSpaces).hasSize(64).isEqualTo(hashCompact);
        assertThat(encryptionService.computeSnilsBlindHash("123-456-789 01"))
                .hasSize(64)
                .isEqualTo(encryptionService.computeSnilsBlindHash("12345678901"));
        assertThat(encryptionService.maskPhone("+79991234567")).isEqualTo("+7999***4567");
    }
}
