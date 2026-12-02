package com.bnpl.checkout.config;

import com.bnpl.common.web.BnplRestClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class RestClientConfig {

    @Bean("paymentRestClient")
    public RestClient paymentRestClient(
            CheckoutProperties properties,
            @Value("${spring.application.name:checkout-service}") String serviceName,
            @Value("${bnpl.security.internal-auth-secret}") String internalAuthSecret,
            Clock clock) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(1000),
                Duration.ofMillis(properties.paymentTimeoutMs()),
                BnplRestClientFactory.serviceAuthInterceptor(serviceName, internalAuthSecret, clock)
        );
    }

    @Bean("scoringRestClient")
    public RestClient scoringRestClient(
            CheckoutProperties properties,
            @Value("${spring.application.name:checkout-service}") String serviceName,
            @Value("${bnpl.security.internal-auth-secret}") String internalAuthSecret,
            Clock clock) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(800),
                Duration.ofMillis(properties.scoringTimeoutMs()),
                BnplRestClientFactory.serviceAuthInterceptor(serviceName, internalAuthSecret, clock)
        );
    }
}
