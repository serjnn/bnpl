package com.bnpl.payment.service;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.ProcessPaymentCommand;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.payment.dto.ChargeRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;

@Service
public class PaymentCommandListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentCommandListener.class);

    private final PaymentService paymentService;
    private final ObjectMapper objectMapper;

    public PaymentCommandListener(PaymentService paymentService, ObjectMapper objectMapper) {
        this.paymentService = paymentService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_COMMANDS, groupId = "payment-service-group")
    public void handleProcessPaymentCommand(
            String messagePayload,
            @Header(name = BnplKafkaHeaders.CE_TYPE, required = false) String eventTypeHeader,
            @Header(name = CorrelationConstants.CORRELATION_ID_HEADER, required = false) String correlationIdHeader) {
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, messagePayload, eventTypeHeader);
        if (!EventTypes.PROCESS_PAYMENT.equals(eventType)) {
            throw new IllegalArgumentException("Unsupported eventType on payments.commands: " + eventType);
        }
        BnplKafkaEventSupport.ParsedEvent<ProcessPaymentCommand> parsed =
                BnplKafkaEventSupport.deserializePayload(objectMapper, messagePayload, eventType, ProcessPaymentCommand.class);

        BnplKafkaEventSupport.withCorrelationMdc(correlationIdHeader, parsed.correlationId(), () -> {
            ProcessPaymentCommand command = parsed.payload();
            log.info("Received process payment command orderId={}, installmentId={}",
                    command.orderId(), command.installmentId());
            ChargeRequest chargeRequest = new ChargeRequest(
                    command.orderId(),
                    command.userId(),
                    command.installmentId(),
                    command.installmentNumber(),
                    command.amount(),
                    command.currency(),
                    null,
                    command.cardToken(),
                    command.idempotencyKey()
            );
            paymentService.processCharge(chargeRequest);
        });
    }
}
