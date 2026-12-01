package com.bnpl.notification.listener;

import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.dto.SendNotificationRequest;
import com.bnpl.notification.service.NotificationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
public class NotificationEventListener {

    private static final Logger log = LoggerFactory.getLogger(NotificationEventListener.class);

    private final NotificationService notificationService;
    private final ObjectMapper objectMapper;

    public NotificationEventListener(NotificationService notificationService, ObjectMapper objectMapper) {
        this.notificationService = notificationService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = KafkaTopics.ORDERS_EVENTS, groupId = "notification-orders-group")
    public void onOrderAuthorized(String messagePayload) {
        try {
            OrderAuthorizedEvent event = objectMapper.readValue(messagePayload, OrderAuthorizedEvent.class);
            UUID eventId = UUID.nameUUIDFromBytes(
                    ("NOTIF_ORDER_AUTHORIZED:" + event.orderId()).getBytes(StandardCharsets.UTF_8));
            notificationService.sendIdempotently(
                    eventId, event.userId(), NotificationChannel.PUSH, "ORDER_AUTHORIZED_WELCOME");
        } catch (Exception e) {
            log.error("Failed to process ORDER_AUTHORIZED notification: {}", e.getMessage(), e);
        }
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_RESULTS, groupId = "notification-payments-group")
    public void onPaymentResult(String messagePayload) {
        try {
            JsonNode root = objectMapper.readTree(messagePayload);
            if (!root.has("settledAt") && !(root.has("externalTxId") && !root.get("externalTxId").isNull() && !root.has("failureReason"))) {
                return;
            }
            PaymentSettledEvent event = objectMapper.readValue(messagePayload, PaymentSettledEvent.class);
            UUID eventId = UUID.nameUUIDFromBytes(
                    ("NOTIF_PAYMENT_SETTLED:" + event.paymentIntentId()).getBytes(StandardCharsets.UTF_8));
            notificationService.sendIdempotently(
                    eventId, event.orderId(), NotificationChannel.PUSH, "PAYMENT_SETTLED_RECEIPT");
        } catch (Exception e) {
            log.error("Failed to process PAYMENT_SETTLED notification: {}", e.getMessage(), e);
        }
    }

    @KafkaListener(topics = KafkaTopics.CONTRACTS_EVENTS, groupId = "notification-contracts-group")
    public void onContractEvent(String messagePayload) {
        try {
            JsonNode root = objectMapper.readTree(messagePayload);
            if (root.has("closedAt")) {
                ContractClosedEvent event = objectMapper.readValue(messagePayload, ContractClosedEvent.class);
                notificationService.sendIdempotently(
                        event.eventId(), event.userId(), NotificationChannel.PUSH, "CONTRACT_CLOSED_THANKS");
            } else if (root.has("overdueAmount")) {
                InstallmentOverdueEvent event = objectMapper.readValue(messagePayload, InstallmentOverdueEvent.class);
                notificationService.sendIdempotently(
                        event.eventId(), event.userId(), NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
            } else if (root.has("paidAt")) {
                InstallmentPaidEvent event = objectMapper.readValue(messagePayload, InstallmentPaidEvent.class);
                notificationService.sendIdempotently(
                        event.eventId(), event.userId(), NotificationChannel.PUSH, "INSTALLMENT_PAID_CONFIRMATION");
            }
        } catch (Exception e) {
            log.error("Failed to process contract notification: {}", e.getMessage(), e);
        }
    }

    @KafkaListener(topics = KafkaTopics.NOTIFICATIONS_COMMANDS, groupId = "notification-commands-group")
    public void onNotificationCommand(String messagePayload) {
        try {
            SendNotificationRequest cmd = objectMapper.readValue(messagePayload, SendNotificationRequest.class);
            notificationService.sendIdempotently(cmd.eventId(), cmd.userId(), cmd.channel(), cmd.template());
        } catch (Exception e) {
            log.error("Failed to process direct notification command: {}", e.getMessage(), e);
        }
    }
}
