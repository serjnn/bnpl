package com.bnpl.scoring.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.scoring.client.BkiGatewayClient;
import com.bnpl.scoring.client.CustomerProfileClient;
import com.bnpl.scoring.domain.CustomerExposureEntity;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import com.bnpl.scoring.dto.CustomerPiiDto;
import com.bnpl.scoring.dto.ScoringEvaluateRequest;
import com.bnpl.scoring.repository.CustomerExposureRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class ScoringExposureKafkaIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @Container
    static KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:3.8.0"));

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
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("spring.kafka.listener.auto-startup", () -> "true");
        registry.add("bnpl.kafka.retry.initial-interval-ms", () -> "50");
        registry.add("bnpl.kafka.retry.multiplier", () -> "2.0");
        registry.add("bnpl.kafka.retry.max-interval-ms", () -> "100");
        registry.add("bnpl.kafka.retry.max-retries", () -> "1");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private CustomerExposureRepository exposureRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private CustomerProfileClient customerProfileClient;

    @MockBean
    private BkiGatewayClient bkiGatewayClient;

    @Test
    void shouldTrackExposureFromKafkaEscalateSmallStructuringOrdersAndDlqPoisonPill() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID authEventId = UUID.randomUUID();

        // 1. Authorized 40,000 RUB order -> remaining 3 shares (30,000.00) added to exposure
        OrderAuthorizedEvent authEvent = new OrderAuthorizedEvent(
                authEventId, orderId, userId, "M-EXP-1", new BigDecimal("40000.00"),
                "RUB", "tok_exp_1", Instant.now());
        String authJson = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, authEventId, EventTypes.ORDER_AUTHORIZED, Instant.now(), "corr-exp-1", authEvent);

        kafkaTemplate.send(KafkaTopics.ORDERS_EVENTS, orderId.toString(), authJson).get(10, TimeUnit.SECONDS);
        // Replay duplicate eventId -> idempotent (must not double-count to 60,000)
        kafkaTemplate.send(KafkaTopics.ORDERS_EVENTS, orderId.toString(), authJson).get(10, TimeUnit.SECONDS);

        long deadline = System.currentTimeMillis() + 15_000;
        CustomerExposureEntity exposure = null;
        while (System.currentTimeMillis() < deadline) {
            Optional<CustomerExposureEntity> found = exposureRepository.findById(userId);
            if (found.isPresent()) {
                exposure = found.get();
                break;
            }
            Thread.sleep(150);
        }
        assertThat(exposure).isNotNull();
        assertThat(exposure.getActiveExposure()).isEqualByComparingTo("30000.00");

        // 2. Second order of only 25,000 RUB -> 30,000 + 25,000 = 55,000 >= 50,000 -> HEAVY_TRACK!
        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(Optional.of(
                new CustomerPiiDto(userId, "Structuring User", "4510112233", new BigDecimal("200000.00"))));
        when(bkiGatewayClient.fetchCreditReport(userId, "4510112233")).thenReturn(new BkiCreditReportDto(
                UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("10000.00"), 740, 1, 0, Instant.now()));

        String authHeader = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "checkout-service", List.of(BnplSecurityRoles.ROLE_INTERNAL_SERVICE),
                "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c", java.time.Clock.systemUTC());
        ScoringEvaluateRequest secondOrder = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("25000.00"), "hash_exp_2");
        mockMvc.perform(post("/v1/scoring/evaluate")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(secondOrder)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.track").value("HEAVY_TRACK"))
                .andExpect(jsonPath("$.decision").value("APPROVED"));

        // 3. Installment #2 paid (10,000.00) -> exposure drops from 30,000.00 to 20,000.00
        InstallmentPaidEvent paidEvent = new InstallmentPaidEvent(
                UUID.randomUUID(), UUID.randomUUID(), orderId, userId, UUID.randomUUID(),
                2, new BigDecimal("10000.00"), Instant.now());
        kafkaTemplate.send(KafkaTopics.CONTRACTS_EVENTS, orderId.toString(),
                        BnplKafkaEventSupport.serializeEnvelope(
                                objectMapper, paidEvent.eventId(), EventTypes.INSTALLMENT_PAID,
                                Instant.now(), "corr-exp-2", paidEvent))
                .get(10, TimeUnit.SECONDS);

        long reduceDeadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < reduceDeadline) {
            CustomerExposureEntity refreshed = exposureRepository.findById(userId).orElseThrow();
            if (refreshed.getActiveExposure().compareTo(new BigDecimal("20000.00")) == 0) {
                break;
            }
            Thread.sleep(150);
        }
        assertThat(exposureRepository.findById(userId).orElseThrow().getActiveExposure())
                .isEqualByComparingTo("20000.00");

        // 4. Poison pill routes to bnpl.dlq
        kafkaTemplate.send(KafkaTopics.ORDERS_EVENTS, "poison-scoring", "{malformed-json")
                .get(10, TimeUnit.SECONDS);

        Map<String, Object> props = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "verify-scoring-dlq",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class
        );
        try (KafkaConsumer<String, String> dlqConsumer = new KafkaConsumer<>(props)) {
            dlqConsumer.subscribe(List.of(KafkaTopics.DLQ));
            List<ConsumerRecord<String, String>> dlqRecords = new ArrayList<>();
            long dlqDeadline = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < dlqDeadline && dlqRecords.isEmpty()) {
                ConsumerRecords<String, String> polled = dlqConsumer.poll(Duration.ofMillis(250));
                polled.forEach(dlqRecords::add);
            }
            assertThat(dlqRecords).isNotEmpty();
            assertThat(dlqRecords).anySatisfy(record -> {
                assertThat(record.value()).isEqualTo("{malformed-json");
                assertThat(record.headers().lastHeader("kafka_dlt-original-topic")).isNotNull();
                assertThat(new String(record.headers().lastHeader("kafka_dlt-original-topic").value(), StandardCharsets.UTF_8))
                        .isEqualTo(KafkaTopics.ORDERS_EVENTS);
            });
        }
    }
}
