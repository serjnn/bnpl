package com.bnpl.bki.client;

import com.bnpl.bki.config.BkiProperties;
import com.bnpl.bki.dto.CustomerPiiResponse;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class CustomerProfileClient {

    private static final Logger log = LoggerFactory.getLogger(CustomerProfileClient.class);

    private final RestClient restClient;
    private final BkiProperties properties;

    public CustomerProfileClient(RestClient customerProfileRestClient, BkiProperties properties) {
        this.restClient = customerProfileRestClient;
        this.properties = properties;
    }

    private record BatchPiiRequest(List<UUID> userIds) {}

    /**
     * Fetches decrypted PII from the isolated PII Vault with mandatory audit headers.
     * Must only be called outside any database transaction.
     */
    @CircuitBreaker(name = "customerProfileService")
    public CustomerPiiResponse fetchCustomerPii(UUID userId) {
        String uri = properties.customerProfileUrl() + "/internal/v1/profiles/" + userId + "/pii";
        log.info("Fetching customer PII from PII Vault for userId={} for 218-FZ BKI export", userId);

        CustomerPiiResponse response = restClient.get()
                .uri(uri)
                .header("X-Caller-Service", "bki-gateway-service")
                .header("X-Access-Reason", "218_FZ_BKI_EXPORT")
                .retrieve()
                .body(CustomerPiiResponse.class);

        if (response == null) {
            throw new IllegalStateException("Empty PII response received for userId: " + userId);
        }
        return response;
    }

    /**
     * Fetches decrypted PII for a deduplicated batch of distinct userIds in a single HTTP round-trip.
     * Must only be called outside any database transaction.
     */
    @CircuitBreaker(name = "customerProfileService")
    public Map<UUID, CustomerPiiResponse> fetchCustomerPiiBatch(List<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<UUID> distinctUserIds = userIds.stream().distinct().toList();
        String uri = properties.customerProfileUrl() + "/internal/v1/profiles/batch-pii";
        log.info("Batch fetching customer PII from PII Vault for {} distinct users for 218-FZ BKI export",
                distinctUserIds.size());

        List<CustomerPiiResponse> responses = restClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Caller-Service", "bki-gateway-service")
                .header("X-Access-Reason", "218_FZ_BKI_BATCH_EXPORT")
                .body(new BatchPiiRequest(distinctUserIds))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});

        if (responses == null || responses.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<UUID, CustomerPiiResponse> byUserId = new LinkedHashMap<>();
        for (CustomerPiiResponse item : responses) {
            byUserId.put(item.userId(), item);
        }
        return byUserId;
    }
}
