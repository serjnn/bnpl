package com.bnpl.notification.controller;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.security.BnplSecurityRoles;
import com.bnpl.common.security.BnplServiceTokenCodec;
import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.domain.NotificationEntity;
import com.bnpl.notification.domain.NotificationStatus;
import com.bnpl.notification.dto.NotificationResponse;
import com.bnpl.notification.dto.SendNotificationRequest;
import com.bnpl.notification.listener.NotificationEventListener;
import com.bnpl.notification.repository.NotificationRepository;
import com.bnpl.notification.service.MockNotificationGateway;
import com.bnpl.notification.service.NotificationRetryJob;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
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
        registry.add("bnpl.scheduling.enabled", () -> "false");
        registry.add("bnpl.notification.max-retries", () -> "3");
        registry.add("bnpl.notification.retry-base-seconds", () -> "1");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private NotificationEventListener listener;

    @Autowired
    private NotificationRepository notificationRepository;

    @Autowired
    private NotificationRetryJob retryJob;

    @Autowired
    private ObjectMapper objectMapper;

    @SpyBean
    private MockNotificationGateway notificationGateway;

    @Test
    void shouldConsumeDomainEventsIdempotentlyPaginateWithKeysetCursorAndRetryDuePendingRows() throws Exception {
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
        PaymentSettledEvent settledEvent = new PaymentSettledEvent(
                UUID.randomUUID(), UUID.randomUUID(), orderId, userId, UUID.randomUUID(),
                1, new BigDecimal("25.00"), "RUB", "ext-pay-1", Instant.now());

        String closedJson = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, closedEvent.eventId(), EventTypes.CONTRACT_CLOSED, Instant.now(), "corr-n-3", closedEvent);

        listener.onOrderAuthorized(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, authEvent.eventId(), EventTypes.ORDER_AUTHORIZED, Instant.now(), "corr-n-1", authEvent));
        listener.onContractEvent(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, overdueEvent.eventId(), EventTypes.INSTALLMENT_OVERDUE, Instant.now(), "corr-n-2", overdueEvent));
        listener.onContractEvent(closedJson);
        // Replay duplicate CONTRACT_CLOSED event -> must be deduplicated
        listener.onContractEvent(closedJson);
        listener.onPaymentResult(BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, settledEvent.eventId(), EventTypes.PAYMENT_SETTLED, Instant.now(), "corr-n-4", settledEvent));

        verify(notificationGateway, times(1))
                .dispatch(userId, NotificationChannel.PUSH, "ORDER_AUTHORIZED_WELCOME");
        verify(notificationGateway, times(1))
                .dispatch(userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
        verify(notificationGateway, times(1))
                .dispatch(userId, NotificationChannel.PUSH, "CONTRACT_CLOSED_THANKS");
        verify(notificationGateway, times(1))
                .dispatch(userId, NotificationChannel.PUSH, "PAYMENT_SETTLED_RECEIPT");

        // Keyset cursor pagination across 4 user notifications
        MvcResult page1Res = mockMvc.perform(get("/v1/notifications/user/{userId}", userId)
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andReturn();
        List<NotificationResponse> page1 = objectMapper.readValue(
                page1Res.getResponse().getContentAsString(), new TypeReference<>() {});

        NotificationResponse cursor = page1.get(1);
        MvcResult page2Res = mockMvc.perform(get("/v1/notifications/user/{userId}", userId)
                        .param("lastCreatedAt", cursor.createdAt().toString())
                        .param("lastId", cursor.id().toString())
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andReturn();
        List<NotificationResponse> page2 = objectMapper.readValue(
                page2Res.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat(page2).extracting(NotificationResponse::id)
                .doesNotContain(page1.get(0).id(), page1.get(1).id());

        // Simulate crash leaving a due PENDING notification row and verify SKIP LOCKED retry job dispatches it
        UUID retryUserId = UUID.randomUUID();
        NotificationEntity crashPending = notificationRepository.saveAndFlush(new NotificationEntity(
                UUID.randomUUID(), UUID.randomUUID(), retryUserId,
                NotificationChannel.SMS, "RETRY_TEMPLATE", NotificationStatus.PENDING,
                Instant.now().minusSeconds(10)
        ));

        doThrow(new IllegalStateException("Gateway 503"))
                .when(notificationGateway)
                .dispatch(retryUserId, NotificationChannel.SMS, "RETRY_TEMPLATE");
        int retriedFirst = retryJob.retryPendingAndFailedNotifications();
        assertThat(retriedFirst).isEqualTo(1);

        NotificationEntity afterFirstFail = notificationRepository.findById(crashPending.getId()).orElseThrow();
        assertThat(afterFirstFail.getStatus()).isEqualTo(NotificationStatus.RETRYING);
        assertThat(afterFirstFail.getRetryCount()).isEqualTo(1);

        Thread.sleep(1100L);
        doReturn(true).when(notificationGateway)
                .dispatch(retryUserId, NotificationChannel.SMS, "RETRY_TEMPLATE");
        int retriedSecond = retryJob.retryPendingAndFailedNotifications();
        assertThat(retriedSecond).isEqualTo(1);

        NotificationEntity afterRecovery = notificationRepository.findById(crashPending.getId()).orElseThrow();
        assertThat(afterRecovery.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(afterRecovery.getLastError()).isNull();

        // Prometheus & POST /send service-auth enforcement
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());

        SendNotificationRequest sendReq = new SendNotificationRequest(
                UUID.randomUUID(), userId, NotificationChannel.SMS, "DIRECT_ADMIN_ALERT");
        mockMvc.perform(post("/v1/notifications/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sendReq)))
                .andExpect(status().isUnauthorized());

        String serviceBearer = BnplSecurityRoles.BEARER_PREFIX + BnplServiceTokenCodec.issueToken(
                "ops-notification-cli", List.of(BnplSecurityRoles.ROLE_ADMIN),
                "bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c", java.time.Clock.systemUTC());
        mockMvc.perform(post("/v1/notifications/send")
                        .header(BnplSecurityRoles.AUTHORIZATION_HEADER, serviceBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sendReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SENT"));
    }
}
