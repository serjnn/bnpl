package com.bnpl.ledger.service;

import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.dto.ResolveQuarantineRequest;
import com.bnpl.ledger.dto.SettledOrderSummary;
import com.bnpl.ledger.repository.ReconciliationQuarantineRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import net.javacrumbs.shedlock.core.LockProvider;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import jakarta.persistence.EntityManagerFactory;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Testcontainers
class LedgerHardeningIntegrationTest {

    private static final String AUTH_SECRET = "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c";
    private static final java.util.concurrent.atomic.AtomicReference<String> lastOutboundAuth =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static HttpServer paymentMockServer;
    private static int paymentMockPort;
    private static final UUID ORDER_MATCHED = UUID.fromString("00000000-0000-0000-0000-000000000011");
    private static final UUID ORDER_MISMATCH = UUID.fromString("00000000-0000-0000-0000-000000000012");

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @BeforeAll
    static void startMockPaymentServer() throws Exception {
        paymentMockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paymentMockPort = paymentMockServer.getAddress().getPort();

        paymentMockServer.createContext("/internal/v1/payments/settled-orders/lookup", exchange -> {
            String resp = """
                    [{"orderId":"%s","totalSettledAmount":25.00,"paymentCount":1}]
                    """.formatted(ORDER_MATCHED);
            sendJson(exchange, resp);
        });

        paymentMockServer.createContext("/internal/v1/payments/settled-orders", exchange -> {
            lastOutboundAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String query = exchange.getRequestURI().getQuery();
            String resp;
            if (query != null && query.contains("lastSeenOrderId")) {
                resp = "[]";
            } else {
                resp = """
                        [
                          {"orderId":"%s","totalSettledAmount":25.00,"paymentCount":1},
                          {"orderId":"%s","totalSettledAmount":50.00,"paymentCount":1}
                        ]
                        """.formatted(ORDER_MATCHED, ORDER_MISMATCH);
            }
            sendJson(exchange, resp);
        });
        paymentMockServer.start();
    }

    @AfterAll
    static void stopMockPaymentServer() {
        if (paymentMockServer != null) {
            paymentMockServer.stop(0);
        }
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, String json) throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=ledger_schema");
        registry.add("spring.datasource.username", () -> "ledger_app");
        registry.add("spring.datasource.password", () -> "LedgerAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "ledger_schema");
        registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> "true");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "ledger_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "ledger_schema");
        registry.add("spring.liquibase.user", () -> "ledger_migrator");
        registry.add("spring.liquibase.password", () -> "LedgerMigratorPass2026!");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
        registry.add("bnpl.scheduling.enabled", () -> "false");
        registry.add("bnpl.ledger.payment-service-url", () -> "http://127.0.0.1:" + paymentMockPort);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DoubleEntryLedgerService ledgerService;

    @Autowired
    private ReconciliationJob reconciliationJob;

    @Autowired
    private ReconciliationTransactionService reconciliationTransactionService;

    @Autowired
    private ReconciliationQuarantineRepository quarantineRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @MockBean
    private LockProvider lockProvider;

    @Test
    void shouldRejectDoubleReversalEnforceDbImmutabilityAndBatchReconcileWithoutNPlusOne() throws Exception {
        when(lockProvider.lock(any())).thenReturn(Optional.of(() -> {}));

        UUID authEventId = UUID.randomUUID();
        UUID settleEventId = UUID.randomUUID();
        Instant pastTime = Instant.now().minusSeconds(120);

        JournalEntryEntity posted = ledgerService.recordOrderAuthorized(
                authEventId,
                new OrderAuthorizedEvent(authEventId, ORDER_MATCHED, UUID.randomUUID(), "ORD-R4",
                        new BigDecimal("100.00"), "RUB", "tok_r4", pastTime));

        ledgerService.recordPaymentSettled(
                settleEventId,
                new PaymentSettledEvent(settleEventId, UUID.randomUUID(), ORDER_MATCHED, UUID.randomUUID(),
                        null, 1, new BigDecimal("25.00"), "RUB", "tx_r4", pastTime));

        String adminBearer = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "ops-finance", List.of(BnplSecurityRoles.ROLE_ADMIN), AUTH_SECRET, java.time.Clock.systemUTC());

        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
        mockMvc.perform(get("/v1/ledger/quarantine")).andExpect(status().isUnauthorized());

        // 1. First HTTP reversal succeeds; second HTTP reversal returns 409 CONFLICT (DUPLICATE_REVERSAL)
        mockMvc.perform(post("/v1/ledger/entries/{id}/reverse", posted.getId()))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/v1/ledger/entries/{id}/reverse", posted.getId())
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVERSED"));

        mockMvc.perform(post("/v1/ledger/entries/{id}/reverse", posted.getId())
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, adminBearer))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DUPLICATE_REVERSAL"));

        // 2. Native SQL UPDATE/DELETE against ledger_schema is rejected by DB permissions & immutability trigger
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE ledger_schema.journal_entries SET event_type = 'TAMPERED' WHERE id = ?", posted.getId()))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "DELETE FROM ledger_schema.ledger_lines WHERE journal_entry_id = ?", posted.getId()))
                .isInstanceOf(Exception.class);

        // 3. Batch reconciliation executes with O(1) queries per batch (no N+1 per-order queries)
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        int quarantined = reconciliationTransactionService.reconcileOrderBatch(
                List.of(
                        new SettledOrderSummary(ORDER_MATCHED, new BigDecimal("25.00"), 1),
                        new SettledOrderSummary(ORDER_MISMATCH, new BigDecimal("50.00"), 1)
                ),
                Instant.now()
        );
        assertThat(quarantined).isEqualTo(1);
        // 1 batch SUM query + 1 existing-quarantine check + 1 INSERT = 3 statements (independent of batch size)
        assertThat(stats.getPrepareStatementCount()).isLessThanOrEqualTo(4);

        // 4. Paginated quarantine listing + PATCH resolve workflow
        var openItems = quarantineRepository.findByStatusOrderByCreatedAtDesc(QuarantineStatus.OPEN);
        assertThat(openItems).hasSize(1);
        UUID quarantineId = openItems.get(0).getId();

        mockMvc.perform(get("/v1/ledger/quarantine")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].orderId").value(ORDER_MISMATCH.toString()));

        mockMvc.perform(patch("/v1/ledger/quarantine/{id}/resolve", quarantineId)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ResolveQuarantineRequest("ops-admin", "Verified bank batch adjustment"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedBy").value("ops-admin"));

        // 5. Async reconciliation trigger returns 202 Accepted
        mockMvc.perform(post("/v1/ledger/reconciliation/run")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, adminBearer))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        // Ensure bidirectional reconciliationJob executes cleanly against mock payment server with signed JWT
        reconciliationJob.executeReconciliationAsOf(Instant.now());
        String outboundJwt = lastOutboundAuth.get();
        assertThat(outboundJwt).startsWith(BnplSecurityRoles.BEARER_PREFIX);
        assertThat(BnplServiceTokenCodec.verifyToken(
                outboundJwt.substring(BnplSecurityRoles.BEARER_PREFIX.length()),
                AUTH_SECRET, java.time.Clock.systemUTC()))
                .isPresent()
                .get()
                .extracting(BnplServiceTokenCodec.ServiceClaims::sub)
                .isEqualTo("ledger-service");
    }
}
