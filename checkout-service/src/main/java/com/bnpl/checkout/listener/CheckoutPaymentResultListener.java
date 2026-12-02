package com.bnpl.checkout.listener;

import com.bnpl.checkout.client.PaymentServiceClient;
import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.checkout.repository.BnplOrderRepository;
import com.bnpl.checkout.service.CheckoutTransactionService;
import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.OrderStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
public class CheckoutPaymentResultListener {

    private static final Logger log = LoggerFactory.getLogger(CheckoutPaymentResultListener.class);

    private final BnplOrderRepository orderRepository;
    private final CheckoutTransactionService transactionService;
    private final ObjectMapper objectMapper;

    public CheckoutPaymentResultListener(BnplOrderRepository orderRepository,
                                         CheckoutTransactionService transactionService,
                                         ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.transactionService = transactionService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_RESULTS, groupId = "checkout-service-payments-group")
    public void onPaymentResult(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);

        if (EventTypes.PAYMENT_SETTLED.equals(eventType)) {
            BnplKafkaEventSupport.ParsedEvent<PaymentSettledEvent> parsed =
                    BnplKafkaEventSupport.deserializePayload(
                            objectMapper, messagePayload, eventType, PaymentSettledEvent.class);
            BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                PaymentSettledEvent event = parsed.payload();
                if (event.installmentId() != null) {
                    return;
                }
                Optional<BnplOrderEntity> orderOpt = orderRepository.findById(event.orderId());
                if (orderOpt.isPresent() && orderOpt.get().getStatus() == OrderStatus.PAYMENT_UNKNOWN) {
                    log.info("Healing PAYMENT_UNKNOWN order {} via PAYMENT_SETTLED Kafka event", event.orderId());
                    transactionService.finalizeOrder(
                            event.orderId(),
                            new PaymentServiceClient.PaymentResult(
                                    event.paymentIntentId(),
                                    event.orderId(),
                                    PaymentStatus.SUCCEEDED,
                                    event.externalTxId(),
                                    null,
                                    null,
                                    null,
                                    null,
                                    event.settledAt()
                            ),
                            null
                    );
                }
            });
        } else if (EventTypes.PAYMENT_FAILED.equals(eventType)) {
            BnplKafkaEventSupport.ParsedEvent<PaymentResultEvent> parsed =
                    BnplKafkaEventSupport.deserializePayload(
                            objectMapper, messagePayload, eventType, PaymentResultEvent.class);
            BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
                PaymentResultEvent event = parsed.payload();
                if (event.installmentId() != null) {
                    return;
                }
                Optional<BnplOrderEntity> orderOpt = orderRepository.findById(event.orderId());
                if (orderOpt.isPresent() && orderOpt.get().getStatus() == OrderStatus.PAYMENT_UNKNOWN) {
                    log.info("Finalizing PAYMENT_UNKNOWN order {} as REJECTED via PAYMENT_FAILED event",
                            event.orderId());
                    transactionService.finalizeOrder(
                            event.orderId(),
                            new PaymentServiceClient.PaymentResult(
                                    event.paymentIntentId(),
                                    event.orderId(),
                                    PaymentStatus.FAILED,
                                    null,
                                    event.failureReason(),
                                    event.failureReason(),
                                    null,
                                    null,
                                    event.timestamp()
                            ),
                            event.failureReason()
                    );
                }
            });
        } else {
            throw new IllegalArgumentException("Unsupported eventType on payments.results: " + eventType);
        }
    }
}
