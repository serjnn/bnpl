package com.bnpl.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Propagates X-Correlation-Id across HTTP ingress, SLF4J MDC, and response headers.
 */
public class CorrelationIdFilter extends OncePerRequestFilter {

    private static final int MAX_CORRELATION_ID_LENGTH = 128;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String incoming = request.getHeader(CorrelationConstants.CORRELATION_ID_HEADER);
        String correlationId = (incoming != null && !incoming.isBlank() && incoming.length() <= MAX_CORRELATION_ID_LENGTH)
                ? incoming.trim()
                : UUID.randomUUID().toString();

        String prevCorrelationId = MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY);
        String prevTraceId = MDC.get(CorrelationConstants.TRACE_ID_MDC_KEY);

        MDC.put(CorrelationConstants.CORRELATION_ID_MDC_KEY, correlationId);
        if (prevTraceId == null || prevTraceId.isBlank()) {
            MDC.put(CorrelationConstants.TRACE_ID_MDC_KEY, correlationId);
        }
        response.setHeader(CorrelationConstants.CORRELATION_ID_HEADER, correlationId);

        try {
            filterChain.doFilter(request, response);
        } finally {
            restoreMdc(CorrelationConstants.CORRELATION_ID_MDC_KEY, prevCorrelationId);
            restoreMdc(CorrelationConstants.TRACE_ID_MDC_KEY, prevTraceId);
        }
    }

    private static void restoreMdc(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }
}
