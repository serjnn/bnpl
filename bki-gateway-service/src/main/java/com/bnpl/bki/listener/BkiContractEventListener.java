package com.bnpl.bki.listener;

import com.bnpl.bki.domain.BkiEventType;
import com.bnpl.bki.service.BkiQueueTransactionService;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
public class BkiContractEventListener {

    private static final Logger log = LoggerFactory.getLogger(BkiContractEventListener.class);

    private final BkiQueueTransactionService queueTransactionService;
    private final ObjectMapper objectMapper;

    public BkiContractEventListener(BkiQueueTransactionService queueTransactionService, ObjectMapper objectMapper) {
        this.queueTransactionService = queueTransactionService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = KafkaTopics.CONTRACTS_EVENTS, groupId = "bki-gateway-contracts-group")
    public void onContractEvent(String messagePayload) {
        log.info("BKI gateway received contract event");
        try {
            JsonNode root = objectMapper.readTree(messagePayload);
            if (root.has("closedAt")) {
                ContractClosedEvent event = objectMapper.readValue(messagePayload, ContractClosedEvent.class);
                queueTransactionService.enqueueEvent(
                        event.eventId(), event.contractId(), event.userId(), BkiEventType.CONTRACT_CLOSED, event);
            } else if (root.has("overdueAmount")) {
                InstallmentOverdueEvent event = objectMapper.readValue(messagePayload, InstallmentOverdueEvent.class);
                queueTransactionService.enqueueEvent(
                        event.eventId(), event.contractId(), event.userId(), BkiEventType.OVERDUE, event);
            } else if (root.has("paidAt")) {
                InstallmentPaidEvent event = objectMapper.readValue(messagePayload, InstallmentPaidEvent.class);
                queueTransactionService.enqueueEvent(
                        event.eventId(), event.contractId(), event.userId(), BkiEventType.INSTALLMENT_PAID, event);
            } else {
                log.warn("Unrecognized contract event payload received in bki-gateway-service");
            }
        } catch (Exception e) {
            log.error("Failed to process contract event in bki-gateway-service: {}", e.getMessage(), e);
        }
    }

    @KafkaListener(topics = KafkaTopics.ORDERS_EVENTS, groupId = "bki-gateway-orders-group")
    public void onOrderAuthorized(String messagePayload) {
        log.info("BKI gateway received ORDER_AUTHORIZED event");
        try {
            OrderAuthorizedEvent event = objectMapper.readValue(messagePayload, OrderAuthorizedEvent.class);
            UUID eventId = UUID.nameUUIDFromBytes(
                    ("BKI_CONTRACT_ISSUED:" + event.orderId()).getBytes(StandardCharsets.UTF_8));
            queueTransactionService.enqueueEvent(
                    eventId, event.orderId(), event.userId(), BkiEventType.CONTRACT_ISSUED, event);
        } catch (Exception e) {
            log.error("Failed to process ORDER_AUTHORIZED in bki-gateway-service: {}", e.getMessage(), e);
        }
    }
}
