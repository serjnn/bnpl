package com.bnpl.notification.controller;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.listener.NotificationEventListener;
import com.bnpl.notification.service.MockNotificationGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class NotificationIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("bnpl_test_db")
            .withUsername("bnpl_test")
            .withPassword("bnpl_test_pass")
            .withInitScript("init-test.sql");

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
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private NotificationEventListener listener;

    @Autowired
    private ObjectMapper objectMapper;

    @SpyBean
    private MockNotificationGateway notificationGateway;

    @Test
    void shouldConsumeDomainEventsIdempotentlyAndDeduplicateKafkaReplays() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID contractId = UUID.randomUUID();

        OrderAuthorizedEvent authEvent = new OrderAuthorizedEvent(
                UUID.randomUUID(), orderId, userId, "ORD-NOTIF-1", new BigDecimal("100.00"), "RUB", "tok_123", Instant.now());
        InstallmentOverdueEvent overdueEvent = new InstallmentOverdueEvent(
                UUID.randomUUID(), contractId, orderId, userId, UUID.randomUUID(), 2,
                new BigDecimal("25.00"), "INSUFFICIENT_FUNDS", Instant.now());
        ContractClosedEvent closedEvent = new ContractClosedEvent(
                UUID.randomUUID(), contractId, orderId, userId, new BigDecimal("100.00"), Instant.now());

        String closedJson = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, closedEvent.eventId(), EventTypes.CONTRACT_CLOSED, Instant.now(), "corr-n-3", closedEvent);

        listener.onOrderAuthorized(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, authEvent.eventId(), EventTypes.ORDER_AUTHORIZED, Instant.now(), "corr-n-1", authEvent));
        listener.onContractEvent(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, overdueEvent.eventId(), EventTypes.INSTALLMENT_OVERDUE, Instant.now(), "corr-n-2", overdueEvent));
        listener.onContractEvent(closedJson);
        // Replay duplicate CONTRACT_CLOSED event -> must be deduplicated
        listener.onContractEvent(closedJson);

        verify(notificationGateway, times(1))
                .dispatch(userId, NotificationChannel.PUSH, "ORDER_AUTHORIZED_WELCOME");
        verify(notificationGateway, times(1))
                .dispatch(userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
        verify(notificationGateway, times(1))
                .dispatch(userId, NotificationChannel.PUSH, "CONTRACT_CLOSED_THANKS");

        mockMvc.perform(get("/v1/notifications/user/{userId}", userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)));
    }
}
