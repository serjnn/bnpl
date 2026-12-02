package com.bnpl.ledger.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.ledger.service.DoubleEntryLedgerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
public class LedgerOrderEventListener {

    private static final Logger log = LoggerFactory.getLogger(LedgerOrderEventListener.class);

    private final DoubleEntryLedgerService ledgerService;
    private final ObjectMapper objectMapper;

    public LedgerOrderEventListener(DoubleEntryLedgerService ledgerService, ObjectMapper objectMapper) {
        this.ledgerService = ledgerService;
        this.objectMapper = objectMapper;
    }

    public void onOrderAuthorized(String messagePayload) {
        onOrderAuthorized(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.ORDERS_EVENTS, groupId = "ledger-service-orders-group")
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
            UUID eventId = resolveOrderEventId(parsed.eventId(), event);
            log.info("Ledger received ORDER_AUTHORIZED event {} for order {}", eventId, event.orderId());
            ledgerService.recordOrderAuthorized(eventId, event);
        });
    }

    private static UUID resolveOrderEventId(UUID envelopeEventId, OrderAuthorizedEvent event) {
        if (envelopeEventId != null) {
            return envelopeEventId;
        }
        if (event.eventId() != null) {
            return event.eventId();
        }
        return UUID.nameUUIDFromBytes(("ORDER_AUTHORIZED:" + event.orderId()).getBytes(StandardCharsets.UTF_8));
    }
}
