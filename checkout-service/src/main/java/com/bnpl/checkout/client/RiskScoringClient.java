package com.bnpl.checkout.client;

import com.bnpl.checkout.config.CheckoutProperties;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

@Component
public class RiskScoringClient {

    private static final Logger log = LoggerFactory.getLogger(RiskScoringClient.class);

    public record ScoringResult(
            UUID decisionId,
            UUID orderId,
            String track,
            BigDecimal pdnRatio,
            int score,
            String decision,
            String rejectionReason
    ) {}

    private final RestClient restClient;
    private final CheckoutProperties properties;

    public RiskScoringClient(@Qualifier("scoringRestClient") RestClient restClient,
                             CheckoutProperties properties) {
        this.restClient = restClient;
        this.properties = properties;
    }

    /**
     * Evaluates customer credit & anti-fraud risk synchronously before charging 1st installment.
     * Strictly outside @Transactional. Sends only PCI-safe card blind hash (never raw PAN).
     */
    @CircuitBreaker(name = "riskScoringService", fallbackMethod = "evaluateFallback")
    public ScoringResult evaluate(UUID orderId, UUID userId, BigDecimal orderAmount, String cardBlindHash) {
        log.info("Calling risk-scoring-service for orderId={}, amount={}", orderId, orderAmount);

        Map<String, Object> requestBody = Map.of(
                "orderId", orderId.toString(),
                "userId", userId.toString(),
                "orderAmount", orderAmount,
                "cardBlindHash", cardBlindHash
        );

        ScoringResult result = restClient.post()
                .uri(properties.riskScoringServiceUrl())
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .body(ScoringResult.class);
        if (result == null) {
            return new ScoringResult(null, orderId, null, null, 0, "REJECTED", "EMPTY_SCORING_RESPONSE");
        }
        return result;
    }

    @SuppressWarnings("unused")
    private ScoringResult evaluateFallback(UUID orderId,
                                           UUID userId,
                                           BigDecimal orderAmount,
                                           String cardBlindHash,
                                           Throwable ex) {
        log.error("Risk scoring call failed for orderId {}: {}", orderId, ex.getMessage());
        return new ScoringResult(null, orderId, null, null, 0, "REJECTED", "RISK_SCORING_UNAVAILABLE");
    }
}
