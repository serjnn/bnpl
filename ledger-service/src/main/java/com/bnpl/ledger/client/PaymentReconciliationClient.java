package com.bnpl.ledger.client;

import com.bnpl.ledger.config.LedgerProperties;
import com.bnpl.ledger.dto.SettledOrderSummary;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Component
public class PaymentReconciliationClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliationClient.class);

    private static final ParameterizedTypeReference<List<SettledOrderSummary>> LIST_TYPE =
            new ParameterizedTypeReference<>() {};

    private final RestClient restClient;
    private final LedgerProperties properties;

    public PaymentReconciliationClient(RestClient paymentReconciliationRestClient, LedgerProperties properties) {
        this.restClient = paymentReconciliationRestClient;
        this.properties = properties;
    }

    /**
     * Fetches a keyset-paginated batch of settled order totals from payment-service.
     * Must only be called outside any database transaction.
     */
    @CircuitBreaker(name = "paymentService")
    public List<SettledOrderSummary> fetchSettledOrdersBatch(UUID lastSeenOrderId, int limit) {
        UriComponentsBuilder uriBuilder = UriComponentsBuilder
                .fromHttpUrl(properties.paymentServiceUrl())
                .path("/internal/v1/payments/settled-orders")
                .queryParam("limit", limit);

        if (lastSeenOrderId != null) {
            uriBuilder.queryParam("lastSeenOrderId", lastSeenOrderId);
        }

        String uri = uriBuilder.toUriString();
        log.debug("Fetching settled payment batch for reconciliation: {}", uri);

        List<SettledOrderSummary> response = restClient.get()
                .uri(uri)
                .retrieve()
                .body(LIST_TYPE);

        return response != null ? response : Collections.emptyList();
    }
}
