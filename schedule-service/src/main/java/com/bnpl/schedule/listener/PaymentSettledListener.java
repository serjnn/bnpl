package com.bnpl.schedule.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.schedule.service.InstallmentSettlementService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
public class PaymentSettledListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentSettledListener.class);

    private final InstallmentSettlementService settlementService;
    private final ObjectMapper objectMapper;

    public PaymentSettledListener(InstallmentSettlementService settlementService, ObjectMapper objectMapper) {
        this.settlementService = settlementService;
        this.objectMapper = objectMapper;
    }

    public void onPaymentResult(String messagePayload) {
        onPaymentResult(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_RESULTS, groupId = "schedule-service-payments-group")
    public void onPaymentResult(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        log.info("Received payment result eventType={}", eventType);

        if (EventTypes.PAYMENT_SETTLED.equals(eventType)) {
            BnplKafkaEventSupport.ParsedEvent<PaymentSettledEvent> parsed =
                    BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, PaymentSettledEvent.class);
            BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                PaymentSettledEvent settledEvent = parsed.payload();
                UUID eventId = parsed.eventId() != null ? parsed.eventId() : settledEvent.eventId();
                settlementService.handlePaymentSettled(eventId, settledEvent);
            });
        } else if (EventTypes.PAYMENT_FAILED.equals(eventType)) {
            BnplKafkaEventSupport.ParsedEvent<PaymentResultEvent> parsed =
                    BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, PaymentResultEvent.class);
            BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                PaymentResultEvent resultEvent = parsed.payload();
                UUID eventId = parsed.eventId() != null ? parsed.eventId() : resultEvent.eventId();
                settlementService.handlePaymentFailed(eventId, resultEvent);
            });
        } else {
            throw new IllegalArgumentException("Unsupported eventType on payments.results: " + eventType);
        }
    }
}
