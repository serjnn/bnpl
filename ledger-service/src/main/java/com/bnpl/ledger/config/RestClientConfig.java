package com.bnpl.ledger.config;

import com.bnpl.common.web.BnplRestClientFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.time.Duration;

@Configuration
public class RestClientConfig {

    @Bean
    public RestClient paymentReconciliationRestClient(LedgerProperties properties) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(1000),
                Duration.ofMillis(properties.timeoutMs())
        );
    }
}
