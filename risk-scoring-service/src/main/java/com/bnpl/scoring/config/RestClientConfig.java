package com.bnpl.scoring.config;

import com.bnpl.common.web.BnplRestClientFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.time.Duration;

@Configuration
public class RestClientConfig {

    @Bean("bkiRestClient")
    public RestClient bkiRestClient(ScoringProperties properties) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(500),
                Duration.ofMillis(properties.bkiTimeoutMs())
        );
    }

    @Bean("customerProfileRestClient")
    public RestClient customerProfileRestClient(ScoringProperties properties) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(400),
                Duration.ofMillis(properties.customerProfileTimeoutMs())
        );
    }
}
