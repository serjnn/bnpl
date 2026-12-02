package com.bnpl.checkout.repository;

import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.checkout.domain.OutboxMessageEntity;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.OrderStatus;
import com.bnpl.common.enums.OutboxStatus;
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
class CheckoutServiceIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=checkout_schema");
        registry.add("spring.datasource.username", () -> "checkout_app");
        registry.add("spring.datasource.password", () -> "CheckoutAppPass2026!");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "checkout_schema");
        registry.add("spring.jpa.properties.hibernate.generate_statistics", () -> "true");
        registry.add("spring.liquibase.enabled", () -> "true");
        registry.add("spring.liquibase.default-schema", () -> "checkout_schema");
        registry.add("spring.liquibase.liquibase-schema", () -> "checkout_schema");
        registry.add("spring.liquibase.user", () -> "checkout_migrator");
        registry.add("spring.liquibase.password", () -> "CheckoutMigratorPass2026!");
    }

    @Autowired
    private BnplOrderRepository orderRepository;

    @Autowired
    private OutboxMessageRepository outboxMessageRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    void shouldInsertOrderAndJsonbOutboxWithZeroExtraSelectsViaPersistable() {
        Statistics stats = entityManager.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getStatistics();
        stats.clear();

        UUID orderId = UUID.randomUUID();
        BnplOrderEntity order = new BnplOrderEntity(
                orderId,
                "m-pg-" + orderId,
                UUID.randomUUID(),
                new BigDecimal("100.00"),
                OrderStatus.PAYMENT_PROCESSING,
                Instant.parse("2026-12-01T12:00:00Z")
        );
        OutboxMessageEntity outbox = new OutboxMessageEntity(
                UUID.randomUUID(),
                "BnplOrder",
                orderId,
                KafkaTopics.ORDERS_EVENTS,
                EventTypes.ORDER_AUTHORIZED,
                orderId.toString(),
                "{\"eventType\":\"ORDER_AUTHORIZED\",\"payload\":{\"ok\":true}}",
                "{\"ce_type\":\"ORDER_AUTHORIZED\"}",
                OutboxStatus.PENDING,
                Instant.parse("2026-12-01T12:00:00Z")
        );

        orderRepository.save(order);
        outboxMessageRepository.save(outbox);
        entityManager.flush();

        assertThat(stats.getEntityInsertCount()).isEqualTo(2);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
    }
}
