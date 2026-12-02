package com.bnpl.pii.controller;

import com.bnpl.pii.domain.CustomerProfileEntity;
import com.bnpl.pii.domain.PiiAuditLogEntity;
import com.bnpl.pii.repository.CustomerProfileRepository;
import com.bnpl.pii.repository.PiiAuditLogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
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

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CustomerProfileRepository profileRepository;

    @Autowired
    private PiiAuditLogRepository auditLogRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void shouldStoreEncryptedPiiLookupViaBlindIndexAndAuditDecryption() throws Exception {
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

        // 1. Create encrypted profile
        mockMvc.perform(post("/internal/v1/profiles")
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

        // 2. O(1) Blind Index lookup without decryption must NOT create an audit log
        mockMvc.perform(get("/internal/v1/profiles/lookup")
                        .param("passport", "4510654321"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.phoneMasked").value("+7999***4567"));

        assertThat(auditLogRepository.findByUserIdOrderByAccessedAtDesc(userId)).isEmpty();

        // 3. Decryption request without X-Caller-Service header must be rejected
        mockMvc.perform(get("/internal/v1/profiles/{userId}/pii", userId))
                .andExpect(status().isBadRequest());

        // 4. Authorized PII decryption writes mandatory 152-FZ audit log
        mockMvc.perform(get("/internal/v1/profiles/{userId}/pii", userId)
                        .header("X-Caller-Service", "bki-gateway-service")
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
    }
}
