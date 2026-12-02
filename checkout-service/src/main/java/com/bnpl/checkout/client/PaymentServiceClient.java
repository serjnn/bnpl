package com.bnpl.checkout.client;

import com.bnpl.checkout.config.CheckoutProperties;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.money.InstallmentPlanCalculator;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Component
public class PaymentServiceClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentServiceClient.class);

    private final RestClient restClient;
    private final CheckoutProperties properties;

    public record PaymentResult(
            UUID paymentIntentId,
            UUID orderId,
            PaymentStatus status,
            String externalTxId,
            String failureCode,
            String failureReason,
            String cardToken,
            String cardMask,
            Instant createdAt
    ) {
        public PaymentResult(UUID paymentIntentId,
                             UUID orderId,
                             PaymentStatus status,
                             String externalTxId,
                             String cardToken,
                             String cardMask,
                             Instant createdAt) {
            this(paymentIntentId, orderId, status, externalTxId, null, null, cardToken, cardMask, createdAt);
        }
    }

    public record TokenMetadata(
            String cardToken,
            UUID userId,
            String cardMask,
            String cardBlindHash
    ) {}

    public PaymentServiceClient(@Qualifier("paymentRestClient") RestClient restClient,
                                CheckoutProperties properties) {
        this.restClient = restClient;
        this.properties = properties;
    }

    @CircuitBreaker(name = "paymentService", fallbackMethod = "chargeFallback")
    public PaymentResult chargeFirstShare(UUID orderId,
                                          UUID userId,
                                          BigDecimal amount,
                                          String pan,
                                          String idempotencyKey) {
        log.info("Calling payment-service to charge 1st share of {} for order {}", amount, orderId);

        Map<String, Object> requestBody = Map.of(
                "orderId", orderId.toString(),
                "userId", userId.toString(),
                "installmentNumber", 1,
                "amount", amount,
                "currency", InstallmentPlanCalculator.DEFAULT_CURRENCY,
                "pan", pan,
                "idempotencyKey", idempotencyKey
        );

        return executeCharge(requestBody);
    }

    @CircuitBreaker(name = "paymentService", fallbackMethod = "chargeFallback")
    public PaymentResult chargeFirstShareWithToken(UUID orderId,
                                                   UUID userId,
                                                   BigDecimal amount,
                                                   String cardToken,
                                                   String idempotencyKey) {
        log.info("Calling payment-service (tokenized) to charge 1st share of {} for order {}", amount, orderId);

        Map<String, Object> requestBody = Map.of(
                "orderId", orderId.toString(),
                "userId", userId.toString(),
                "installmentNumber", 1,
                "amount", amount,
                "currency", InstallmentPlanCalculator.DEFAULT_CURRENCY,
                "cardToken", cardToken,
                "idempotencyKey", idempotencyKey
        );

        return executeCharge(requestBody);
    }

    public Optional<TokenMetadata> resolveToken(String cardToken) {
        try {
            TokenMetadata metadata = restClient.get()
                    .uri(baseUrl() + "/tokens/{cardToken}", cardToken)
                    .retrieve()
                    .body(TokenMetadata.class);
            return Optional.ofNullable(metadata);
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
    }

    public Optional<PaymentResult> findByIdempotencyKey(String idempotencyKey) {
        try {
            PaymentResult result = restClient.get()
                    .uri(baseUrl() + "/by-idempotency-key/{key}", idempotencyKey)
                    .retrieve()
                    .body(PaymentResult.class);
            return Optional.ofNullable(result);
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
    }

    public PaymentResult voidPayment(UUID paymentIntentId, String reason) {
        return restClient.post()
                .uri(baseUrl() + "/{id}/void?reason={reason}", paymentIntentId, reason)
                .retrieve()
                .body(PaymentResult.class);
    }

    private PaymentResult executeCharge(Map<String, Object> requestBody) {
        PaymentResult result = restClient.post()
                .uri(properties.paymentServiceUrl())
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .body(PaymentResult.class);
        if (result == null) {
            throw new IllegalStateException("Empty response from payment-service");
        }
        return result;
    }

    @SuppressWarnings("unused")
    private PaymentResult chargeFallback(UUID orderId,
                                         UUID userId,
                                         BigDecimal amount,
                                         String credential,
                                         String idempotencyKey,
                                         Throwable ex) {
        // FINTECH-CRITICAL: Never treat transport timeouts or 5xx as deterministic decline (FAILED).
        // Mark UNKNOWN so checkout enters PAYMENT_UNKNOWN and recovers/voids safely without ghost charges.
        log.error("Ambiguous payment-service outcome for order {} (marking PAYMENT_UNKNOWN): {}",
                orderId, ex.getMessage());
        return new PaymentResult(
                null, orderId, PaymentStatus.UNKNOWN, null, "PAYMENT_TRANSPORT_AMBIGUOUS",
                ex.getMessage(), null, null, null);
    }

    private String baseUrl() {
        String url = properties.paymentServiceUrl();
        return url.endsWith("/charge") ? url.substring(0, url.length() - "/charge".length()) : url;
    }
}
