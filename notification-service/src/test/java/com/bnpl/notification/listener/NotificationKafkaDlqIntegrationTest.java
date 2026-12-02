package com.bnpl.notification.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.notification.dto.NotificationResponse;
import com.bnpl.notification.service.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
class NotificationKafkaDlqIntegrationTest {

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
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=notification_schema");
        registry.add("spring.datasource.username", () -> "notification_app");
        registry.add("spring.datasource.password", () -> "NotificationAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "notification_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "notification_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "notification_schema");
        registry.add("spring.liquibase.user", () -> "notification_migrator");
        registry.add("spring.liquibase.password", () -> "NotificationMigratorPass2026!");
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
    private NotificationService notificationService;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void shouldStorePaymentReceiptUnderUserIdAndRoutePoisonPillToDlq() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        PaymentSettledEvent settledEvent = new PaymentSettledEvent(
                eventId, UUID.randomUUID(), orderId, userId, null, 1,
                new BigDecimal("25.00"), "RUB", "tx_notif_1", Instant.now());

        kafkaTemplate.send(KafkaTopics.PAYMENTS_RESULTS, orderId.toString(),
                BnplKafkaEventSupport.serializeEnvelope(
                        objectMapper, eventId, EventTypes.PAYMENT_SETTLED, Instant.now(), "corr-n-k1", settledEvent))
                .get(5, TimeUnit.SECONDS);

        long deadline = System.currentTimeMillis() + 12_000;
        List<NotificationResponse> notifications = List.of();
        while (notifications.isEmpty() && System.currentTimeMillis() < deadline) {
            notifications = notificationService.getNotificationsForUser(userId);
            if (notifications.isEmpty()) {
                Thread.sleep(150);
            }
        }
        assertThat(notifications).hasSize(1);
        assertThat(notifications.get(0).template()).isEqualTo("PAYMENT_SETTLED_RECEIPT");
        assertThat(notificationService.getNotificationsForUser(orderId)).isEmpty();

        String poison = "{\"bad\":\"notification_poison\"}";
        kafkaTemplate.send(KafkaTopics.PAYMENTS_RESULTS, "poison-notif-1", poison).get(5, TimeUnit.SECONDS);

        try (KafkaConsumer<String, String> dlqConsumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "verify-notif-dlq",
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
                    .isEqualTo(KafkaTopics.PAYMENTS_RESULTS);
        }
    }
}
