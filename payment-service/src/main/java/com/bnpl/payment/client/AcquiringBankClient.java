package com.bnpl.payment.client;

import com.bnpl.payment.config.AcquiringProperties;
import com.bnpl.payment.dto.MockBankChargeRequest;
import com.bnpl.payment.dto.MockBankChargeResponse;
import com.bnpl.payment.dto.MockBankVoidRequest;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@Component
public class AcquiringBankClient {

    private static final Logger log = LoggerFactory.getLogger(AcquiringBankClient.class);

    public enum AcquiringOutcomeType {
        SUCCEEDED,
        DECLINED,
        UNKNOWN
    }

    public record AcquiringOutcome(
            AcquiringOutcomeType type,
            String transactionId,
            String errorCode,
            String errorReason
    ) {
        public static AcquiringOutcome fromResponse(MockBankChargeResponse response) {
            if (response.success()) {
                return new AcquiringOutcome(AcquiringOutcomeType.SUCCEEDED, response.transactionId(), null, null);
            }
            return new AcquiringOutcome(
                    AcquiringOutcomeType.DECLINED, null, response.errorCode(), response.errorCode());
        }
    }

    private final RestClient restClient;
    private final AcquiringProperties acquiringProperties;

    public AcquiringBankClient(RestClient acquiringRestClient, AcquiringProperties acquiringProperties) {
        this.restClient = acquiringRestClient;
        this.acquiringProperties = acquiringProperties;
    }

    @CircuitBreaker(name = "acquiringBank", fallbackMethod = "chargeFallback")
    @RateLimiter(name = "acquiringBank", fallbackMethod = "chargeFallback")
    public AcquiringOutcome charge(MockBankChargeRequest request) {
        log.info("Sending charge request to acquiring gateway: {}", acquiringProperties.gatewayUrl());
        MockBankChargeResponse response = restClient.post()
                .uri(acquiringProperties.gatewayUrl())
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(MockBankChargeResponse.class);
        if (response == null) {
            throw new IllegalStateException("Empty response from acquiring gateway");
        }
        return AcquiringOutcome.fromResponse(response);
    }

    public MockBankChargeResponse voidTransaction(String transactionId, String reason) {
        String voidUrl = acquiringProperties.gatewayUrl().replace("/charge", "/void");
        log.info("Sending void request for bank tx {} to {}", transactionId, voidUrl);
        MockBankChargeResponse response = restClient.post()
                .uri(voidUrl)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new MockBankVoidRequest(transactionId, reason))
                .retrieve()
                .body(MockBankChargeResponse.class);
        if (response == null) {
            throw new IllegalStateException("Empty void response from acquiring gateway");
        }
        return response;
    }

    @SuppressWarnings("unused")
    private AcquiringOutcome chargeFallback(MockBankChargeRequest request, Throwable ex) {
        if (ex instanceof CallNotPermittedException) {
            log.warn("Acquiring bank circuit breaker OPEN for ref {}", request.referenceId());
            return new AcquiringOutcome(AcquiringOutcomeType.UNKNOWN, null, "GATEWAY_CIRCUIT_OPEN", ex.getMessage());
        }
        if (ex instanceof RequestNotPermitted) {
            log.warn("Acquiring bank rate limiter exceeded for ref {}", request.referenceId());
            return new AcquiringOutcome(AcquiringOutcomeType.UNKNOWN, null, "GATEWAY_RATE_LIMITED", ex.getMessage());
        }
        if (ex instanceof ResourceAccessException) {
            log.error("Network or timeout error calling acquiring bank: {}", ex.getMessage());
            return new AcquiringOutcome(AcquiringOutcomeType.UNKNOWN, null, "GATEWAY_TIMEOUT", ex.getMessage());
        }
        log.error("Unexpected error calling acquiring bank: {}", ex.getMessage());
        return new AcquiringOutcome(AcquiringOutcomeType.UNKNOWN, null, "GATEWAY_ERROR", ex.getMessage());
    }
}
