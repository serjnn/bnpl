package com.bnpl.notification.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.dto.SendNotificationRequest;
import com.bnpl.notification.service.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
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

    public void onOrderAuthorized(String messagePayload) {
        onOrderAuthorized(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.ORDERS_EVENTS, groupId = "notification-orders-group")
    public void onOrderAuthorized(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        if (!EventTypes.ORDER_AUTHORIZED.equals(eventType)) {
            throw new IllegalArgumentException("Unsupported eventType on orders.events: " + eventType);
        }

        BnplKafkaEventSupport.ParsedEvent<OrderAuthorizedEvent> parsed =
                BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, OrderAuthorizedEvent.class);

        BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
            OrderAuthorizedEvent event = parsed.payload();
            UUID eventId = resolveId(parsed.eventId(), event.eventId(),
                    "NOTIF_ORDER_AUTHORIZED:" + event.orderId());
            log.info("Dispatching ORDER_AUTHORIZED notification {} for user {}", eventId, event.userId());
            notificationService.sendIdempotently(
                    eventId, event.userId(), NotificationChannel.PUSH, "ORDER_AUTHORIZED_WELCOME");
        });
    }

    public void onPaymentResult(String messagePayload) {
        onPaymentResult(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_RESULTS, groupId = "notification-payments-group")
    public void onPaymentResult(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        if (EventTypes.PAYMENT_FAILED.equals(eventType)) {
            log.debug("Ignoring PAYMENT_FAILED event in notification-service");
            return;
        }
        if (!EventTypes.PAYMENT_SETTLED.equals(eventType)) {
            throw new IllegalArgumentException("Unsupported eventType on payments.results: " + eventType);
        }

        BnplKafkaEventSupport.ParsedEvent<PaymentSettledEvent> parsed =
                BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, PaymentSettledEvent.class);

        BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
            PaymentSettledEvent event = parsed.payload();
            if (event.userId() == null) {
                throw new IllegalArgumentException("PaymentSettledEvent missing required userId");
            }
            UUID eventId = resolveId(parsed.eventId(), event.eventId(),
                    "NOTIF_PAYMENT_SETTLED:" + event.paymentIntentId());
            log.info("Dispatching PAYMENT_SETTLED notification {} for user {}", eventId, event.userId());
            notificationService.sendIdempotently(
                    eventId, event.userId(), NotificationChannel.PUSH, "PAYMENT_SETTLED_RECEIPT");
        });
    }

    public void onContractEvent(String messagePayload) {
        onContractEvent(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.CONTRACTS_EVENTS, groupId = "notification-contracts-group")
    public void onContractEvent(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);

        switch (eventType) {
            case EventTypes.CONTRACT_CLOSED -> {
                BnplKafkaEventSupport.ParsedEvent<ContractClosedEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, ContractClosedEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    ContractClosedEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    notificationService.sendIdempotently(
                            eventId, event.userId(), NotificationChannel.PUSH, "CONTRACT_CLOSED_THANKS");
                });
            }
            case EventTypes.INSTALLMENT_OVERDUE -> {
                BnplKafkaEventSupport.ParsedEvent<InstallmentOverdueEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, InstallmentOverdueEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    InstallmentOverdueEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    notificationService.sendIdempotently(
                            eventId, event.userId(), NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
                });
            }
            case EventTypes.INSTALLMENT_PAID -> {
                BnplKafkaEventSupport.ParsedEvent<InstallmentPaidEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, InstallmentPaidEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    InstallmentPaidEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    notificationService.sendIdempotently(
                            eventId, event.userId(), NotificationChannel.PUSH, "INSTALLMENT_PAID_CONFIRMATION");
                });
            }
            default -> throw new IllegalArgumentException("Unsupported eventType on contracts.events: " + eventType);
        }
    }

    public void onNotificationCommand(String messagePayload) {
        onNotificationCommand(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.NOTIFICATIONS_COMMANDS, groupId = "notification-commands-group")
    public void onNotificationCommand(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        if (!EventTypes.SEND_NOTIFICATION.equals(eventType)) {
            throw new IllegalArgumentException("Unsupported eventType on notifications.commands: " + eventType);
        }

        BnplKafkaEventSupport.ParsedEvent<SendNotificationRequest> parsed =
                BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, SendNotificationRequest.class);

        BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
            SendNotificationRequest cmd = parsed.payload();
            UUID eventId = parsed.eventId() != null ? parsed.eventId() : cmd.eventId();
            notificationService.sendIdempotently(eventId, cmd.userId(), cmd.channel(), cmd.template());
        });
    }

    private static UUID resolveId(UUID envelopeEventId, UUID payloadEventId, String deterministicFallbackKey) {
        if (envelopeEventId != null) {
            return envelopeEventId;
        }
        if (payloadEventId != null) {
            return payloadEventId;
        }
        return UUID.nameUUIDFromBytes(deterministicFallbackKey.getBytes(StandardCharsets.UTF_8));
    }
}
