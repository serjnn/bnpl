package com.bnpl.pii.controller;

import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.pii.domain.CustomerProfileEntity;
import com.bnpl.pii.domain.PiiAuditLogEntity;
import com.bnpl.pii.dto.BatchPiiRequest;
import com.bnpl.pii.dto.PiiAuditLogResponse;
import com.bnpl.pii.dto.ProfileLookupRequest;
import com.bnpl.pii.repository.CustomerProfileRepository;
import com.bnpl.pii.repository.PiiAuditLogRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Testcontainers
class CustomerProfileIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=pii_schema");
        registry.add("spring.datasource.username", () -> "pii_app");
        registry.add("spring.datasource.password", () -> "PiiAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "pii_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "pii_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "pii_schema");
        registry.add("spring.liquibase.user", () -> "pii_migrator");
        registry.add("spring.liquibase.password", () -> "PiiMigratorPass2026!");
    }

    private static final String AUTH_SECRET = "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CustomerProfileRepository profileRepository;

    @Autowired
    private PiiAuditLogRepository auditLogRepository;

    @Autowired
    private ObjectMapper objectMapper;

    private String bearerFor(String serviceName) {
        return BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                serviceName, List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE), AUTH_SECRET, java.time.Clock.systemUTC());
    }

    @Test
    void shouldStoreEncryptedPiiLookupViaBlindIndexAndAuditVerifiedPrincipal() throws Exception {
        // 0. Health & Prometheus endpoints exposed without auth; internal PII routes deny 401/403
        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk());

        UUID userId = UUID.randomUUID();
        String createBody = objectMapper.writeValueAsString(new java.util.LinkedHashMap<String, Object>() {{
            put("userId", userId);
            put("fullName", "Sergey Sokolov");
            put("passportNumber", "4510 654321");
            put("snils", "112-233-445 95");
            put("inn", "770123456789");
            put("phone", "+79991234567");
            put("birthDate", "1991-08-24");
            put("registrationAddress", "Moscow, Arbat 12");
            put("monthlyIncome", 180000.00);
        }});

        // Unauthenticated internal write is rejected with 401 UNAUTHORIZED
        mockMvc.perform(post("/internal/v1/profiles")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("UNAUTHORIZED"));

        // Wrong role is rejected with 403 FORBIDDEN
        String wrongRoleBearer = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "read-only-viewer", List.of("ROLE_VIEWER"), AUTH_SECRET, java.time.Clock.systemUTC());
        mockMvc.perform(post("/internal/v1/profiles")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, wrongRoleBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FORBIDDEN"));

        // 1. Create encrypted profile with verified internal service JWT
        mockMvc.perform(post("/internal/v1/profiles")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("checkout-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.phoneMasked").value("+7999***4567"))
                .andExpect(jsonPath("$.passportBlindHash").isNotEmpty());

        // Verify raw database ciphertext contains NO plaintext PII
        CustomerProfileEntity stored = profileRepository.findById(userId).orElseThrow();
        String rawCiphertext = new String(stored.getEncryptedPiiBlob(), StandardCharsets.UTF_8);
        assertThat(rawCiphertext).doesNotContain("Sergey Sokolov", "654321", "112-233-445");

        // 2. O(1) Blind Index lookup via POST JSON body without decryption must NOT create an audit log
        mockMvc.perform(post("/internal/v1/profiles/lookup")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("risk-scoring-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ProfileLookupRequest("4510654321", null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.phoneMasked").value("+7999***4567"));

        assertThat(auditLogRepository.findByUserIdOrderByAccessedAtDesc(userId)).isEmpty();

        // 3. Decryption request without service JWT must return 401 UNAUTHORIZED
        mockMvc.perform(get("/internal/v1/profiles/{userId}/pii", userId)
                        .header("X-Caller-Service", "spoofed-service"))
                .andExpect(status().isUnauthorized());

        // 4. Authorized PII decryption ignores spoofed X-Caller-Service header and records verified JWT sub
        mockMvc.perform(get("/internal/v1/profiles/{userId}/pii", userId)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("bki-gateway-service"))
                        .header("X-Caller-Service", "hacker-spoof")
                        .header("X-Access-Reason", "218_FZ_EXPORT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.fullName").value("Sergey Sokolov"))
                .andExpect(jsonPath("$.passportNumber").value("4510 654321"))
                .andExpect(jsonPath("$.monthlyIncome").value(180000.00));

        List<PiiAuditLogEntity> auditLogs = auditLogRepository.findByUserIdOrderByAccessedAtDesc(userId);
        assertThat(auditLogs).hasSize(1);
        assertThat(auditLogs.get(0).getAccessorService()).isEqualTo("bki-gateway-service");
        assertThat(auditLogs.get(0).getReason()).isEqualTo("218_FZ_EXPORT");
        assertThat(auditLogs.get(0).getOutcome()).isEqualTo("GRANTED");
    }

    @Test
    void shouldHandleConflictsBatchUpdateKeysetAuditLogsAndErasure() throws Exception {
        UUID user1 = UUID.randomUUID();
        UUID user2 = UUID.randomUUID();
        UUID missingUser = UUID.randomUUID();

        // Create two profiles
        mockMvc.perform(post("/internal/v1/profiles")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("checkout-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(profileJson(user1, "Olga Orlova", "4511 111111", "222-333-444 55", "+79990001122", 140000.00)))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/internal/v1/profiles")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("checkout-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(profileJson(user2, "Pavel Pavlov", "4512 222222", "333-444-555 66", "+79990003344", 210000.00)))
                .andExpect(status().isCreated());

        // Same userId -> 409 PROFILE_ALREADY_EXISTS
        mockMvc.perform(post("/internal/v1/profiles")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("checkout-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(profileJson(user1, "Olga Duplicate", "4513 333333", "444-555-666 77", "+79990001122", 140000.00)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PROFILE_ALREADY_EXISTS"));

        // Different userId with same passport -> 409 DUPLICATE_IDENTITY_DOCUMENT
        mockMvc.perform(post("/internal/v1/profiles")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("checkout-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(profileJson(UUID.randomUUID(), "Impostor", "4511111111", "555-666-777 88", "+79990009999", 100000.00)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DUPLICATE_IDENTITY_DOCUMENT"));

        // Missing profile PII read writes NOT_FOUND audit log in separate transaction
        mockMvc.perform(get("/internal/v1/profiles/{userId}/pii", missingUser)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("risk-scoring-service"))
                        .header("X-Access-Reason", "PDN_CHECK"))
                .andExpect(status().isNotFound());

        List<PiiAuditLogEntity> missingLogs = auditLogRepository.findByUserIdOrderByAccessedAtDesc(missingUser);
        assertThat(missingLogs).hasSize(1);
        assertThat(missingLogs.get(0).getOutcome()).isEqualTo("NOT_FOUND");
        assertThat(missingLogs.get(0).getAccessorService()).isEqualTo("risk-scoring-service");

        // Update user1 via PUT and verify batch-pii decrypts user1 + user2
        mockMvc.perform(put("/internal/v1/profiles/{userId}", user1)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("checkout-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(profileJson(user1, "Olga Orlova-Updated", "4511 111111", "222-333-444 55", "+79990001122", 165000.00)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/internal/v1/profiles/batch-pii")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("bki-gateway-service"))
                        .header("X-Access-Reason", "BATCH_218_FZ_EXPORT")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BatchPiiRequest(List.of(user1, user2, missingUser)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // Additional read on user1 so we have 2 audit entries for cursor pagination
        mockMvc.perform(get("/internal/v1/profiles/{userId}/pii", user1)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("risk-scoring-service"))
                        .header("X-Access-Reason", "MANUAL_REVIEW"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Olga Orlova-Updated"))
                .andExpect(jsonPath("$.monthlyIncome").value(165000.00));

        // Keyset cursor pagination on /audit-logs
        MvcResult page1Result = mockMvc.perform(get("/internal/v1/profiles/{userId}/audit-logs", user1)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("compliance-service"))
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andReturn();
        List<PiiAuditLogResponse> page1 = objectMapper.readValue(
                page1Result.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat(page1).hasSize(1);

        MvcResult page2Result = mockMvc.perform(get("/internal/v1/profiles/{userId}/audit-logs", user1)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("compliance-service"))
                        .param("lastAccessedAt", page1.get(0).accessedAt().toString())
                        .param("lastId", page1.get(0).id().toString())
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andReturn();
        List<PiiAuditLogResponse> page2 = objectMapper.readValue(
                page2Result.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat(page2).hasSize(1);
        assertThat(page2.get(0).id()).isNotEqualTo(page1.get(0).id());

        // Erase user1 (152-FZ) -> 204, ERASED audit log, then 404 on read
        mockMvc.perform(delete("/internal/v1/profiles/{userId}", user1)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("compliance-service"))
                        .header("X-Access-Reason", "152_FZ_RIGHT_TO_ERASURE"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/internal/v1/profiles/{userId}/pii", user1)
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, bearerFor("risk-scoring-service"))
                        .header("X-Access-Reason", "POST_ERASURE_CHECK"))
                .andExpect(status().isNotFound());

        List<PiiAuditLogEntity> user1Logs = auditLogRepository.findByUserIdOrderByAccessedAtDesc(user1);
        assertThat(user1Logs).extracting(PiiAuditLogEntity::getOutcome)
                .contains("GRANTED", "ERASED", "NOT_FOUND");
    }

    private String profileJson(UUID userId,
                               String fullName,
                               String passportNumber,
                               String snils,
                               String phone,
                               double monthlyIncome) throws Exception {
        return objectMapper.writeValueAsString(new java.util.LinkedHashMap<String, Object>() {{
            put("userId", userId);
            put("fullName", fullName);
            put("passportNumber", passportNumber);
            put("snils", snils);
            put("inn", "770123456789");
            put("phone", phone);
            put("birthDate", "1991-08-24");
            put("registrationAddress", "Moscow, Arbat 12");
            put("monthlyIncome", monthlyIncome);
        }});
    }
}
