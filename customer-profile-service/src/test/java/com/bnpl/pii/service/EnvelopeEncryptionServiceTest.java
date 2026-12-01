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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnvelopeEncryptionServiceTest {

    private EnvelopeEncryptionService encryptionService;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        PiiCryptoProperties properties = new PiiCryptoProperties(
                "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "pii_pep_9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d"
        );
        encryptionService = new EnvelopeEncryptionService(properties, objectMapper);
    }

    @Test
    void shouldEncryptAndDecryptWithDistinctRandomIvsAndCiphertexts() {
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

        EnvelopeEncryptionService.EncryptedEnvelope first = encryptionService.encrypt(payload);
        EnvelopeEncryptionService.EncryptedEnvelope second = encryptionService.encrypt(payload);

        // Fresh IVs and fresh per-record DEKs guarantee different ciphertexts for identical PII
        assertThat(first.iv()).hasSize(12);
        assertThat(first.iv()).isNotEqualTo(second.iv());
        assertThat(first.encryptedDek()).isNotEqualTo(second.encryptedDek());
        assertThat(first.encryptedPiiBlob()).isNotEqualTo(second.encryptedPiiBlob());

        PiiPayload decryptedFirst = encryptionService.decrypt(
                first.encryptedPiiBlob(), first.encryptedDek(), first.iv());
        PiiPayload decryptedSecond = encryptionService.decrypt(
                second.encryptedPiiBlob(), second.encryptedDek(), second.iv());

        assertThat(decryptedFirst).isEqualTo(payload);
        assertThat(decryptedSecond).isEqualTo(payload);
    }

    @Test
    void shouldZeroOutDekBytesAfterEncryption() {
        byte[] capturedDek = new byte[32];
        new SecureRandom().nextBytes(capturedDek);

        PiiPayload payload = new PiiPayload(
                "Anna Smirnova", "4511999888", "98765432100", "770999888777",
                "+79165554433", LocalDate.of(1992, 3, 10), "SPb, Nevsky 10", new BigDecimal("95000.00")
        );

        EnvelopeEncryptionService.EncryptedEnvelope envelope = encryptionService.encrypt(payload, () -> capturedDek);

        assertThat(capturedDek).containsOnly((byte) 0);
        assertThat(encryptionService.decrypt(envelope.encryptedPiiBlob(), envelope.encryptedDek(), envelope.iv()))
                .isEqualTo(payload);
    }

    @Test
    void shouldFailAuthenticationOnTamperedCiphertext() {
        PiiPayload payload = new PiiPayload(
                "Ivan Petrov", "4510123456", "12345678901", "770123456789",
                "+79991234567", LocalDate.of(1990, 5, 15), "Moscow", new BigDecimal("120000.00")
        );

        EnvelopeEncryptionService.EncryptedEnvelope envelope = encryptionService.encrypt(payload);
        byte[] tamperedBlob = envelope.encryptedPiiBlob().clone();
        tamperedBlob[0] ^= 0x01;

        assertThatThrownBy(() ->
                encryptionService.decrypt(tamperedBlob, envelope.encryptedDek(), envelope.iv()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decrypt PII envelope");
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
