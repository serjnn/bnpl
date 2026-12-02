package com.bnpl.scoring.config;

import com.bnpl.common.web.BnplRestClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class RestClientConfig {

    @Bean("bkiRestClient")
    public RestClient bkiRestClient(
            ScoringProperties properties,
            @Value("${spring.application.name:risk-scoring-service}") String serviceName,
            @Value("${bnpl.security.internal-auth-secret}") String internalAuthSecret,
            Clock clock) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(500),
                Duration.ofMillis(properties.bkiTimeoutMs()),
                BnplRestClientFactory.serviceAuthInterceptor(serviceName, internalAuthSecret, clock)
        );
    }

    @Bean("customerProfileRestClient")
    public RestClient customerProfileRestClient(
            ScoringProperties properties,
            @Value("${spring.application.name:risk-scoring-service}") String serviceName,
            @Value("${bnpl.security.internal-auth-secret}") String internalAuthSecret,
            Clock clock) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(400),
                Duration.ofMillis(properties.customerProfileTimeoutMs()),
                BnplRestClientFactory.serviceAuthInterceptor(serviceName, internalAuthSecret, clock)
        );
    }
}
