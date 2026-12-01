package com.bnpl.ledger.listener;

import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.ledger.service.DoubleEntryLedgerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
public class LedgerOrderEventListener {

    private static final Logger log = LoggerFactory.getLogger(LedgerOrderEventListener.class);

    private final DoubleEntryLedgerService ledgerService;
    private final ObjectMapper objectMapper;

    public LedgerOrderEventListener(DoubleEntryLedgerService ledgerService, ObjectMapper objectMapper) {
        this.ledgerService = ledgerService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = KafkaTopics.ORDERS_EVENTS, groupId = "ledger-service-orders-group")
    public void onOrderAuthorized(String messagePayload) {
        log.info("Ledger received order event: {}", messagePayload);
        try {
            OrderAuthorizedEvent event = objectMapper.readValue(messagePayload, OrderAuthorizedEvent.class);
            UUID eventId = UUID.nameUUIDFromBytes(
                    ("ORDER_AUTHORIZED:" + event.orderId()).getBytes(StandardCharsets.UTF_8));
            ledgerService.recordOrderAuthorized(eventId, event);
        } catch (Exception e) {
            log.error("Failed to process OrderAuthorizedEvent in ledger: {}", e.getMessage(), e);
        }
    }
}
