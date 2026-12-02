package com.bnpl.common.web;

import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.MDC;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Factory for pooled Apache HttpClient 5 {@link RestClient} instances with bounded timeouts,
 * {@code X-Correlation-Id}/{@code X-Order-Id} propagation, and optional internal service JWT auth.
 */
public final class BnplRestClientFactory {

    private static final int DEFAULT_MAX_CONN_TOTAL = 100;
    private static final int DEFAULT_MAX_CONN_PER_ROUTE = 25;

    private BnplRestClientFactory() {}

    public static RestClient create(Duration connectTimeout, Duration readTimeout) {
        return create(connectTimeout, readTimeout, DEFAULT_MAX_CONN_TOTAL, DEFAULT_MAX_CONN_PER_ROUTE);
    }

    public static RestClient create(Duration connectTimeout,
                                    Duration readTimeout,
                                    ClientHttpRequestInterceptor... extraInterceptors) {
        return create(connectTimeout, readTimeout, DEFAULT_MAX_CONN_TOTAL, DEFAULT_MAX_CONN_PER_ROUTE, extraInterceptors);
    }

    public static RestClient create(Duration connectTimeout,
                                    Duration readTimeout,
                                    int maxConnTotal,
                                    int maxConnPerRoute,
                                    ClientHttpRequestInterceptor... extraInterceptors) {
        Timeout connect = Timeout.of(connectTimeout);
        Timeout response = Timeout.of(readTimeout);

        PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(maxConnTotal)
                .setMaxConnPerRoute(maxConnPerRoute)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(connect)
                        .setTimeToLive(TimeValue.ofMinutes(5))
                        .build())
                .setDefaultSocketConfig(SocketConfig.custom()
                        .setSoTimeout(response)
                        .build())
                .build();

        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(connect)
                .setResponseTimeout(response)
                .build();

        CloseableHttpClient httpClient = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .evictExpiredConnections()
                .evictIdleConnections(TimeValue.ofSeconds(30))
                .build();

        HttpComponentsClientHttpRequestFactory requestFactory = new HttpComponentsClientHttpRequestFactory(httpClient);

        RestClient.Builder builder = RestClient.builder()
                .requestFactory(requestFactory)
                .requestInterceptor(correlationInterceptor());
        if (extraInterceptors != null) {
            for (ClientHttpRequestInterceptor interceptor : extraInterceptors) {
                if (interceptor != null) {
                    builder.requestInterceptor(interceptor);
                }
            }
        }
        return builder.build();
    }

    public static ClientHttpRequestInterceptor correlationInterceptor() {
        return (request, body, execution) -> {
            if (!request.getHeaders().containsKey(CorrelationConstants.CORRELATION_ID_HEADER)) {
                String correlationId = MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY);
                if (correlationId == null || correlationId.isBlank()) {
                    correlationId = UUID.randomUUID().toString();
                }
                request.getHeaders().set(CorrelationConstants.CORRELATION_ID_HEADER, correlationId);
            }
            if (!request.getHeaders().containsKey(CorrelationIdFilter.ORDER_ID_HEADER)) {
                String orderId = MDC.get(CorrelationConstants.ORDER_ID_MDC_KEY);
                if (orderId != null && !orderId.isBlank()) {
                    request.getHeaders().set(CorrelationIdFilter.ORDER_ID_HEADER, orderId);
                }
            }
            return execution.execute(request, body);
        };
    }

    public static ClientHttpRequestInterceptor serviceAuthInterceptor(String serviceName,
                                                                      String internalAuthSecret,
                                                                      Clock clock) {
        return serviceAuthInterceptor(
                serviceName, List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE), internalAuthSecret, clock);
    }

    public static ClientHttpRequestInterceptor serviceAuthInterceptor(String serviceName,
                                                                      List<String> roles,
                                                                      String internalAuthSecret,
                                                                      Clock clock) {
        return (request, body, execution) -> {
            if (!request.getHeaders().containsKey(BnplSecurityRoles.AUTHORIZATION_HEADER)) {
                String token = BnplServiceTokenCodec.issueToken(serviceName, roles, internalAuthSecret, clock);
                request.getHeaders().set(
                        BnplSecurityRoles.AUTHORIZATION_HEADER, BnplSecurityRoles.BEARER_PREFIX + token);
            }
            return execution.execute(request, body);
        };
    }
}
