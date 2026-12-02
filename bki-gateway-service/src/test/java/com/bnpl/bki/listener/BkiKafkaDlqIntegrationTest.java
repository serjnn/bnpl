package com.bnpl.bki.listener;

import com.bnpl.bki.domain.BkiEventType;
import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.repository.BkiExportQueueRepository;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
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
class BkiKafkaDlqIntegrationTest {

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
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("spring.kafka.listener.auto-startup", () -> "true");
        registry.add("spring.task.scheduling.enabled", () -> "false");
        registry.add("bnpl.scheduling.enabled", () -> "false");
        registry.add("bnpl.kafka.retry.initial-interval-ms", () -> "50");
        registry.add("bnpl.kafka.retry.multiplier", () -> "2.0");
        registry.add("bnpl.kafka.retry.max-interval-ms", () -> "100");
        registry.add("bnpl.kafka.retry.max-retries", () -> "1");
    }

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private BkiExportQueueRepository queueRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private LockProvider lockProvider;

    @Test
    void shouldEnqueueContractEventFromKafkaAndRoutePoisonPillToDlq() throws Exception {
        UUID contractId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        InstallmentPaidEvent paidEvent = new InstallmentPaidEvent(
                eventId, contractId, orderId, userId, UUID.randomUUID(), 2, new BigDecimal("25.00"), Instant.now());

        kafkaTemplate.send(KafkaTopics.CONTRACTS_EVENTS, orderId.toString(),
                BnplKafkaEventSupport.serializeEnvelope(
                        objectMapper, eventId, EventTypes.INSTALLMENT_PAID, Instant.now(), "corr-bki-k1", paidEvent))
                .get(5, TimeUnit.SECONDS);

        long deadline = System.currentTimeMillis() + 12_000;
        List<BkiExportQueueEntity> queued = List.of();
        while (queued.isEmpty() && System.currentTimeMillis() < deadline) {
            queued = queueRepository.findAllByOrderByCreatedAtDesc();
            if (queued.isEmpty()) {
                Thread.sleep(150);
            }
        }
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).getEventType()).isEqualTo(BkiEventType.INSTALLMENT_PAID);

        String poison = "{\"invalid\":\"bki_poison\"}";
        kafkaTemplate.send(KafkaTopics.CONTRACTS_EVENTS, "poison-bki-1", poison).get(5, TimeUnit.SECONDS);

        try (KafkaConsumer<String, String> dlqConsumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "verify-bki-dlq",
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
                    .isEqualTo(KafkaTopics.CONTRACTS_EVENTS);
        }
    }
}
