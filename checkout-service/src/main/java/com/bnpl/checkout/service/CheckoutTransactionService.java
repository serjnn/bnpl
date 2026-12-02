package com.bnpl.checkout.service;

import com.bnpl.checkout.client.PaymentServiceClient;
import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.checkout.domain.OutboxMessageEntity;
import com.bnpl.checkout.dto.CheckoutRequest;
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
import com.bnpl.common.money.InstallmentPlanCalculator;
import com.bnpl.common.web.CorrelationConstants;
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
public class CheckoutTransactionService {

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

    @Transactional
    public BnplOrderEntity createInitialOrder(UUID orderId, CheckoutRequest request) {
        BnplOrderEntity entity = new BnplOrderEntity(
                orderId,
                request.merchantOrderId(),
                request.userId(),
                request.totalAmount(),
                OrderStatus.PAYMENT_PROCESSING,
                Instant.now(clock)
        );
        return orderRepository.save(entity);
    }

    @Transactional
    public BnplOrderEntity finalizeOrder(UUID orderId, PaymentServiceClient.PaymentResult paymentResult) {
        BnplOrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalStateException("Order not found: " + orderId));

        Instant now = Instant.now(clock);
        if (paymentResult != null && paymentResult.status() == PaymentStatus.SUCCEEDED) {
            order.markAuthorized();

            UUID eventId = UUID.randomUUID();
            String correlationId = resolveCorrelationId();
            OrderAuthorizedEvent event = new OrderAuthorizedEvent(
                    eventId,
                    order.getId(),
                    order.getUserId(),
                    order.getMerchantOrderId(),
                    order.getTotalAmount(),
                    InstallmentPlanCalculator.DEFAULT_CURRENCY,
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
        } else {
            order.markRejected();
        }

        return orderRepository.save(order);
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
