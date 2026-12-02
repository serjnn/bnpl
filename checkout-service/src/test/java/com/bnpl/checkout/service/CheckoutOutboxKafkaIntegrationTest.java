package com.bnpl.checkout.service;

import com.bnpl.checkout.client.PaymentServiceClient;
import com.bnpl.checkout.domain.OutboxMessageEntity;
import com.bnpl.checkout.dto.CheckoutRequest;
import com.bnpl.checkout.repository.OutboxMessageRepository;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.OutboxStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.outbox.OutboxClaimedMessage;
import com.bnpl.common.web.CorrelationConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers
class CheckoutOutboxKafkaIntegrationTest {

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
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=checkout_schema");
        registry.add("spring.datasource.username", () -> "checkout_app");
        registry.add("spring.datasource.password", () -> "CheckoutAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "checkout_schema");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "checkout_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "checkout_schema");
        registry.add("spring.liquibase.user", () -> "checkout_migrator");
        registry.add("spring.liquibase.password", () -> "CheckoutMigratorPass2026!");
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("spring.task.scheduling.enabled", () -> "false");
    }

    @Autowired
    private CheckoutTransactionService checkoutTransactionService;

    @Autowired
    private OutboxTransactionService outboxTransactionService;

    @Autowired
    private OutboxPublisherService outboxPublisherService;

    @Autowired
    private OutboxMessageRepository outboxMessageRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void shouldClaimOutboxViaSkipLockedAcrossConcurrentPodsAndPublishCleanJsonToKafka() throws Exception {
        UUID orderId1 = UUID.randomUUID();
        UUID orderId2 = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        MDC.put(CorrelationConstants.CORRELATION_ID_MDC_KEY, "corr-checkout-kafka-1");
        try {
            checkoutTransactionService.createInitialOrder(
                    orderId1, new CheckoutRequest(userId, "m-kafka-1", new BigDecimal("100.00"), "4111222233334444"));
            checkoutTransactionService.finalizeOrder(
                    orderId1, new PaymentServiceClient.PaymentResult(
                            UUID.randomUUID(), orderId1, PaymentStatus.SUCCEEDED, "tx_1", "tok_1", "411122******4444", Instant.now()));

            checkoutTransactionService.createInitialOrder(
                    orderId2, new CheckoutRequest(userId, "m-kafka-2", new BigDecimal("200.00"), "4111222233334444"));
            checkoutTransactionService.finalizeOrder(
                    orderId2, new PaymentServiceClient.PaymentResult(
                            UUID.randomUUID(), orderId2, PaymentStatus.SUCCEEDED, "tx_2", "tok_2", "411122******4444", Instant.now()));
        } finally {
            MDC.clear();
        }

        // Verify two concurrent claim transactions holding row locks never pick the same outbox row
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch claimedLatch = new CountDownLatch(2);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        Instant now = Instant.now();

        Callable<List<OutboxClaimedMessage>> podClaim = () -> txTemplate.execute(status -> {
            List<OutboxClaimedMessage> claimed = outboxTransactionService.claimBatch(1, now, now.minusSeconds(120));
            claimedLatch.countDown();
            try {
                releaseLatch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return claimed;
        });

        Future<List<OutboxClaimedMessage>> f1 = executor.submit(podClaim);
        Future<List<OutboxClaimedMessage>> f2 = executor.submit(podClaim);
        assertThat(claimedLatch.await(5, TimeUnit.SECONDS)).isTrue();
        releaseLatch.countDown();

        List<OutboxClaimedMessage> claimed1 = f1.get(5, TimeUnit.SECONDS);
        List<OutboxClaimedMessage> claimed2 = f2.get(5, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertThat(claimed1).hasSize(1);
        assertThat(claimed2).hasSize(1);
        assertThat(claimed1.get(0).id()).isNotEqualTo(claimed2.get(0).id());

        // Reset both back to PENDING so OutboxPublisherService publishes them cleanly to Kafka
        for (OutboxClaimedMessage msg : List.of(claimed1.get(0), claimed2.get(0))) {
            outboxTransactionService.markRetryOrFailed(msg.id(), 0, now.minusSeconds(1), null, false);
        }

        outboxPublisherService.publishPendingMessages();

        List<OutboxMessageEntity> allMessages = outboxMessageRepository.findAll();
        assertThat(allMessages).hasSize(2);
        assertThat(allMessages).allMatch(m -> m.getStatus() == OutboxStatus.SENT && m.getPublishedAt() != null);

        // Consume raw String records from Kafka and verify zero double-escaping + CloudEvents headers
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "verify-checkout-outbox",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()
        ))) {
            consumer.subscribe(List.of(KafkaTopics.ORDERS_EVENTS));
            List<ConsumerRecord<String, String>> records = new ArrayList<>();
            long deadline = System.currentTimeMillis() + 10_000;
            while (records.size() < 2 && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(250));
                polled.forEach(records::add);
            }
            assertThat(records).hasSize(2);
            for (ConsumerRecord<String, String> rec : records) {
                assertThat(rec.value()).startsWith("{");
                JsonNode root = objectMapper.readTree(rec.value());
                assertThat(root.get("eventType").asText()).isEqualTo(EventTypes.ORDER_AUTHORIZED);
                assertThat(root.get("payload").get("merchantOrderId").asText()).startsWith("m-kafka-");
                assertThat(new String(rec.headers().lastHeader(BnplKafkaHeaders.CE_TYPE).value(), StandardCharsets.UTF_8))
                        .isEqualTo(EventTypes.ORDER_AUTHORIZED);
                assertThat(new String(rec.headers().lastHeader(CorrelationConstants.CORRELATION_ID_HEADER).value(), StandardCharsets.UTF_8))
                        .isEqualTo("corr-checkout-kafka-1");
            }
        }
    }
}
