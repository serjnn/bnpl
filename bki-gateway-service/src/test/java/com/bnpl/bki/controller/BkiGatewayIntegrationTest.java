package com.bnpl.bki.controller;

import com.bnpl.bki.client.CustomerProfileClient;
import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.domain.ExportStatus;
import com.bnpl.bki.dto.CustomerPiiResponse;
import com.bnpl.bki.listener.BkiContractEventListener;
import com.bnpl.bki.repository.BkiExportQueueRepository;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class BkiGatewayIntegrationTest {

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
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BkiContractEventListener contractEventListener;

    @Autowired
    private BkiExportQueueRepository queueRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private CustomerProfileClient customerProfileClient;

    @MockBean
    private LockProvider lockProvider;

    @Test
    void shouldConsumeContractEventsIdempotentlyAndExportSignedBatch() throws Exception {
        when(lockProvider.lock(any())).thenReturn(Optional.of(() -> {}));

        UUID userId = UUID.randomUUID();
        UUID contractId = UUID.randomUUID();
        UUID closedEventId = UUID.randomUUID();
        UUID overdueEventId = UUID.randomUUID();

        ContractClosedEvent closedEvent = new ContractClosedEvent(
                closedEventId, contractId, UUID.randomUUID(), userId, new BigDecimal("100.00"), Instant.now());
        InstallmentOverdueEvent overdueEvent = new InstallmentOverdueEvent(
                overdueEventId, contractId, UUID.randomUUID(), userId, UUID.randomUUID(), 2,
                new BigDecimal("25.00"), "INSUFFICIENT_FUNDS", Instant.now());

        String closedJson = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, closedEventId, EventTypes.CONTRACT_CLOSED, Instant.now(), "corr-bki-1", closedEvent);
        contractEventListener.onContractEvent(closedJson);
        // Replay duplicate eventId -> ignored
        contractEventListener.onContractEvent(closedJson);
        contractEventListener.onContractEvent(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, overdueEventId, EventTypes.INSTALLMENT_OVERDUE, Instant.now(), "corr-bki-2", overdueEvent));

        List<BkiExportQueueEntity> queued = queueRepository.findAllByOrderByCreatedAtDesc();
        assertThat(queued).hasSize(2);
        assertThat(queued).allMatch(item -> item.getStatus() == ExportStatus.PENDING);

        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(new CustomerPiiResponse(
                userId, "Petr Petrov", "4510112233", "11223344556", "770123456789",
                "+79997778899", "+7999***8899", LocalDate.of(1988, 4, 20),
                "Moscow", new BigDecimal("140000.00"), Instant.now()
        ));

        mockMvc.perform(post("/v1/bki/export/run"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exportedCount").value(2))
                .andExpect(jsonPath("$.failedCount").value(0));

        List<BkiExportQueueEntity> exported = queueRepository.findAllByOrderByCreatedAtDesc();
        assertThat(exported).allMatch(item -> item.getStatus() == ExportStatus.EXPORTED);
        assertThat(exported).allMatch(item -> item.getVersion() == 1L);

        // Mock Credit Report endpoint
        String creditReportReq = objectMapper.writeValueAsString(
                new com.bnpl.bki.dto.CreditReportRequest(userId, "45109999"));
        mockMvc.perform(post("/internal/v1/bki/credit-report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(creditReportReq))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalMonthlyObligations").value(90000.00))
                .andExpect(jsonPath("$.overdueCount").value(2));
    }
}
