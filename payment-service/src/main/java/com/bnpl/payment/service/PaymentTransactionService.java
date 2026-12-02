package com.bnpl.payment.service;

import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.OutboxStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.payment.domain.OutboxMessageEntity;
import com.bnpl.payment.domain.PaymentIntentEntity;
import com.bnpl.payment.dto.ChargeRequest;
import com.bnpl.payment.dto.MockBankChargeResponse;
import com.bnpl.payment.repository.OutboxMessageRepository;
import com.bnpl.payment.repository.PaymentIntentRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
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

    /**
     * Persists initial payment intent in PROCESSING state within a short database transaction.
     */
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

    /**
     * Finalizes payment intent (SUCCEEDED or FAILED) and writes transactional outbox message
     * atomically in a single database transaction.
     */
    @Transactional
    public PaymentIntentEntity finalizePaymentIntent(UUID intentId, MockBankChargeResponse bankResponse) {
        PaymentIntentEntity intent = paymentIntentRepository.findById(intentId)
                .orElseThrow(() -> new IllegalStateException("Payment intent not found: " + intentId));

        Instant now = Instant.now(clock);
        if (bankResponse.success()) {
            intent.markSucceeded(bankResponse.transactionId());

            PaymentSettledEvent event = new PaymentSettledEvent(
                    UUID.randomUUID(),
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

            saveOutboxMessage("PaymentIntent", intent.getId(), KafkaTopics.PAYMENTS_RESULTS, event, now);
        } else {
            intent.markFailed(bankResponse.errorCode());

            PaymentResultEvent failureEvent = new PaymentResultEvent(
                    UUID.randomUUID(),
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

            saveOutboxMessage("PaymentIntent", intent.getId(), KafkaTopics.PAYMENTS_RESULTS, failureEvent, now);
        }

        return paymentIntentRepository.save(intent);
    }

    private void saveOutboxMessage(String aggregateType,
                                   UUID aggregateId,
                                   String topic,
                                   Object payload,
                                   Instant createdAt) {
        try {
            String payloadJson = objectMapper.writeValueAsString(payload);
            OutboxMessageEntity outbox = new OutboxMessageEntity(
                    UUID.randomUUID(),
                    aggregateType,
                    aggregateId,
                    topic,
                    payloadJson,
                    OutboxStatus.PENDING,
                    createdAt
            );
            outboxMessageRepository.save(outbox);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox message", e);
        }
    }
}
