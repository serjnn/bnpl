package com.bnpl.payment.controller;

import com.bnpl.common.crypto.HmacUtils;
import com.bnpl.payment.config.PaymentProperties;
import com.bnpl.payment.dto.WebhookRequest;
import com.bnpl.payment.service.PaymentService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/v1/payments")
public class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);
    private static final Duration MAX_TIMESTAMP_SKEW = Duration.ofMinutes(5);

    private final PaymentService paymentService;
    private final PaymentProperties paymentProperties;
    private final ObjectMapper objectMapper;
    private final Validator validator;
    private final Clock clock;

    public WebhookController(PaymentService paymentService,
                             PaymentProperties paymentProperties,
                             ObjectMapper objectMapper) {
        this(paymentService, paymentProperties, objectMapper,
                Validation.buildDefaultValidatorFactory().getValidator(), Clock.systemUTC());
    }

    @Autowired
    public WebhookController(PaymentService paymentService,
                             PaymentProperties paymentProperties,
                             ObjectMapper objectMapper,
                             Validator validator,
                             Clock clock) {
        this.paymentService = paymentService;
        this.paymentProperties = paymentProperties;
        this.objectMapper = objectMapper;
        this.validator = validator;
        this.clock = clock;
    }

    @PostMapping("/webhook")
    public ResponseEntity<String> handleWebhook(
            @RequestHeader(value = "X-Signature-SHA256", required = false) String signature,
            @RequestBody String rawPayload) {

        if (signature == null || signature.isBlank()) {
            log.warn("Webhook rejected: missing X-Signature-SHA256 header");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Missing signature");
        }

        boolean isValid = HmacUtils.verifyHmacHex(rawPayload, paymentProperties.webhookSecret(), signature);
        if (!isValid) {
            log.warn("Webhook rejected: HMAC-SHA256 signature verification failed");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid signature");
        }

        WebhookRequest webhook;
        try {
            webhook = objectMapper.readValue(rawPayload, WebhookRequest.class);
        } catch (JsonProcessingException e) {
            log.warn("Webhook rejected: malformed JSON body: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Malformed webhook JSON");
        }

        Set<ConstraintViolation<WebhookRequest>> violations = validator.validate(webhook);
        if (!violations.isEmpty()) {
            String detail = violations.stream()
                    .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                    .collect(Collectors.joining("; "));
            log.warn("Webhook rejected due to validation failures: {}", detail);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(detail);
        }

        Duration skew = Duration.between(webhook.timestamp(), Instant.now(clock)).abs();
        if (skew.compareTo(MAX_TIMESTAMP_SKEW) > 0) {
            log.warn("Webhook rejected: timestamp {} outside replay window ({}s)",
                    webhook.timestamp(), skew.getSeconds());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Webhook timestamp outside replay window");
        }

        paymentService.processWebhook(webhook);
        return ResponseEntity.ok("Webhook processed");
    }
}
