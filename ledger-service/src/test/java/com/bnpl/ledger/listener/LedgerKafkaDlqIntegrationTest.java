package com.bnpl.ledger.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.ledger.dto.JournalEntryResponse;
import com.bnpl.ledger.service.DoubleEntryLedgerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.javacrumbs.shedlock.core.LockProvider;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers
class LedgerKafkaDlqIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @Container
    static KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:3.8.0"));

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=ledger_schema");
        registry.add("spring.datasource.username", () -> "ledger_app");
        registry.add("spring.datasource.password", () -> "LedgerAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "ledger_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "ledger_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "ledger_schema");
        registry.add("spring.liquibase.user", () -> "ledger_migrator");
        registry.add("spring.liquibase.password", () -> "LedgerMigratorPass2026!");
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("spring.kafka.listener.auto-startup", () -> "true");
        registry.add("spring.task.scheduling.enabled", () -> "false");
        registry.add("bnpl.kafka.retry.initial-interval-ms", () -> "50");
        registry.add("bnpl.kafka.retry.multiplier", () -> "2.0");
        registry.add("bnpl.kafka.retry.max-interval-ms", () -> "100");
        registry.add("bnpl.kafka.retry.max-retries", () -> "1");
    }

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private DoubleEntryLedgerService ledgerService;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private LockProvider lockProvider;

    @Test
    void shouldConsumeEnvelopesAndRoutePoisonPillToDlq() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID authEventId = UUID.randomUUID();
        UUID settledEventId = UUID.randomUUID();

        OrderAuthorizedEvent authEvent = new OrderAuthorizedEvent(
                authEventId, orderId, userId, "M-LEDGER-KAFKA", new BigDecimal("100.00"), "RUB", "tok_l1", Instant.now());
        PaymentSettledEvent settledEvent = new PaymentSettledEvent(
                settledEventId, UUID.randomUUID(), orderId, userId, null, 1,
                new BigDecimal("25.00"), "RUB", "tx_l1", Instant.now());

        kafkaTemplate.send(KafkaTopics.ORDERS_EVENTS, orderId.toString(),
                BnplKafkaEventSupport.serializeEnvelope(
                        objectMapper, authEventId, EventTypes.ORDER_AUTHORIZED, Instant.now(), "corr-l-1", authEvent))
                .get(5, TimeUnit.SECONDS);

        kafkaTemplate.send(KafkaTopics.PAYMENTS_RESULTS, orderId.toString(),
                BnplKafkaEventSupport.serializeEnvelope(
                        objectMapper, settledEventId, EventTypes.PAYMENT_SETTLED, Instant.now(), "corr-l-2", settledEvent))
                .get(5, TimeUnit.SECONDS);

        long deadline = System.currentTimeMillis() + 12_000;
        List<JournalEntryResponse> entries = List.of();
        while (entries.size() < 2 && System.currentTimeMillis() < deadline) {
            entries = ledgerService.getEntriesByReferenceId(orderId);
            if (entries.size() < 2) {
                Thread.sleep(150);
            }
        }
        assertThat(entries).hasSize(2);

        String poison = "{\"bad\":\"missing_type\"}";
        kafkaTemplate.send(KafkaTopics.ORDERS_EVENTS, "poison-ledger-1", poison).get(5, TimeUnit.SECONDS);

        try (KafkaConsumer<String, String> dlqConsumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "verify-ledger-dlq",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()
        ))) {
            dlqConsumer.subscribe(List.of(KafkaTopics.DLQ));
            List<ConsumerRecord<String, String>> dlqRecords = new ArrayList<>();
            long dlqDeadline = System.currentTimeMillis() + 15_000;
            while (dlqRecords.isEmpty() && System.currentTimeMillis() < dlqDeadline) {
                ConsumerRecords<String, String> polled = dlqConsumer.poll(Duration.ofMillis(200));
                polled.forEach(dlqRecords::add);
            }
            assertThat(dlqRecords).hasSize(1);
            assertThat(dlqRecords.get(0).value()).isEqualTo(poison);
            assertThat(new String(dlqRecords.get(0).headers().lastHeader("kafka_dlt-original-topic").value(), StandardCharsets.UTF_8))
                    .isEqualTo(KafkaTopics.ORDERS_EVENTS);
        }
    }
}
