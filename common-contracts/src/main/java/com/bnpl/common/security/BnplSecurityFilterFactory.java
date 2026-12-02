package com.bnpl.common.security;

import com.bnpl.common.web.BnplProblemDetailSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;
import java.time.Clock;
import java.util.function.Consumer;

public final class BnplSecurityFilterFactory {

    private BnplSecurityFilterFactory() {}

    public static SecurityFilterChain build(
            HttpSecurity http,
            String internalAuthSecret,
            Clock clock,
            ObjectMapper objectMapper,
            Consumer<AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry> rules)
            throws Exception {
        BnplServiceAuthFilter authFilter = new BnplServiceAuthFilter(internalAuthSecret, clock);

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, authEx) -> writeProblem(
                                res, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                                "Missing or invalid service authentication token", "Unauthorized",
                                clock, objectMapper))
                        .accessDeniedHandler((req, res, deniedEx) -> writeProblem(
                                res, HttpStatus.FORBIDDEN, "FORBIDDEN",
                                "Insufficient service privileges for requested resource", "Forbidden",
                                clock, objectMapper)))
                .authorizeHttpRequests(auth -> {
                    auth.dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll();
                    auth.requestMatchers("/actuator/health/**", "/actuator/prometheus", "/actuator/info").permitAll();
                    rules.accept(auth);
                })
                .addFilterBefore(authFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    private static void writeProblem(HttpServletResponse response,
                                     HttpStatus status,
                                     String errorCode,
                                     String detail,
                                     String title,
                                     Clock clock,
                                     ObjectMapper objectMapper) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        ProblemDetail problem = BnplProblemDetailSupport.create(status, errorCode, detail, title, clock);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
