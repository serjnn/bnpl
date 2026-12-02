package com.bnpl.checkout.service;

import com.bnpl.checkout.client.PaymentServiceClient;
import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.checkout.domain.OutboxMessageEntity;
import com.bnpl.checkout.dto.CheckoutRequest;
import com.bnpl.checkout.exception.CheckoutInProgressException;
import com.bnpl.checkout.exception.IdempotencyMismatchException;
import com.bnpl.checkout.repository.BnplOrderRepository;
import com.bnpl.checkout.repository.OutboxMessageRepository;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.OrderStatus;
import com.bnpl.common.enums.OutboxStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class CheckoutTransactionService {

    public record ClaimOrderResult(boolean claimed, BnplOrderEntity order) {}

    private final BnplOrderRepository orderRepository;
    private final OutboxMessageRepository outboxMessageRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public CheckoutTransactionService(BnplOrderRepository orderRepository,
                                      OutboxMessageRepository outboxMessageRepository,
                                      ObjectMapper objectMapper,
                                      Clock clock) {
        this.orderRepository = orderRepository;
        this.outboxMessageRepository = outboxMessageRepository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /**
     * Atomically claims a merchantOrderId using PostgreSQL ON CONFLICT DO NOTHING to eliminate TOCTOU races.
     */
    @Transactional
    public ClaimOrderResult claimOrGetOrder(UUID candidateOrderId, CheckoutRequest request, String requestHash) {
        Instant now = Instant.now(clock);
        int inserted = orderRepository.claimOrderIfAbsent(
                candidateOrderId,
                request.merchantOrderId(),
                request.userId(),
                request.totalAmount().setScale(2, RoundingMode.HALF_UP),
                request.currency(),
                requestHash,
                now
        );

        BnplOrderEntity order = orderRepository.findByMerchantOrderId(request.merchantOrderId())
                .orElseThrow(() -> new IllegalStateException(
                        "Failed to load claimed order for merchantOrderId: " + request.merchantOrderId()));

        if (inserted == 0) {
            if (order.getRequestHash() != null && !order.getRequestHash().equals(requestHash)) {
                throw new IdempotencyMismatchException(
                        "merchantOrderId '" + request.merchantOrderId() + "' reused with mismatched order parameters");
            }
            if (order.getStatus() == OrderStatus.PAYMENT_PROCESSING) {
                throw new CheckoutInProgressException(
                        "Checkout already in progress for merchantOrderId: " + request.merchantOrderId());
            }
            return new ClaimOrderResult(false, order);
        }

        return new ClaimOrderResult(true, order);
    }

    @Transactional
    public BnplOrderEntity createInitialOrder(UUID orderId, CheckoutRequest request) {
        BnplOrderEntity entity = new BnplOrderEntity(
                orderId,
                request.merchantOrderId(),
                request.userId(),
                request.totalAmount().setScale(2, RoundingMode.HALF_UP),
                request.currency(),
                null,
                OrderStatus.PAYMENT_PROCESSING,
                Instant.now(clock)
        );
        return orderRepository.save(entity);
    }

    @Transactional
    public BnplOrderEntity finalizeOrder(UUID orderId, PaymentServiceClient.PaymentResult paymentResult) {
        return finalizeOrder(orderId, paymentResult,
                paymentResult != null ? paymentResult.failureCode() : "PAYMENT_DECLINED");
    }

    @Transactional
    public BnplOrderEntity finalizeOrder(UUID orderId,
                                         PaymentServiceClient.PaymentResult paymentResult,
                                         String rejectionReason) {
        BnplOrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalStateException("Order not found: " + orderId));

        if (order.getStatus() == OrderStatus.AUTHORIZED) {
            return order;
        }

        Instant now = Instant.now(clock);
        if (paymentResult != null && paymentResult.status() == PaymentStatus.SUCCEEDED) {
            order.markAuthorized(
                    paymentResult.paymentIntentId(),
                    paymentResult.externalTxId(),
                    paymentResult.cardToken(),
                    now
            );

            UUID eventId = UUID.randomUUID();
            String correlationId = resolveCorrelationId();
            OrderAuthorizedEvent event = new OrderAuthorizedEvent(
                    eventId,
                    order.getId(),
                    order.getUserId(),
                    order.getMerchantOrderId(),
                    order.getTotalAmount(),
                    order.getCurrency(),
                    paymentResult.cardToken(),
                    now
            );

            String payloadJson = BnplKafkaEventSupport.serializeEnvelope(
                    objectMapper, eventId, EventTypes.ORDER_AUTHORIZED, now, correlationId, event);
            String headersJson = serializeHeaders(eventId, EventTypes.ORDER_AUTHORIZED, now, correlationId);

            OutboxMessageEntity outbox = new OutboxMessageEntity(
                    UUID.randomUUID(),
                    "BnplOrder",
                    order.getId(),
                    KafkaTopics.ORDERS_EVENTS,
                    EventTypes.ORDER_AUTHORIZED,
                    order.getId().toString(),
                    payloadJson,
                    headersJson,
                    OutboxStatus.PENDING,
                    now
            );
            outboxMessageRepository.save(outbox);
        } else if (paymentResult != null && paymentResult.status() == PaymentStatus.UNKNOWN) {
            order.markPaymentUnknown(paymentResult.paymentIntentId(), rejectionReason, now);
        } else {
            UUID paymentIntentId = paymentResult != null ? paymentResult.paymentIntentId() : null;
            order.markRejected(paymentIntentId, rejectionReason, now);
        }

        return orderRepository.save(order);
    }

    @Transactional(readOnly = true)
    public List<BnplOrderEntity> loadPaymentUnknownBatch(Instant lastCreatedAt, UUID lastId, int batchSize) {
        PageRequest pageRequest = PageRequest.of(0, batchSize);
        if (lastCreatedAt == null || lastId == null) {
            return orderRepository.findFirstBatchByStatus(OrderStatus.PAYMENT_UNKNOWN, pageRequest);
        }
        return orderRepository.findNextBatchByStatus(OrderStatus.PAYMENT_UNKNOWN, lastCreatedAt, lastId, pageRequest);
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
