package com.bnpl.checkout.service;

import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.checkout.domain.OutboxMessageEntity;
import com.bnpl.checkout.dto.CheckoutRequest;
import com.bnpl.checkout.dto.CheckoutResponse;
import com.bnpl.checkout.repository.BnplOrderRepository;
import com.bnpl.checkout.repository.OutboxMessageRepository;
import com.bnpl.common.enums.OrderStatus;
import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Testcontainers
class CheckoutHardeningIntegrationTest {

    private static HttpServer downstreamServer;
    private static ExecutorService serverExecutor;
    private static int downstreamPort;
    private static final AtomicReference<String> lastPaymentAuthHeader = new AtomicReference<>();
    private static final AtomicBoolean simulatePaymentTimeout = new AtomicBoolean(false);
    private static final AtomicReference<String> inquiryStatus = new AtomicReference<>("SUCCEEDED");
    private static final AtomicBoolean voidCalled = new AtomicBoolean(false);
    private static final CountDownLatch paymentInFlightGate = new CountDownLatch(1);
    private static final AtomicBoolean blockFirstPayment = new AtomicBoolean(false);

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @BeforeAll
    static void startDownstreamServer() throws Exception {
        downstreamServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        downstreamServer.setExecutor(serverExecutor);
        downstreamPort = downstreamServer.getAddress().getPort();

        downstreamServer.createContext("/v1/scoring/evaluate", exchange -> {
            String resp = """
                    {"decisionId":"00000000-0000-0000-0000-000000000001","orderId":"00000000-0000-0000-0000-000000000002","track":"FAST_TRACK","pdnRatio":null,"score":800,"decision":"APPROVED","rejectionReason":null}
                    """;
            sendJson(exchange, 200, resp);
        });

        downstreamServer.createContext("/v1/payments/tokens/", exchange -> {
            String token = exchange.getRequestURI().getPath().substring("/v1/payments/tokens/".length());
            String resp = """
                    {"cardToken":"%s","userId":"00000000-0000-0000-0000-000000000001","cardMask":"411122******4444","cardBlindHash":"blind_tok_123"}
                    """.formatted(token);
            sendJson(exchange, 200, resp);
        });

        downstreamServer.createContext("/v1/payments/charge", exchange -> {
            lastPaymentAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (blockFirstPayment.get()) {
                try {
                    paymentInFlightGate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (simulatePaymentTimeout.get()) {
                try {
                    Thread.sleep(900);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String resp = """
                    {"paymentIntentId":"11111111-1111-1111-1111-111111111111","orderId":"22222222-2222-2222-2222-222222222222","status":"SUCCEEDED","externalTxId":"tx_ok_1","cardToken":"tok_card_ok","cardMask":"411122******4444","createdAt":"2026-12-01T12:00:00Z"}
                    """;
            sendJson(exchange, 200, resp);
        });

        downstreamServer.createContext("/v1/payments/by-idempotency-key/", exchange -> {
            String resp = """
                    {"paymentIntentId":"11111111-1111-1111-1111-111111111111","orderId":"22222222-2222-2222-2222-222222222222","status":"%s","externalTxId":"tx_recovered_1","cardToken":"tok_card_recovered","cardMask":"411122******4444","createdAt":"2026-12-01T12:00:00Z"}
                    """.formatted(inquiryStatus.get());
            sendJson(exchange, 200, resp);
        });

        downstreamServer.createContext("/v1/payments/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/void")) {
                voidCalled.set(true);
                String resp = """
                        {"paymentIntentId":"11111111-1111-1111-1111-111111111111","orderId":"22222222-2222-2222-2222-222222222222","status":"FAILED","failureCode":"CHECKOUT_VOIDED","cardToken":"tok_card_recovered","cardMask":"411122******4444","createdAt":"2026-12-01T12:00:00Z"}
                        """;
                sendJson(exchange, 200, resp);
            } else {
                sendJson(exchange, 404, "{}");
            }
        });

        downstreamServer.start();
    }

    @AfterAll
    static void stopServer() {
        if (downstreamServer != null) {
            downstreamServer.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json)
            throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=checkout_schema");
        registry.add("spring.datasource.username", () -> "checkout_app");
        registry.add("spring.datasource.password", () -> "CheckoutAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "checkout_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "checkout_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "checkout_schema");
        registry.add("spring.liquibase.user", () -> "checkout_migrator");
        registry.add("spring.liquibase.password", () -> "CheckoutMigratorPass2026!");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
        registry.add("bnpl.scheduling.enabled", () -> "false");
        registry.add("bnpl.checkout.payment-service-url",
                () -> "http://127.0.0.1:" + downstreamPort + "/v1/payments/charge");
        registry.add("bnpl.checkout.risk-scoring-service-url",
                () -> "http://127.0.0.1:" + downstreamPort + "/v1/scoring/evaluate");
        registry.add("bnpl.checkout.payment-timeout-ms", () -> "400");
        registry.add("bnpl.checkout.scoring-timeout-ms", () -> "400");
        registry.add("bnpl.checkout.recovery-window-seconds", () -> "900");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private BnplOrderRepository orderRepository;

    @Autowired
    private OutboxMessageRepository outboxMessageRepository;

    @Autowired
    private CheckoutPaymentRecoveryService recoveryService;

    @Test
    void shouldHandlePaymentTimeoutIntoUnknownAndRecoverWithoutGhostCharge() throws Exception {
        simulatePaymentTimeout.set(true);
        blockFirstPayment.set(false);
        inquiryStatus.set("SUCCEEDED");
        UUID userId = UUID.randomUUID();
        String merchantOrderId = "m-timeout-" + UUID.randomUUID();

        CheckoutRequest tokenizedReq = new CheckoutRequest(
                userId, merchantOrderId, new BigDecimal("100.00"), "RUB", "tok_pm_9999", null);

        String respJson = mockMvc.perform(post("/v1/orders/checkout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(tokenizedReq)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PAYMENT_UNKNOWN"))
                .andReturn().getResponse().getContentAsString();

        CheckoutResponse unknownResp = objectMapper.readValue(respJson, CheckoutResponse.class);
        assertThat(outboxMessageRepository.findAll())
                .noneMatch(m -> m.getAggregateId().equals(unknownResp.orderId()));

        // Now recovery job inquires payment-service and sees SUCCEEDED -> heals order AUTHORIZED + writes outbox
        int recovered = recoveryService.recoverUnknownPayments();
        assertThat(recovered).isEqualTo(1);

        mockMvc.perform(get("/v1/orders/{id}", unknownResp.orderId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AUTHORIZED"))
                .andExpect(jsonPath("$.paymentExternalTxId").value("tx_recovered_1"))
                .andExpect(jsonPath("$.cardToken").value("tok_card_recovered"));

        List<OutboxMessageEntity> outbox = outboxMessageRepository.findAll().stream()
                .filter(m -> m.getAggregateId().equals(unknownResp.orderId()))
                .toList();
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).getAggregateId()).isEqualTo(unknownResp.orderId());

        // Verify checkout-service attached a valid signed JWT on outbound internal HTTP call + metrics exposed
        String outboundAuth = lastPaymentAuthHeader.get();
        assertThat(outboundAuth).startsWith(BnplSecurityRoles.BEARER_PREFIX);
        var claims = BnplServiceTokenCodec.verifyToken(
                outboundAuth.substring(BnplSecurityRoles.BEARER_PREFIX.length()),
                "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c",
                java.time.Clock.systemUTC());
        assertThat(claims).isPresent();
        assertThat(claims.get().sub()).isEqualTo("checkout-service");

        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk());
    }

    @Test
    void shouldPreventToctouOnConcurrentDuplicateMerchantOrderIdAndReturn422OnMismatch() throws Exception {
        simulatePaymentTimeout.set(false);
        blockFirstPayment.set(true);

        UUID userId = UUID.randomUUID();
        String merchantOrderId = "m-concurrent-" + UUID.randomUUID();
        CheckoutRequest req = new CheckoutRequest(
                userId, merchantOrderId, new BigDecimal("120.00"), "RUB", "tok_pm_ok", null);
        String body = objectMapper.writeValueAsString(req);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<Integer> call = () -> mockMvc.perform(post("/v1/orders/checkout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn().getResponse().getStatus();

        Future<Integer> f1 = pool.submit(call);
        Thread.sleep(250);
        Future<Integer> f2 = pool.submit(call);
        int secondStatus = f2.get(5, TimeUnit.SECONDS);
        paymentInFlightGate.countDown();
        int firstStatus = f1.get(5, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(List.of(firstStatus, secondStatus)).containsExactlyInAnyOrder(200, 409);

        // Reuse same merchantOrderId with different amount -> 422 IDEMPOTENCY_PARAMETER_MISMATCH
        CheckoutRequest mismatched = new CheckoutRequest(
                userId, merchantOrderId, new BigDecimal("150.00"), "RUB", "tok_pm_ok", null);
        mockMvc.perform(post("/v1/orders/checkout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mismatched)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("IDEMPOTENCY_PARAMETER_MISMATCH"));
    }

    @Test
    void shouldVoidExpiredPaymentUnknownOrderDuringRecovery() {
        voidCalled.set(false);
        inquiryStatus.set("SUCCEEDED");
        UUID expiredOrderId = UUID.randomUUID();
        BnplOrderEntity expiredUnknown = new BnplOrderEntity(
                expiredOrderId,
                "m-expired-" + expiredOrderId,
                UUID.randomUUID(),
                new BigDecimal("100.00"),
                "RUB",
                "hash-expired",
                OrderStatus.PAYMENT_UNKNOWN,
                Instant.now().minusSeconds(3600)
        );
        orderRepository.saveAndFlush(expiredUnknown);

        int recovered = recoveryService.recoverUnknownPayments();
        assertThat(recovered).isEqualTo(1);
        assertThat(voidCalled.get()).isTrue();

        BnplOrderEntity reloaded = orderRepository.findById(expiredOrderId).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.REJECTED);
        assertThat(reloaded.getRejectionReason()).isEqualTo("CHECKOUT_EXPIRED_VOIDED");
    }
}
