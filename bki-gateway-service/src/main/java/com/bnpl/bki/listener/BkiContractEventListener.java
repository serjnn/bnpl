package com.bnpl.bki.listener;

import com.bnpl.bki.domain.BkiEventType;
import com.bnpl.bki.dto.BkiContractIssuedPayload;
import com.bnpl.bki.service.BkiQueueTransactionService;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
public class BkiContractEventListener {

    private static final Logger log = LoggerFactory.getLogger(BkiContractEventListener.class);

    private final BkiQueueTransactionService queueTransactionService;
    private final ObjectMapper objectMapper;

    public BkiContractEventListener(BkiQueueTransactionService queueTransactionService, ObjectMapper objectMapper) {
        this.queueTransactionService = queueTransactionService;
        this.objectMapper = objectMapper;
    }

    public void onContractEvent(String messagePayload) {
        onContractEvent(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.CONTRACTS_EVENTS, groupId = "bki-gateway-contracts-group")
    public void onContractEvent(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        log.info("BKI gateway received contract eventType={}", eventType);

        switch (eventType) {
            case EventTypes.CONTRACT_CLOSED -> {
                BnplKafkaEventSupport.ParsedEvent<ContractClosedEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, ContractClosedEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    ContractClosedEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    queueTransactionService.enqueueEvent(
                            eventId, event.contractId(), event.userId(), BkiEventType.CONTRACT_CLOSED, event);
                });
            }
            case EventTypes.INSTALLMENT_OVERDUE -> {
                BnplKafkaEventSupport.ParsedEvent<InstallmentOverdueEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, InstallmentOverdueEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    InstallmentOverdueEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    queueTransactionService.enqueueEvent(
                            eventId, event.contractId(), event.userId(), BkiEventType.OVERDUE, event);
                });
            }
            case EventTypes.INSTALLMENT_PAID -> {
                BnplKafkaEventSupport.ParsedEvent<InstallmentPaidEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, InstallmentPaidEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    InstallmentPaidEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    queueTransactionService.enqueueEvent(
                            eventId, event.contractId(), event.userId(), BkiEventType.INSTALLMENT_PAID, event);
                });
            }
            default -> throw new IllegalArgumentException("Unsupported eventType on contracts.events: " + eventType);
        }
    }

    public void onOrderAuthorized(String messagePayload) {
        onOrderAuthorized(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.ORDERS_EVENTS, groupId = "bki-gateway-orders-group")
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
            UUID eventId = resolveIssuedEventId(parsed.eventId(), event);
            log.info("BKI gateway received ORDER_AUTHORIZED event {} for order {}", eventId, event.orderId());
            BkiContractIssuedPayload pciFreePayload = new BkiContractIssuedPayload(
                    event.orderId(),
                    event.userId(),
                    event.totalAmount(),
                    event.currency(),
                    event.createdAt()
            );
            queueTransactionService.enqueueEvent(
                    eventId, event.orderId(), event.userId(), BkiEventType.CONTRACT_ISSUED, pciFreePayload);
        });
    }

    private static UUID resolveIssuedEventId(UUID envelopeEventId, OrderAuthorizedEvent event) {
        if (envelopeEventId != null) {
            return envelopeEventId;
        }
        if (event.eventId() != null) {
            return event.eventId();
        }
        return UUID.nameUUIDFromBytes(("BKI_CONTRACT_ISSUED:" + event.orderId()).getBytes(StandardCharsets.UTF_8));
    }
}
