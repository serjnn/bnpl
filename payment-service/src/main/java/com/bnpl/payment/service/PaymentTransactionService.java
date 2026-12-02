package com.bnpl.payment.service;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.OutboxStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.payment.domain.OutboxMessageEntity;
import com.bnpl.payment.domain.PaymentIntentEntity;
import com.bnpl.payment.dto.ChargeRequest;
import com.bnpl.payment.dto.MockBankChargeResponse;
import com.bnpl.payment.repository.OutboxMessageRepository;
import com.bnpl.payment.repository.PaymentIntentRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentTransactionService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final OutboxMessageRepository outboxMessageRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public PaymentTransactionService(PaymentIntentRepository paymentIntentRepository,
                                     OutboxMessageRepository outboxMessageRepository,
                                     ObjectMapper objectMapper,
                                     Clock clock) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.outboxMessageRepository = outboxMessageRepository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public PaymentIntentEntity createInitialPaymentIntent(UUID intentId,
                                                          ChargeRequest request,
                                                          String cardMask,
                                                          String cardToken,
                                                          String cardBlindHash) {
        PaymentIntentEntity entity = new PaymentIntentEntity(
                intentId,
                request.idempotencyKey(),
                request.orderId(),
                request.userId(),
                request.installmentId(),
                request.installmentNumber(),
                request.amount(),
                request.currency(),
                cardMask,
                cardToken,
                cardBlindHash,
                PaymentStatus.PROCESSING,
                Instant.now(clock)
        );
        return paymentIntentRepository.save(entity);
    }

    @Transactional
    public PaymentIntentEntity finalizePaymentIntent(UUID intentId, MockBankChargeResponse bankResponse) {
        PaymentIntentEntity intent = paymentIntentRepository.findById(intentId)
                .orElseThrow(() -> new IllegalStateException("Payment intent not found: " + intentId));

        Instant now = Instant.now(clock);
        UUID eventId = UUID.randomUUID();
        if (bankResponse.success()) {
            intent.markSucceeded(bankResponse.transactionId());

            PaymentSettledEvent event = new PaymentSettledEvent(
                    eventId,
                    intent.getId(),
                    intent.getOrderId(),
                    intent.getUserId(),
                    intent.getInstallmentId(),
                    intent.getInstallmentNumber(),
                    intent.getAmount(),
                    intent.getCurrency(),
                    bankResponse.transactionId(),
                    now
            );

            saveOutboxMessage("PaymentIntent", intent.getId(), intent.getOrderId().toString(),
                    KafkaTopics.PAYMENTS_RESULTS, eventId, EventTypes.PAYMENT_SETTLED, event, now);
        } else {
            intent.markFailed(bankResponse.errorCode());

            PaymentResultEvent failureEvent = new PaymentResultEvent(
                    eventId,
                    intent.getId(),
                    intent.getOrderId(),
                    intent.getUserId(),
                    intent.getInstallmentId(),
                    intent.getInstallmentNumber(),
                    PaymentStatus.FAILED,
                    null,
                    bankResponse.errorCode(),
                    now
            );

            saveOutboxMessage("PaymentIntent", intent.getId(), intent.getOrderId().toString(),
                    KafkaTopics.PAYMENTS_RESULTS, eventId, EventTypes.PAYMENT_FAILED, failureEvent, now);
        }

        return paymentIntentRepository.save(intent);
    }

    private void saveOutboxMessage(String aggregateType,
                                   UUID aggregateId,
                                   String eventKey,
                                   String topic,
                                   UUID eventId,
                                   String eventType,
                                   Object payload,
                                   Instant createdAt) {
        String correlationId = resolveCorrelationId();
        String payloadJson = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, eventId, eventType, createdAt, correlationId, payload);
        String headersJson = serializeHeaders(eventId, eventType, createdAt, correlationId);

        OutboxMessageEntity outbox = new OutboxMessageEntity(
                UUID.randomUUID(),
                aggregateType,
                aggregateId,
                topic,
                eventType,
                eventKey,
                payloadJson,
                headersJson,
                OutboxStatus.PENDING,
                createdAt
        );
        outboxMessageRepository.save(outbox);
    }

    private String serializeHeaders(UUID eventId, String eventType, Instant now, String correlationId) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(BnplKafkaHeaders.CE_ID, eventId.toString());
        headers.put(BnplKafkaHeaders.CE_TYPE, eventType);
        headers.put(BnplKafkaHeaders.CE_TIME, now.toString());
        headers.put(CorrelationConstants.CORRELATION_ID_HEADER, correlationId);
        try {
            return objectMapper.writeValueAsString(headers);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox headers", e);
        }
    }

    private static String resolveCorrelationId() {
        String existing = MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY);
        return (existing != null && !existing.isBlank()) ? existing : UUID.randomUUID().toString();
    }
}
