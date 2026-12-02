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
import com.bnpl.payment.client.AcquiringBankClient.AcquiringOutcome;
import com.bnpl.payment.client.AcquiringBankClient.AcquiringOutcomeType;
import com.bnpl.payment.domain.OutboxMessageEntity;
import com.bnpl.payment.domain.PaymentIntentEntity;
import com.bnpl.payment.domain.PaymentMethodEntity;
import com.bnpl.payment.dto.ChargeRequest;
import com.bnpl.payment.dto.MockBankChargeResponse;
import com.bnpl.payment.dto.WebhookRequest;
import com.bnpl.payment.exception.PaymentIntentNotFoundException;
import com.bnpl.payment.repository.OutboxMessageRepository;
import com.bnpl.payment.repository.PaymentIntentRepository;
import com.bnpl.payment.repository.PaymentMethodRepository;
import com.bnpl.payment.repository.WebhookDedupRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class PaymentTransactionService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final PaymentMethodRepository paymentMethodRepository;
    private final WebhookDedupRepository webhookDedupRepository;
    private final OutboxMessageRepository outboxMessageRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public PaymentTransactionService(PaymentIntentRepository paymentIntentRepository,
                                     PaymentMethodRepository paymentMethodRepository,
                                     WebhookDedupRepository webhookDedupRepository,
                                     OutboxMessageRepository outboxMessageRepository,
                                     ObjectMapper objectMapper,
                                     Clock clock) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.paymentMethodRepository = paymentMethodRepository;
        this.webhookDedupRepository = webhookDedupRepository;
        this.outboxMessageRepository = outboxMessageRepository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public PaymentMethodEntity registerTokenizedPaymentMethod(String cardToken,
                                                              UUID userId,
                                                              String cardMask,
                                                              String cardBlindHash) {
        Instant now = Instant.now(clock);
        PaymentMethodEntity method = new PaymentMethodEntity(cardToken, userId, cardMask, cardBlindHash, now);
        return paymentMethodRepository.save(method);
    }

    @Transactional
    public PaymentIntentEntity createInitialPaymentIntent(UUID intentId,
                                                          ChargeRequest request,
                                                          String requestHash,
                                                          String cardMask,
                                                          String cardToken,
                                                          String cardBlindHash) {
        Instant now = Instant.now(clock);
        paymentMethodRepository.insertIfAbsent(cardToken, request.userId(), cardMask, cardBlindHash, now);

        PaymentIntentEntity entity = new PaymentIntentEntity(
                intentId,
                request.idempotencyKey(),
                requestHash,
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
                now
        );
        return paymentIntentRepository.saveAndFlush(entity);
    }

    @Transactional
    public PaymentIntentEntity finalizePaymentIntent(UUID intentId, MockBankChargeResponse bankResponse) {
        return finalizePaymentIntentOutcome(intentId, AcquiringOutcome.fromResponse(bankResponse));
    }

    @Transactional
    public PaymentIntentEntity finalizePaymentIntentOutcome(UUID intentId, AcquiringOutcome outcome) {
        PaymentIntentEntity intent = paymentIntentRepository.findById(intentId)
                .orElseThrow(() -> new PaymentIntentNotFoundException("Payment intent not found: " + intentId));

        Instant now = Instant.now(clock);
        if (outcome.type() == AcquiringOutcomeType.SUCCEEDED) {
            intent.markSucceeded(outcome.transactionId(), now);
            emitSettledOutbox(intent, now);
        } else if (outcome.type() == AcquiringOutcomeType.DECLINED) {
            intent.markFailed(outcome.errorCode(), outcome.errorReason(), now);
            emitFailedOutbox(intent, now);
        } else {
            intent.markUnknown(outcome.errorCode(), outcome.errorReason(), now);
        }

        return paymentIntentRepository.save(intent);
    }

    /**
     * Atomically deduplicates a bank webhook and transitions PROCESSING / UNKNOWN -> SUCCEEDED | FAILED.
     *
     * @return the intent's idempotencyKey if state changed (for Redis cache eviction), or empty on duplicate
     */
    @Transactional
    public Optional<String> finalizeFromWebhook(WebhookRequest webhook) {
        Instant now = Instant.now(clock);
        String dedupKey = webhook.paymentIntentId() + ":" + webhook.externalTxId() + ":" + webhook.status().name();
        if (webhookDedupRepository.claimWebhook(dedupKey, webhook.paymentIntentId(), now) == 0) {
            return Optional.empty();
        }

        PaymentIntentEntity intent = paymentIntentRepository.findById(webhook.paymentIntentId())
                .orElseThrow(() -> new PaymentIntentNotFoundException(
                        "Payment intent not found: " + webhook.paymentIntentId()));

        if (intent.getStatus() == webhook.status()) {
            return Optional.of(intent.getIdempotencyKey());
        }

        if (webhook.status() == PaymentStatus.SUCCEEDED) {
            intent.markSucceeded(webhook.externalTxId(), now);
            emitSettledOutbox(intent, now);
        } else if (webhook.status() == PaymentStatus.FAILED) {
            intent.markFailed("WEBHOOK_FAILED", "Declined via acquiring webhook", now);
            emitFailedOutbox(intent, now);
        } else {
            throw new IllegalArgumentException("Unsupported webhook terminal status: " + webhook.status());
        }

        paymentIntentRepository.save(intent);
        return Optional.of(intent.getIdempotencyKey());
    }

    @Transactional
    public PaymentIntentEntity voidPaymentIntent(UUID intentId, String reason) {
        PaymentIntentEntity intent = paymentIntentRepository.findById(intentId)
                .orElseThrow(() -> new PaymentIntentNotFoundException("Payment intent not found: " + intentId));

        if (intent.getStatus() == PaymentStatus.FAILED) {
            return intent;
        }

        Instant now = Instant.now(clock);
        intent.markVoided("CHECKOUT_VOIDED", reason, now);
        emitFailedOutbox(intent, now);
        return paymentIntentRepository.save(intent);
    }

    private void emitSettledOutbox(PaymentIntentEntity intent, Instant now) {
        UUID eventId = UUID.randomUUID();
        PaymentSettledEvent event = new PaymentSettledEvent(
                eventId,
                intent.getId(),
                intent.getOrderId(),
                intent.getUserId(),
                intent.getInstallmentId(),
                intent.getInstallmentNumber(),
                intent.getAmount(),
                intent.getCurrency(),
                intent.getExternalTxId(),
                now
        );
        saveOutboxMessage("PaymentIntent", intent.getId(), intent.getOrderId().toString(),
                KafkaTopics.PAYMENTS_RESULTS, eventId, EventTypes.PAYMENT_SETTLED, event, now);
    }

    private void emitFailedOutbox(PaymentIntentEntity intent, Instant now) {
        UUID eventId = UUID.randomUUID();
        PaymentResultEvent failureEvent = new PaymentResultEvent(
                eventId,
                intent.getId(),
                intent.getOrderId(),
                intent.getUserId(),
                intent.getInstallmentId(),
                intent.getInstallmentNumber(),
                PaymentStatus.FAILED,
                null,
                intent.getFailureCode(),
                now
        );
        saveOutboxMessage("PaymentIntent", intent.getId(), intent.getOrderId().toString(),
                KafkaTopics.PAYMENTS_RESULTS, eventId, EventTypes.PAYMENT_FAILED, failureEvent, now);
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
