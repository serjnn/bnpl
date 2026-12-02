package com.bnpl.scoring.controller;

import com.bnpl.scoring.client.BkiGatewayClient;
import com.bnpl.scoring.client.CustomerProfileClient;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import com.bnpl.scoring.dto.CustomerPiiDto;
import com.bnpl.scoring.dto.ScoringEvaluateRequest;
import com.bnpl.scoring.dto.StopListRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class RiskScoringIntegrationTest {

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
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=scoring_schema");
        registry.add("spring.datasource.username", () -> "scoring_app");
        registry.add("spring.datasource.password", () -> "ScoringAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "scoring_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "scoring_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "scoring_schema");
        registry.add("spring.liquibase.user", () -> "scoring_migrator");
        registry.add("spring.liquibase.password", () -> "ScoringMigratorPass2026!");
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private BkiGatewayClient bkiGatewayClient;

    @MockBean
    private CustomerProfileClient customerProfileClient;

    @Test
    void shouldCacheBkiReportInRedisAcrossHeavyTrackRequestsAndEnforceStopList() throws Exception {
        UUID userId = UUID.randomUUID();
        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(Optional.of(
                new CustomerPiiDto(userId, "Test User", "4510123456", new BigDecimal("100000.00"))
        ));
        when(bkiGatewayClient.fetchCreditReport(userId, "4510123456")).thenReturn(new BkiCreditReportDto(
                UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("15000.00"), 760, 1, 0, Instant.now()
        ));

        // 1. Fast Track (< 50,000 RUB)
        ScoringEvaluateRequest fastReq = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("12000.00"), "hash_fast", null, null
        );
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(fastReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("FAST_TRACK"))
                .andExpect(jsonPath("$.decision").value("APPROVED"));

        // 2. Heavy Track 1st order -> BKI cache MISS -> fetches from BkiGatewayClient and caches in Redis
        ScoringEvaluateRequest heavy1 = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("60000.00"), "hash_heavy", null, null
        );
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(heavy1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("HEAVY_TRACK"))
                .andExpect(jsonPath("$.decision").value("APPROVED"))
                .andExpect(jsonPath("$.pdnRatio").value(0.15))
                .andExpect(jsonPath("$.bkiCacheHit").value(false));

        // 3. Heavy Track 2nd order for same user -> Redis cache HIT -> BkiGatewayClient NOT called again!
        ScoringEvaluateRequest heavy2 = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("55000.00"), "hash_heavy", null, null
        );
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(heavy2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("HEAVY_TRACK"))
                .andExpect(jsonPath("$.decision").value("APPROVED"))
                .andExpect(jsonPath("$.bkiCacheHit").value(true));

        verify(bkiGatewayClient, times(1)).fetchCreditReport(userId, "4510123456");

        // 4. Add card blind hash to stop-list and verify rejection
        mockMvc.perform(post("/v1/scoring/stop-list")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new StopListRequest("hash_blocked", "FRAUD"))))
                .andExpect(status().isCreated());

        ScoringEvaluateRequest blockedReq = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("5000.00"), "hash_blocked", null, null
        );
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(blockedReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("CARD_IN_STOP_LIST: FRAUD"));
    }
}
