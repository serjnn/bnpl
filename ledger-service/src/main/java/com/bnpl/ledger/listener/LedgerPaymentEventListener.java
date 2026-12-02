package com.bnpl.ledger.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.PaymentSettledEvent;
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
public class LedgerPaymentEventListener {

    private static final Logger log = LoggerFactory.getLogger(LedgerPaymentEventListener.class);

    private final DoubleEntryLedgerService ledgerService;
    private final ObjectMapper objectMapper;

    public LedgerPaymentEventListener(DoubleEntryLedgerService ledgerService, ObjectMapper objectMapper) {
        this.ledgerService = ledgerService;
        this.objectMapper = objectMapper;
    }

    public void onPaymentResult(String messagePayload) {
        onPaymentResult(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_RESULTS, groupId = "ledger-service-payments-group")
    public void onPaymentResult(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        if (EventTypes.PAYMENT_FAILED.equals(eventType)) {
            log.debug("Ignoring PAYMENT_FAILED event in ledger");
            return;
        }
        if (!EventTypes.PAYMENT_SETTLED.equals(eventType)) {
            throw new IllegalArgumentException("Unsupported eventType on payments.results: " + eventType);
        }

        BnplKafkaEventSupport.ParsedEvent<PaymentSettledEvent> parsed =
                BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, PaymentSettledEvent.class);

        BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
            PaymentSettledEvent event = parsed.payload();
            UUID eventId = resolveSettledEventId(parsed.eventId(), event);
            log.info("Ledger received PAYMENT_SETTLED event {} for paymentIntent {}", eventId, event.paymentIntentId());
            ledgerService.recordPaymentSettled(eventId, event);
        });
    }

    private static UUID resolveSettledEventId(UUID envelopeEventId, PaymentSettledEvent event) {
        if (envelopeEventId != null) {
            return envelopeEventId;
        }
        if (event.eventId() != null) {
            return event.eventId();
        }
        return UUID.nameUUIDFromBytes(("PAYMENT_SETTLED:" + event.paymentIntentId()).getBytes(StandardCharsets.UTF_8));
    }
}
