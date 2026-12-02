package com.bnpl.checkout.config;

import com.bnpl.common.security.BnplSecurityFilterFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import java.time.Clock;

@Configuration
public class CheckoutSecurityConfig {

    @Bean
    public SecurityFilterChain checkoutSecurityFilterChain(
            HttpSecurity http,
            @Value("${bnpl.security.internal-auth-secret}") String internalAuthSecret,
            Clock clock,
            ObjectMapper objectMapper) throws Exception {
        return BnplSecurityFilterFactory.build(http, internalAuthSecret, clock, objectMapper, auth -> {
            auth.requestMatchers(HttpMethod.POST, "/v1/orders/checkout").permitAll();
            auth.requestMatchers(HttpMethod.GET, "/v1/orders/**").permitAll();
            auth.anyRequest().authenticated();
        });
    }
}
