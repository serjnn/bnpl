package com.bnpl.bki.client;

import com.bnpl.bki.config.BkiProperties;
import com.bnpl.bki.dto.CustomerPiiResponse;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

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
}
