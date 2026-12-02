package com.bnpl.scoring.controller;

import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.scoring.client.BkiGatewayClient;
import com.bnpl.scoring.client.CustomerProfileClient;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import com.bnpl.scoring.dto.CustomerPiiDto;
import com.bnpl.scoring.dto.ScoringEvaluateRequest;
import com.bnpl.scoring.dto.StopListRequest;
import com.bnpl.scoring.dto.StopListResponse;
import com.bnpl.scoring.service.BkiReportCacheService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Testcontainers
class RiskScoringIntegrationTest {

    private static final String AUTH_SECRET = "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c";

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
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockBean
    private BkiGatewayClient bkiGatewayClient;

    @MockBean
    private CustomerProfileClient customerProfileClient;

    private String checkoutBearer() {
        return BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "checkout-service", List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE), AUTH_SECRET, java.time.Clock.systemUTC());
    }

    @Test
    void shouldCacheBkiWithPassportHashEnforceSlidingVelocityAndManageStopList() throws Exception {
        String authHeader = checkoutBearer();
        UUID userId = UUID.randomUUID();
        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(Optional.of(
                new CustomerPiiDto(userId, "Test User", "4510123456", new BigDecimal("100000.00"))
        ));
        when(bkiGatewayClient.fetchCreditReport(userId, "4510123456")).thenReturn(new BkiCreditReportDto(
                UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("15000.00"), 760, 1, 0, Instant.now()
        ));

        // 0. Health/Prometheus permitted; unauthenticated scoring/stop-list rejected 401
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
        mockMvc.perform(get("/v1/scoring/stop-list")).andExpect(status().isUnauthorized());

        // 1. Fast Track (< 50,000 RUB)
        ScoringEvaluateRequest fastReq = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("12000.00"), "hash_fast"
        );
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(fastReq)))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/v1/scoring/evaluate")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(fastReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("FAST_TRACK"))
                .andExpect(jsonPath("$.decision").value("APPROVED"));

        // 2. Heavy Track 1st order -> BKI cache MISS -> fetches authoritative PII & BKI, stores PDN (0.4500)
        ScoringEvaluateRequest heavy1 = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("60000.00"), "hash_heavy"
        );
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(heavy1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("HEAVY_TRACK"))
                .andExpect(jsonPath("$.decision").value("APPROVED"))
                .andExpect(jsonPath("$.pdnRatio").value(0.45))
                .andExpect(jsonPath("$.bkiCacheHit").value(false));

        // Verify cache key includes hashed passport suffix and never leaks raw passport
        String hashPrefix = BkiReportCacheService.passportKeyHash(userId, "4510123456");
        Set<String> keys = redisTemplate.keys("bki:credit-report:" + userId + ":*");
        assertThat(keys).containsExactly("bki:credit-report:" + userId + ":" + hashPrefix);
        assertThat(keys).allMatch(k -> !k.contains("4510123456"));

        // 3. Heavy Track 2nd order for same user -> Redis cache HIT -> BkiGatewayClient NOT called again!
        ScoringEvaluateRequest heavy2 = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("55000.00"), "hash_heavy"
        );
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(heavy2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("HEAVY_TRACK"))
                .andExpect(jsonPath("$.decision").value("APPROVED"))
                .andExpect(jsonPath("$.bkiCacheHit").value(true));

        verify(bkiGatewayClient, times(1)).fetchCreditReport(userId, "4510123456");

        // 4. Stop-list add, keyset listing, rejection, soft DELETE, and 404 on second delete
        mockMvc.perform(post("/v1/scoring/stop-list")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new StopListRequest("hash_blocked", "FRAUD"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true));

        MvcResult listRes = mockMvc.perform(get("/v1/scoring/stop-list")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andReturn();
        List<StopListResponse> stopList = objectMapper.readValue(
                listRes.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat(stopList).extracting(StopListResponse::cardBlindHash).contains("hash_blocked");

        mockMvc.perform(post("/v1/scoring/evaluate")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ScoringEvaluateRequest(
                                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("5000.00"), "hash_blocked"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("CARD_IN_STOP_LIST: FRAUD"));

        mockMvc.perform(delete("/v1/scoring/stop-list/{hash}", "hash_blocked")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/v1/scoring/stop-list/{hash}", "hash_blocked")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/v1/scoring/evaluate")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ScoringEvaluateRequest(
                                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("5000.00"), "hash_blocked"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("APPROVED"));

        // 5. Atomic Lua sliding-window velocity limit enforces limit=5 with finite TTL
        UUID velocityUser = UUID.randomUUID();
        for (int i = 1; i <= 5; i++) {
            mockMvc.perform(post("/v1/scoring/evaluate")
                            .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(new ScoringEvaluateRequest(
                                    UUID.randomUUID(), velocityUser, new BigDecimal("2000.00"), "hash_vel_" + i))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.decision").value("APPROVED"));
        }

        mockMvc.perform(post("/v1/scoring/evaluate")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ScoringEvaluateRequest(
                                UUID.randomUUID(), velocityUser, new BigDecimal("2000.00"), "hash_vel_6"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("VELOCITY_LIMIT_EXCEEDED"));

        Long ttlSeconds = redisTemplate.getExpire("scoring:velocity:user:" + velocityUser);
        assertThat(ttlSeconds).isPositive();
    }
}
