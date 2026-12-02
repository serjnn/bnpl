package com.bnpl.checkout.config;

import com.bnpl.common.web.BnplRestClientFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.time.Duration;

@Configuration
public class RestClientConfig {

    @Bean("paymentRestClient")
    public RestClient paymentRestClient(CheckoutProperties properties) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(1000),
                Duration.ofMillis(properties.paymentTimeoutMs())
        );
    }

    @Bean("scoringRestClient")
    public RestClient scoringRestClient(CheckoutProperties properties) {
        return BnplRestClientFactory.create(
                Duration.ofMillis(800),
                Duration.ofMillis(properties.scoringTimeoutMs())
        );
    }
}
