package com.bnpl.scoring.client;

import com.bnpl.scoring.config.ScoringProperties;
import com.bnpl.scoring.dto.CustomerPiiDto;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.Optional;
import java.util.UUID;

@Component
public class CustomerProfileClient {

    private static final Logger log = LoggerFactory.getLogger(CustomerProfileClient.class);

    private final RestClient restClient;
    private final ScoringProperties properties;

    public CustomerProfileClient(@Qualifier("customerProfileRestClient") RestClient restClient,
                                 ScoringProperties properties) {
        this.restClient = restClient;
        this.properties = properties;
    }

    /**
     * Fetches customer passport and declared monthly income from the PII Vault strictly outside @Transactional.
     */
    @CircuitBreaker(name = "customerProfileService")
    public Optional<CustomerPiiDto> fetchCustomerPii(UUID userId) {
        String uri = properties.customerProfileUrl() + "/internal/v1/profiles/" + userId + "/pii";
        log.info("Fetching customer KYC/income profile from PII Vault for userId={}", userId);

        try {
            CustomerPiiDto dto = restClient.get()
                    .uri(uri)
                    .header("X-Caller-Service", "risk-scoring-service")
                    .header("X-Access-Reason", "HEAVY_TRACK_PDN_UNDERWRITING")
                    .retrieve()
                    .body(CustomerPiiDto.class);
            return Optional.ofNullable(dto);
        } catch (HttpClientErrorException.NotFound e) {
            log.warn("No KYC profile found in PII Vault for userId={}", userId);
            return Optional.empty();
        }
    }
}
