package com.bnpl.schedule.listener;

import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.schedule.service.InstallmentSettlementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class PaymentSettledListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentSettledListener.class);

    private final InstallmentSettlementService settlementService;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public PaymentSettledListener(InstallmentSettlementService settlementService,
                                  KafkaTemplate<String, String> kafkaTemplate,
                                  ObjectMapper objectMapper,
                                  Clock clock) {
        this.settlementService = settlementService;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_RESULTS, groupId = "schedule-service-payments-group")
    public void onPaymentResult(String messagePayload) {
        log.info("Received payment result message: {}", messagePayload);
        try {
            JsonNode root = objectMapper.readTree(messagePayload);
            if (root.has("settledAt") || (root.has("externalTxId") && !root.get("externalTxId").isNull() && !root.has("failureReason"))) {
                PaymentSettledEvent settledEvent = objectMapper.readValue(messagePayload, PaymentSettledEvent.class);
                settlementService.handlePaymentSettled(settledEvent)
                        .ifPresent(outcome -> publishSettlementContractEvents(settledEvent, outcome));
            } else {
                PaymentResultEvent resultEvent = objectMapper.readValue(messagePayload, PaymentResultEvent.class);
                settlementService.handlePaymentFailed(resultEvent)
                        .ifPresent(outcome -> publishOverdueContractEvent(resultEvent, outcome));
            }
        } catch (ObjectOptimisticLockingFailureException e) {
            log.warn("Optimistic lock conflict when processing payment result: {}", e.getMessage());
        } catch (Exception e) {
            log.error("Failed to process payment result payload: {}", e.getMessage(), e);
        }
    }

    private void publishSettlementContractEvents(PaymentSettledEvent settledEvent,
                                                 InstallmentSettlementService.SettlementOutcome outcome) {
        UUID paidEventId = UUID.nameUUIDFromBytes(
                ("INSTALLMENT_PAID:" + outcome.installmentId()).getBytes(StandardCharsets.UTF_8));
        InstallmentPaidEvent paidEvent = new InstallmentPaidEvent(
                paidEventId,
                outcome.scheduleId(),
                outcome.orderId(),
                outcome.userId(),
                outcome.installmentId(),
                outcome.installmentNumber(),
                outcome.paidAmount(),
                settledEvent.settledAt()
        );
        sendContractEvent(outcome.orderId(), paidEvent);

        if (outcome.contractClosed()) {
            UUID closedEventId = UUID.nameUUIDFromBytes(
                    ("CONTRACT_CLOSED:" + outcome.scheduleId()).getBytes(StandardCharsets.UTF_8));
            ContractClosedEvent closedEvent = new ContractClosedEvent(
                    closedEventId,
                    outcome.scheduleId(),
                    outcome.orderId(),
                    outcome.userId(),
                    outcome.totalAmount(),
                    Instant.now(clock)
            );
            sendContractEvent(outcome.orderId(), closedEvent);
        }
    }

    private void publishOverdueContractEvent(PaymentResultEvent resultEvent,
                                             InstallmentSettlementService.FailureOutcome outcome) {
        UUID overdueEventId = UUID.nameUUIDFromBytes(
                ("INSTALLMENT_OVERDUE:" + resultEvent.paymentIntentId()).getBytes(StandardCharsets.UTF_8));
        InstallmentOverdueEvent overdueEvent = new InstallmentOverdueEvent(
                overdueEventId,
                outcome.scheduleId(),
                outcome.orderId(),
                outcome.userId(),
                outcome.installmentId(),
                outcome.installmentNumber(),
                outcome.overdueAmount(),
                outcome.reason(),
                resultEvent.timestamp()
        );
        sendContractEvent(outcome.orderId(), overdueEvent);
    }

    private void sendContractEvent(UUID orderId, Object event) {
        try {
            String payload = objectMapper.writeValueAsString(event);
            kafkaTemplate.send(KafkaTopics.CONTRACTS_EVENTS, orderId.toString(), payload)
                    .get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("Failed to publish contract event for order {}: {}", orderId, e.getMessage());
        }
    }
}
