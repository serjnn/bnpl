package com.bnpl.common.web;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WebInfrastructureTest {

    private static final Logger log = LoggerFactory.getLogger(WebInfrastructureTest.class);

    @Test
    void correlationIdFilterShouldPropagateIncomingHeaderAndCleanMdc() throws Exception {
        CorrelationIdFilter filter = new CorrelationIdFilter();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationConstants.CORRELATION_ID_HEADER, "corr-12345");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInsideFilter = new AtomicReference<>();

        FilterChain chain = (req, res) -> mdcInsideFilter.set(MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY));
        filter.doFilter(request, response, chain);

        assertThat(mdcInsideFilter.get()).isEqualTo("corr-12345");
        assertThat(response.getHeader(CorrelationConstants.CORRELATION_ID_HEADER)).isEqualTo("corr-12345");
        assertThat(MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY)).isNull();
    }

    @Test
    void problemDetailSupportShouldHideInternalExceptionMessageOn500() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-01T10:15:30Z"), ZoneOffset.UTC);
        MDC.put(CorrelationConstants.CORRELATION_ID_MDC_KEY, "corr-err-1");
        try {
            ProblemDetail detail = BnplProblemDetailSupport.internalServerError(
                    new RuntimeException("jdbc:postgresql://secret-internal-host/db password=leak"), log, fixed);

            assertThat(detail.getStatus()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value());
            assertThat(detail.getDetail()).doesNotContain("secret-internal-host", "password=leak");
            assertThat(detail.getProperties()).containsKeys("errorId", "errorCode", "timestamp", "correlationId");
            assertThat(detail.getProperties().get("timestamp")).isEqualTo(Instant.parse("2026-12-01T10:15:30Z"));
        } finally {
            MDC.clear();
        }
    }

    @Test
    void pooledRestClientFactoryShouldBuildClient() {
        RestClient client = BnplRestClientFactory.create(Duration.ofMillis(500), Duration.ofMillis(1000));
        assertThat(client).isNotNull();
    }
}
