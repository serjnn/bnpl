package com.bnpl.scoring.client;

import com.bnpl.scoring.config.ScoringProperties;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.UUID;

@Component
public class BkiGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(BkiGatewayClient.class);

    private final RestClient restClient;
    private final ScoringProperties properties;

    public BkiGatewayClient(@Qualifier("bkiRestClient") RestClient restClient, ScoringProperties properties) {
        this.restClient = restClient;
        this.properties = properties;
    }

    /**
     * Calls paid 218-FZ BKI Gateway credit report endpoint strictly outside @Transactional.
     */
    @CircuitBreaker(name = "bkiGatewayService")
    public BkiCreditReportDto fetchCreditReport(UUID userId, String passportNumber) {
        String uri = properties.bkiGatewayUrl() + "/internal/v1/bki/credit-report";
        log.info("Calling BKI Gateway for userId={} (paid external API call)", userId);

        Map<String, Object> body = Map.of(
                "userId", userId.toString(),
                "passportNumber", passportNumber
        );

        BkiCreditReportDto report = restClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(BkiCreditReportDto.class);

        if (report == null) {
            throw new IllegalStateException("Empty BKI credit report returned for userId: " + userId);
        }
        return report;
    }
}
