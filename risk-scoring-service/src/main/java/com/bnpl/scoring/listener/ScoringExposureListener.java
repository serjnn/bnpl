package com.bnpl.scoring.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.money.InstallmentPlanCalculator;
import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.scoring.service.RiskScoringTransactionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
public class ScoringExposureListener {

    private static final Logger log = LoggerFactory.getLogger(ScoringExposureListener.class);

    private final RiskScoringTransactionService transactionService;
    private final ObjectMapper objectMapper;

    public ScoringExposureListener(RiskScoringTransactionService transactionService, ObjectMapper objectMapper) {
        this.transactionService = transactionService;
        this.objectMapper = objectMapper;
    }

    public void onOrderAuthorized(String messagePayload) {
        onOrderAuthorized(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.ORDERS_EVENTS, groupId = "risk-scoring-orders-group")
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
            BigDecimal financedPrincipal = InstallmentPlanCalculator.calculate(event.totalAmount())
                    .remainingDebtAfterFirstShare();
            transactionService.applyExposureEvent(eventId, event.userId(), financedPrincipal);
            log.info("Increased BNPL exposure by {} for userId={} (orderId={})",
                    financedPrincipal, event.userId(), event.orderId());
        });
    }

    public void onContractEvent(String messagePayload) {
        onContractEvent(messagePayload, null, null);
    }

    @KafkaListener(topics = KafkaTopics.CONTRACTS_EVENTS, groupId = "risk-scoring-contracts-group")
    public void onContractEvent(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        switch (eventType) {
            case EventTypes.INSTALLMENT_PAID -> {
                BnplKafkaEventSupport.ParsedEvent<InstallmentPaidEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, InstallmentPaidEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    InstallmentPaidEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    transactionService.applyExposureEvent(eventId, event.userId(), event.amount().negate());
                    log.info("Decreased BNPL exposure by {} for userId={} (orderId={}, installmentNumber={})",
                            event.amount(), event.userId(), event.orderId(), event.installmentNumber());
                });
            }
            case EventTypes.CONTRACT_CLOSED -> {
                BnplKafkaEventSupport.ParsedEvent<ContractClosedEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, ContractClosedEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    ContractClosedEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    transactionService.recordExposureEventHandled(eventId);
                    log.info("Recorded CONTRACT_CLOSED event {} for userId={} (contractId={})",
                            eventId, event.userId(), event.contractId());
                });
            }
            case EventTypes.INSTALLMENT_OVERDUE -> {
                BnplKafkaEventSupport.ParsedEvent<InstallmentOverdueEvent> parsed =
                        BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, InstallmentOverdueEvent.class);
                BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                    InstallmentOverdueEvent event = parsed.payload();
                    UUID eventId = parsed.eventId() != null ? parsed.eventId() : event.eventId();
                    transactionService.recordExposureEventHandled(eventId);
                });
            }
            default -> throw new IllegalArgumentException("Unsupported eventType on contracts.events: " + eventType);
        }
    }

    private static UUID resolveOrderEventId(UUID envelopeEventId, OrderAuthorizedEvent event) {
        if (envelopeEventId != null) {
            return envelopeEventId;
        }
        if (event.eventId() != null) {
            return event.eventId();
        }
        return UUID.nameUUIDFromBytes(("SCORING_EXPOSURE:" + event.orderId()).getBytes(StandardCharsets.UTF_8));
    }
}
