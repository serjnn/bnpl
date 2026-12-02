package com.bnpl.bki.config;

import com.bnpl.common.web.BnplRestClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class RestClientConfig {

    @Bean
    public RestClient customerProfileRestClient(
            BkiProperties properties,
            @Value("${spring.application.name:bki-gateway-service}") String serviceName,
            @Value("${bnpl.security.internal-auth-secret}") String internalAuthSecret,
            Clock clock) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(1000),
                Duration.ofMillis(properties.timeoutMs()),
                BnplRestClientFactory.serviceAuthInterceptor(serviceName, internalAuthSecret, clock)
        );
    }
}
