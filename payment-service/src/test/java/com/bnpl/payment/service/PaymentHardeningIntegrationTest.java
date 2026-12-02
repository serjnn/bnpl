package com.bnpl.payment.service;

import com.bnpl.common.crypto.HmacUtils;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.payment.config.PaymentProperties;
import com.bnpl.payment.domain.PaymentIntentEntity;
import com.bnpl.payment.dto.ChargeRequest;
import com.bnpl.payment.dto.ChargeResponse;
import com.bnpl.payment.dto.TokenizeCardRequest;
import com.bnpl.payment.dto.TokenizeCardResponse;
import com.bnpl.payment.dto.WebhookRequest;
import com.bnpl.payment.repository.PaymentIntentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Testcontainers
class PaymentHardeningIntegrationTest {

    private static final String AUTH_SECRET = "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c";

    private static HttpServer slowBankServer;
    private static int slowBankPort;

    @BeforeAll
    static void startSlowBankServer() throws Exception {
        slowBankServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowBankPort = slowBankServer.getAddress().getPort();
        slowBankServer.createContext("/mock-bank/v1/charge", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            String body = new String(reqBytes, StandardCharsets.UTF_8);
            if (body.contains("9999")) {
                try {
                    Thread.sleep(900);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] resp = "{\"success\":true,\"transactionId\":\"tx_slow_ok\",\"errorCode\":null}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        slowBankServer.start();
    }

    @AfterAll
    static void stopSlowBankServer() {
        if (slowBankServer != null) {
            slowBankServer.stop(0);
        }
    }

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=payment_schema");
        registry.add("spring.datasource.username", () -> "payment_app");
        registry.add("spring.datasource.password", () -> "PaymentAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "payment_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "payment_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "payment_schema");
        registry.add("spring.liquibase.user", () -> "payment_migrator");
        registry.add("spring.liquibase.password", () -> "PaymentMigratorPass2026!");
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
        registry.add("spring.task.scheduling.enabled", () -> "false");
        registry.add("bnpl.acquiring.timeout-ms", () -> "400");
        registry.add("bnpl.acquiring.gateway-url", () -> "http://127.0.0.1:" + slowBankPort + "/mock-bank/v1/charge");
        registry.add("bnpl.mock-bank.timeout-delay-ms", () -> "900");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PaymentProperties paymentProperties;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void shouldTimeoutIntoUnknownThenTransitionViaWebhookAndPreventConflictOverwrite() throws Exception {
        String checkoutBearer = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "checkout-service", java.util.List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE),
                AUTH_SECRET, java.time.Clock.systemUTC());

        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
        mockMvc.perform(get("/internal/v1/payments/settled-orders")).andExpect(status().isUnauthorized());

        // Point acquiring gateway to this random server port
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String idempotencyKey = "chaos-9999-" + UUID.randomUUID();

        // 1. Tokenize card first and verify token metadata lookup
        String tokJson = mockMvc.perform(post("/v1/payments/tokenize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new TokenizeCardRequest(userId, "4111222233339999"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        TokenizeCardResponse tokenized = objectMapper.readValue(tokJson, TokenizeCardResponse.class);
        assertThat(tokenized.cardMask()).isEqualTo("411122******9999");

        // 2. Charge without service JWT is rejected with 401
        ChargeRequest chargePayload = new ChargeRequest(
                orderId, userId, null, 1, new BigDecimal("25.00"), "RUB",
                null, tokenized.cardToken(), idempotencyKey);
        mockMvc.perform(post("/v1/payments/charge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(chargePayload)))
                .andExpect(status().isUnauthorized());

        // Call real /v1/payments/charge with tokenized 9999 card -> 900ms > 400ms client timeout -> UNKNOWN (202)
        String chargeJson = mockMvc.perform(post("/v1/payments/charge")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, checkoutBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(chargePayload)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.failureCode").value("GATEWAY_TIMEOUT"))
                .andReturn().getResponse().getContentAsString();
        ChargeResponse unknownResponse = objectMapper.readValue(chargeJson, ChargeResponse.class);
        PaymentIntentEntity unknownIntent = paymentIntentRepository.findById(unknownResponse.paymentIntentId()).orElseThrow();

        // UNKNOWN must NOT be cached in Redis
        assertThat(idempotencyService.getCachedEntry(idempotencyKey)).isEmpty();

        // 3. Deliver SUCCEEDED webhook -> transitions UNKNOWN -> SUCCEEDED
        WebhookRequest successWebhook = new WebhookRequest(
                unknownIntent.getId(), "tx_webhook_ok_1", PaymentStatus.SUCCEEDED, Instant.now());
        String successBody = objectMapper.writeValueAsString(successWebhook);
        String successSig = HmacUtils.computeHmacHex(successBody, paymentProperties.webhookSecret());

        mockMvc.perform(post("/v1/payments/webhook")
                        .header("X-Signature-SHA256", successSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(successBody))
                .andExpect(status().isOk());

        // Duplicate identical webhook is deduplicated idempotently
        mockMvc.perform(post("/v1/payments/webhook")
                        .header("X-Signature-SHA256", successSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(successBody))
                .andExpect(status().isOk());

        // 4. Conflicting FAILED webhook must be rejected with 409 CONFLICT, never corrupting SUCCEEDED
        WebhookRequest conflictWebhook = new WebhookRequest(
                unknownIntent.getId(), "tx_webhook_fail_conflict", PaymentStatus.FAILED, Instant.now());
        String conflictBody = objectMapper.writeValueAsString(conflictWebhook);
        String conflictSig = HmacUtils.computeHmacHex(conflictBody, paymentProperties.webhookSecret());

        mockMvc.perform(post("/v1/payments/webhook")
                        .header("X-Signature-SHA256", conflictSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictBody))
                .andExpect(status().isConflict());

        PaymentIntentEntity reloaded = paymentIntentRepository.findById(unknownIntent.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(reloaded.getExternalTxId()).isEqualTo("tx_webhook_ok_1");

        // 5. Inquiry by idempotency key returns SUCCEEDED
        mockMvc.perform(get("/v1/payments/by-idempotency-key/{key}", idempotencyKey)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, checkoutBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        // 6. Verify Lua unlock does NOT delete lock owned by another token
        String lockKey = "idempotency:lock:lua-owner-test";
        redisTemplate.opsForValue().set(lockKey, "owner-B");
        idempotencyService.releaseLock("lua-owner-test", "owner-A-stale");
        assertThat(redisTemplate.opsForValue().get(lockKey)).isEqualTo("owner-B");
        idempotencyService.releaseLock("lua-owner-test", "owner-B");
        assertThat(redisTemplate.opsForValue().get(lockKey)).isNull();
    }

    @Test
    void shouldRejectIdempotencyParameterMismatchWith422() throws Exception {
        String checkoutBearer = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "checkout-service", java.util.List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE),
                AUTH_SECRET, java.time.Clock.systemUTC());
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String key = "mismatch-" + UUID.randomUUID();

        ChargeResponse cached = new ChargeResponse(
                UUID.randomUUID(), orderId, userId, null, 1,
                new BigDecimal("25.00"), "RUB", PaymentStatus.SUCCEEDED,
                "tx_ok", "411122******4444", "tok_1", Instant.now()
        );
        ChargeRequest req1 = new ChargeRequest(
                orderId, userId, null, 1, new BigDecimal("25.00"), "RUB", "4111222233334444", null, key);
        String hash1 = PaymentService.computeRequestHash(req1,
                com.bnpl.common.crypto.CardUtils.calculateBlindHash("4111222233334444", paymentProperties.blindIndexPepper()));
        idempotencyService.saveTerminalResponse(key, hash1, cached, null);

        ChargeRequest reqDifferentAmount = new ChargeRequest(
                orderId, userId, null, 1, new BigDecimal("50.00"), "RUB", "4111222233334444", null, key);
        mockMvc.perform(post("/v1/payments/charge")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, checkoutBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reqDifferentAmount)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("IDEMPOTENCY_PARAMETER_MISMATCH"));
    }
}
