package com.bnpl.bki.controller;

import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.bki.client.CustomerProfileClient;
import com.bnpl.bki.domain.BkiEventType;
import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.domain.ExportStatus;
import com.bnpl.bki.dto.BkiExportRunResponse;
import com.bnpl.bki.dto.BkiQueueItemResponse;
import com.bnpl.bki.dto.CreditReportRequest;
import com.bnpl.bki.dto.CustomerPiiResponse;
import com.bnpl.bki.listener.BkiContractEventListener;
import com.bnpl.bki.repository.BkiExportQueueRepository;
import com.bnpl.bki.service.BkiBatchExportJob;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Testcontainers
class BkiGatewayIntegrationTest {

    private static final String AUTH_SECRET = "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=bki_schema");
        registry.add("spring.datasource.username", () -> "bki_app");
        registry.add("spring.datasource.password", () -> "BkiAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "bki_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "bki_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "bki_schema");
        registry.add("spring.liquibase.user", () -> "bki_migrator");
        registry.add("spring.liquibase.password", () -> "BkiMigratorPass2026!");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
        registry.add("bnpl.scheduling.enabled", () -> "false");
        registry.add("bnpl.bki.max-retries", () -> "2");
        registry.add("bnpl.bki.retry-base-seconds", () -> "60");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BkiContractEventListener contractEventListener;

    @Autowired
    private BkiExportQueueRepository queueRepository;

    @Autowired
    private BkiBatchExportJob batchExportJob;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private CustomerProfileClient customerProfileClient;

    @MockBean
    private LockProvider lockProvider;

    @Test
    void shouldStripCardTokenBatchExportRetryBackoffPaginateAndServeCreditReport() throws Exception {
        when(lockProvider.lock(any())).thenReturn(Optional.of(() -> {}));

        UUID userId = UUID.randomUUID();
        UUID contractId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID authEventId = UUID.randomUUID();
        UUID closedEventId = UUID.randomUUID();
        UUID overdueEventId = UUID.randomUUID();

        OrderAuthorizedEvent authorizedEvent = new OrderAuthorizedEvent(
                authEventId, orderId, userId, "M-ORD-BKI-1", new BigDecimal("20000.00"),
                "RUB", "tok_sensitive_pan_999", Instant.now());
        ContractClosedEvent closedEvent = new ContractClosedEvent(
                closedEventId, contractId, orderId, userId, new BigDecimal("20000.00"), Instant.now());
        InstallmentOverdueEvent overdueEvent = new InstallmentOverdueEvent(
                overdueEventId, contractId, orderId, userId, UUID.randomUUID(), 2,
                new BigDecimal("5000.00"), "INSUFFICIENT_FUNDS", Instant.now());

        contractEventListener.onOrderAuthorized(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, authEventId, EventTypes.ORDER_AUTHORIZED, Instant.now(), "corr-bki-0", authorizedEvent));
        String closedJson = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, closedEventId, EventTypes.CONTRACT_CLOSED, Instant.now(), "corr-bki-1", closedEvent);
        contractEventListener.onContractEvent(closedJson);
        // Replay duplicate eventId -> ignored
        contractEventListener.onContractEvent(closedJson);
        contractEventListener.onContractEvent(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, overdueEventId, EventTypes.INSTALLMENT_OVERDUE, Instant.now(), "corr-bki-2", overdueEvent));

        List<BkiExportQueueEntity> queued = queueRepository.findAllByOrderByCreatedAtDesc();
        assertThat(queued).hasSize(3);
        assertThat(queued).allMatch(item -> item.getStatus() == ExportStatus.PENDING);

        // Verify cardToken was stripped from ORDER_AUTHORIZED projection before DB insert
        BkiExportQueueEntity issuedRow = queued.stream()
                .filter(item -> item.getEventType() == BkiEventType.CONTRACT_ISSUED)
                .findFirst()
                .orElseThrow();
        assertThat(issuedRow.getPayload()).doesNotContain("tok_sensitive_pan_999", "cardToken");

        when(customerProfileClient.fetchCustomerPiiBatch(List.of(userId))).thenReturn(Map.of(
                userId, new CustomerPiiResponse(
                        userId, "Petr Petrov", "4510112233", "11223344556", "770123456789",
                        "+79997778899", "+7999***8899", LocalDate.of(1988, 4, 20),
                        "Moscow", new BigDecimal("140000.00"), Instant.now()
                )
        ));

        BkiExportRunResponse runResult = batchExportJob.executeBatchExport();
        assertThat(runResult.exportedCount()).isEqualTo(3);
        assertThat(runResult.failedCount()).isZero();
        // Verify batch PII endpoint was invoked only ONCE for all 3 queue rows belonging to same user
        verify(customerProfileClient, times(1)).fetchCustomerPiiBatch(List.of(userId));

        List<BkiExportQueueEntity> exported = queueRepository.findAllByOrderByCreatedAtDesc();
        assertThat(exported).allMatch(item -> item.getStatus() == ExportStatus.EXPORTED);
        assertThat(exported).allMatch(item -> item.getVersion() == 1L);
        assertThat(exported).allMatch(item -> item.getExportBatchId() != null
                && item.getGostDigest() != null && item.getGostDigest().length() == 64
                && item.getExportedAt() != null);

        // Keyset cursor pagination over EXPORTED rows
        String authHeader = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "risk-scoring-service", List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE), AUTH_SECRET, java.time.Clock.systemUTC());

        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
        mockMvc.perform(get("/v1/bki/queue")).andExpect(status().isUnauthorized());

        MvcResult page1Res = mockMvc.perform(get("/v1/bki/queue")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .param("status", "EXPORTED")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andReturn();
        List<BkiQueueItemResponse> page1 = objectMapper.readValue(
                page1Res.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat(page1).hasSize(2);

        BkiQueueItemResponse cursor = page1.get(1);
        MvcResult page2Res = mockMvc.perform(get("/v1/bki/queue")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .param("status", "EXPORTED")
                        .param("lastCreatedAt", cursor.createdAt().toString())
                        .param("lastId", cursor.id().toString())
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andReturn();
        List<BkiQueueItemResponse> page2 = objectMapper.readValue(
                page2Res.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat(page2).hasSize(1);
        assertThat(page2.get(0).id()).isNotIn(page1.get(0).id(), page1.get(1).id());

        // Transient PII error applies retry_count + next_attempt_at backoff instead of permanent FAILED
        UUID transientUser = UUID.randomUUID();
        ContractClosedEvent transientEvent = new ContractClosedEvent(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), transientUser,
                new BigDecimal("1000.00"), Instant.now());
        BkiExportQueueEntity queuedRetryItem = queueRepository.saveAndFlush(new BkiExportQueueEntity(
                UUID.randomUUID(), transientEvent.contractId(), transientUser,
                BkiEventType.CONTRACT_CLOSED, "{}", ExportStatus.PENDING, Instant.now().minusSeconds(1)));

        when(customerProfileClient.fetchCustomerPiiBatch(List.of(transientUser)))
                .thenThrow(new IllegalStateException("PII Vault 503"));

        BkiExportRunResponse retryRun = batchExportJob.executeBatchExport();
        assertThat(retryRun.failedCount()).isEqualTo(1);

        BkiExportQueueEntity retriedRow = queueRepository.findById(queuedRetryItem.getId()).orElseThrow();
        assertThat(retriedRow.getStatus()).isEqualTo(ExportStatus.PENDING);
        assertThat(retriedRow.getRetryCount()).isEqualTo(1);
        assertThat(retriedRow.getLastError()).contains("PII Vault 503");
        assertThat(retriedRow.getNextAttemptAt()).isAfter(Instant.now());

        // Immediate follow-up run skips backed-off row
        BkiExportRunResponse immediateRun = batchExportJob.executeBatchExport();
        assertThat(immediateRun.exportedCount()).isZero();
        assertThat(immediateRun.failedCount()).isZero();

        // Async HTTP export trigger requires auth and returns 202 Accepted when authorized
        mockMvc.perform(post("/v1/bki/export/run"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/v1/bki/export/run")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        // Mock Credit Report endpoint requires auth
        String creditReportReq = objectMapper.writeValueAsString(new CreditReportRequest(userId, "45109999"));
        mockMvc.perform(post("/internal/v1/bki/credit-report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(creditReportReq))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/internal/v1/bki/credit-report")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(creditReportReq))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalMonthlyObligations").value(90000.00))
                .andExpect(jsonPath("$.overdueCount").value(2));
    }
}
