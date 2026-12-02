package com.bnpl.ledger.config;

import com.bnpl.common.security.BnplSecurityFilterFactory;
import com.bnpl.common.security.BnplSecurityRoles;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import java.time.Clock;

@Configuration
public class LedgerSecurityConfig {

    @Bean
    public SecurityFilterChain ledgerSecurityFilterChain(
            HttpSecurity http,
            @Value("${bnpl.security.internal-auth-secret}") String internalAuthSecret,
            Clock clock,
            ObjectMapper objectMapper) throws Exception {
        return BnplSecurityFilterFactory.build(http, internalAuthSecret, clock, objectMapper, auth -> {
            auth.requestMatchers("/v1/ledger/**")
                    .hasAnyRole(BnplSecurityRoles.INTERNAL_SERVICE, BnplSecurityRoles.ADMIN);
            auth.anyRequest().authenticated();
        });
    }
}
