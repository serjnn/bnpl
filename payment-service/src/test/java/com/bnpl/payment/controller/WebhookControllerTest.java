package com.bnpl.payment.controller;

import com.bnpl.common.crypto.HmacUtils;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.payment.config.PaymentProperties;
import com.bnpl.payment.dto.WebhookRequest;
import com.bnpl.payment.service.PaymentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class WebhookControllerTest {

    private static final String SECRET = "whsec_9f8e7d6c5b4a3f2e1d0c9b8a7f6e5d4c";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);

    @Mock
    private PaymentService paymentService;

    private WebhookController webhookController;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        PaymentProperties properties = new PaymentProperties(SECRET, "pep_test");
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        webhookController = new WebhookController(paymentService, properties, objectMapper, validator, FIXED_CLOCK);
    }

    @Test
    void shouldAcceptValidHmacSignature() throws Exception {
        UUID intentId = UUID.randomUUID();
        WebhookRequest webhook = new WebhookRequest(
                intentId, "tx_ext_123", PaymentStatus.SUCCEEDED, Instant.now(FIXED_CLOCK));
        String payload = objectMapper.writeValueAsString(webhook);
        String signature = HmacUtils.computeHmacHex(payload, SECRET);

        ResponseEntity<String> response = webhookController.handleWebhook(signature, payload);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(paymentService).processWebhook(webhook);
    }

    @Test
    void shouldRejectInvalidSignature() throws Exception {
        UUID intentId = UUID.randomUUID();
        WebhookRequest webhook = new WebhookRequest(
                intentId, "tx_ext_123", PaymentStatus.SUCCEEDED, Instant.now(FIXED_CLOCK));
        String payload = objectMapper.writeValueAsString(webhook);

        ResponseEntity<String> response = webhookController.handleWebhook("invalid_hex_signature", payload);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void shouldRejectMissingSignature() {
        ResponseEntity<String> response = webhookController.handleWebhook(null, "{}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void shouldRejectStaleTimestampOutsideReplayWindow() throws Exception {
        WebhookRequest stale = new WebhookRequest(
                UUID.randomUUID(), "tx_ext_old", PaymentStatus.SUCCEEDED,
                Instant.now(FIXED_CLOCK).minus(10, ChronoUnit.MINUTES));
        String payload = objectMapper.writeValueAsString(stale);
        String signature = HmacUtils.computeHmacHex(payload, SECRET);

        ResponseEntity<String> response = webhookController.handleWebhook(signature, payload);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(paymentService, never()).processWebhook(any());
    }

    @Test
    void shouldRejectInvalidWebhookFieldsEvenWithValidSignature() throws Exception {
        String payload = "{\"externalTxId\":\"\",\"status\":\"SUCCEEDED\"}";
        String signature = HmacUtils.computeHmacHex(payload, SECRET);

        ResponseEntity<String> response = webhookController.handleWebhook(signature, payload);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(paymentService, never()).processWebhook(any());
    }
}
