package com.bnpl.payment.repository;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.OutboxStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.payment.domain.OutboxMessageEntity;
import com.bnpl.payment.domain.PaymentIntentEntity;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class PaymentServiceIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=payment_schema");
        registry.add("spring.datasource.username", () -> "payment_app");
        registry.add("spring.datasource.password", () -> "PaymentAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "payment_schema");
        registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> "true");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "payment_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "payment_schema");
        registry.add("spring.liquibase.user", () -> "payment_migrator");
        registry.add("spring.liquibase.password", () -> "PaymentMigratorPass2026!");
    }

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private OutboxMessageRepository outboxMessageRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    void shouldInsertPaymentIntentAndOutboxWithZeroExtraSelectsViaPersistable() {
        Statistics stats = entityManager.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getStatistics();
        stats.clear();

        UUID intentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        PaymentIntentEntity intent = new PaymentIntentEntity(
                intentId,
                "idemp-pg-" + intentId,
                orderId,
                userId,
                null,
                1,
                new BigDecimal("25.00"),
                "RUB",
                "411122******4444",
                "tok_pg_test",
                "hash_pg_test",
                PaymentStatus.PROCESSING,
                Instant.parse("2026-12-01T12:00:00Z")
        );
        OutboxMessageEntity outbox = new OutboxMessageEntity(
                UUID.randomUUID(),
                "PaymentIntent",
                intentId,
                KafkaTopics.PAYMENTS_RESULTS,
                EventTypes.PAYMENT_SETTLED,
                orderId.toString(),
                "{\"eventType\":\"PAYMENT_SETTLED\",\"payload\":{\"ok\":true}}",
                "{\"ce_type\":\"PAYMENT_SETTLED\"}",
                OutboxStatus.PENDING,
                Instant.parse("2026-12-01T12:00:00Z")
        );

        paymentIntentRepository.save(intent);
        outboxMessageRepository.save(outbox);
        entityManager.flush();

        // Only 2 INSERT statements; zero pre-INSERT SELECT statements
        assertThat(stats.getEntityInsertCount()).isEqualTo(2);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
    }
}
