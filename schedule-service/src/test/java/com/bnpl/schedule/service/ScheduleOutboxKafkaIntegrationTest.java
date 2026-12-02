package com.bnpl.schedule.service;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.OutboxStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.OutboxMessageEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import com.bnpl.schedule.repository.OutboxMessageRepository;
import com.bnpl.schedule.repository.PaymentScheduleRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Testcontainers
class ScheduleOutboxKafkaIntegrationTest {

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
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=schedule_schema");
        registry.add("spring.datasource.username", () -> "schedule_app");
        registry.add("spring.datasource.password", () -> "ScheduleAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "schedule_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "schedule_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "schedule_schema");
        registry.add("spring.liquibase.user", () -> "schedule_migrator");
        registry.add("spring.liquibase.password", () -> "ScheduleMigratorPass2026!");
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "");
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("spring.kafka.listener.auto-startup", () -> "true");
        registry.add("bnpl.scheduling.enabled", () -> "false");
        registry.add("bnpl.kafka.retry.initial-interval-ms", () -> "50");
        registry.add("bnpl.kafka.retry.multiplier", () -> "2.0");
        registry.add("bnpl.kafka.retry.max-interval-ms", () -> "100");
        registry.add("bnpl.kafka.retry.max-retries", () -> "1");
    }

    @Autowired
    private PaymentScheduleRepository scheduleRepository;

    @Autowired
    private InstallmentRepository installmentRepository;

    @Autowired
    private OutboxMessageRepository outboxMessageRepository;

    @Autowired
    private NightlyBillingScheduler nightlyBillingScheduler;

    @Autowired
    private OutboxPublisherService outboxPublisherService;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private Clock clock;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void shouldExecuteNightlyBillingWithoutLazyExceptionPublishOutboxAndRoutePoisonPillToDlq() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID installment2Id = UUID.randomUUID();

        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, userId, new BigDecimal("100.00"),
                new BigDecimal("75.00"), "tok_sched_1", ScheduleStatus.ACTIVE, Instant.now(clock)
        );
        schedule.addInstallment(new InstallmentEntity(
                UUID.randomUUID(), 1, new BigDecimal("25.00"), LocalDate.now(clock).minusDays(14), InstallmentStatus.PAID));
        schedule.addInstallment(new InstallmentEntity(
                installment2Id, 2, new BigDecimal("25.00"), LocalDate.now(clock), InstallmentStatus.PENDING));
        scheduleRepository.saveAndFlush(schedule);

        // Execute ShedLock nightly billing job end-to-end against real Hibernate + Postgres + Redis + Kafka
        int processed = nightlyBillingScheduler.executeBillingJob();
        assertThat(processed).isEqualTo(1);

        InstallmentEntity updatedInst = installmentRepository.findById(installment2Id).orElseThrow();
        assertThat(updatedInst.getStatus()).isEqualTo(InstallmentStatus.PROCESSING);

        List<OutboxMessageEntity> commandOutbox = outboxMessageRepository.findAll();
        assertThat(commandOutbox).hasSize(1);
        assertThat(commandOutbox.get(0).getStatus()).isEqualTo(OutboxStatus.SENT);

        // Verify ProcessPaymentCommand arrived cleanly on bnpl.payments.commands
        try (KafkaConsumer<String, String> consumer = createStringConsumer("verify-sched-commands")) {
            consumer.subscribe(List.of(KafkaTopics.PAYMENTS_COMMANDS));
            List<ConsumerRecord<String, String>> cmdRecords = pollRecords(consumer, 1, 10_000);
            assertThat(cmdRecords).hasSize(1);
            ConsumerRecord<String, String> rec = cmdRecords.get(0);
            assertThat(rec.value()).startsWith("{");
            JsonNode root = objectMapper.readTree(rec.value());
            assertThat(root.get("eventType").asText()).isEqualTo(EventTypes.PROCESS_PAYMENT);
            assertThat(root.get("payload").get("installmentId").asText()).isEqualTo(installment2Id.toString());
            assertThat(new String(rec.headers().lastHeader(BnplKafkaHeaders.CE_TYPE).value(), StandardCharsets.UTF_8))
                    .isEqualTo(EventTypes.PROCESS_PAYMENT);
        }

        // Now deliver PAYMENT_SETTLED via Kafka and verify contract event outbox emission
        UUID settledEventId = UUID.randomUUID();
        PaymentSettledEvent settledEvent = new PaymentSettledEvent(
                settledEventId, UUID.randomUUID(), orderId, userId, installment2Id, 2,
                new BigDecimal("25.00"), "RUB", "tx_sched_2", Instant.now(clock)
        );
        String settledEnvelope = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, settledEventId, EventTypes.PAYMENT_SETTLED, Instant.now(clock), "corr-sched-2", settledEvent);
        kafkaTemplate.send(KafkaTopics.PAYMENTS_RESULTS, orderId.toString(), settledEnvelope).get(5, TimeUnit.SECONDS);

        long deadline = System.currentTimeMillis() + 10_000;
        while (installmentRepository.findById(installment2Id).orElseThrow().getStatus() != InstallmentStatus.PAID
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertThat(installmentRepository.findById(installment2Id).orElseThrow().getStatus())
                .isEqualTo(InstallmentStatus.PAID);

        outboxPublisherService.publishPendingMessages();
        try (KafkaConsumer<String, String> contractConsumer = createStringConsumer("verify-sched-contracts")) {
            contractConsumer.subscribe(List.of(KafkaTopics.CONTRACTS_EVENTS));
            List<ConsumerRecord<String, String>> contractRecords = pollRecords(contractConsumer, 1, 10_000);
            assertThat(contractRecords).hasSize(1);
            JsonNode root = objectMapper.readTree(contractRecords.get(0).value());
            assertThat(root.get("eventType").asText()).isEqualTo(EventTypes.INSTALLMENT_PAID);
        }

        // Finally verify poison pill on orders.events routes to bnpl.dlq instead of being swallowed
        String poison = "{\"broken\":\"no_event_type\"}";
        kafkaTemplate.send(KafkaTopics.ORDERS_EVENTS, "poison-sched-1", poison).get(5, TimeUnit.SECONDS);

        try (KafkaConsumer<String, String> dlqConsumer = createStringConsumer("verify-sched-dlq")) {
            dlqConsumer.subscribe(List.of(KafkaTopics.DLQ));
            List<ConsumerRecord<String, String>> dlqRecords = pollRecords(dlqConsumer, 1, 15_000);
            assertThat(dlqRecords).hasSize(1);
            assertThat(dlqRecords.get(0).value()).isEqualTo(poison);
            assertThat(new String(dlqRecords.get(0).headers().lastHeader("kafka_dlt-original-topic").value(), StandardCharsets.UTF_8))
                    .isEqualTo(KafkaTopics.ORDERS_EVENTS);
        }

        // Verify billing trigger requires service/admin JWT, then returns 202 Accepted when authorized
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
        mockMvc.perform(post("/v1/schedules/billing/run")).andExpect(status().isUnauthorized());

        String adminBearer = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "ops-scheduler", List.of(BnplSecurityRoles.ROLE_ADMIN),
                "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c", Clock.systemUTC());
        mockMvc.perform(post("/v1/schedules/billing/run")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, adminBearer))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    private KafkaConsumer<String, String> createStringConsumer(String groupId) {
        return new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, groupId,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()
        ));
    }

    private List<ConsumerRecord<String, String>> pollRecords(KafkaConsumer<String, String> consumer,
                                                             int expectedCount,
                                                             long timeoutMs) {
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (records.size() < expectedCount && System.currentTimeMillis() < deadline) {
            ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(200));
            polled.forEach(records::add);
        }
        return records;
    }
}
