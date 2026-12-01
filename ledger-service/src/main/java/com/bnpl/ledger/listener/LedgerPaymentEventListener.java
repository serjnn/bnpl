package com.bnpl.ledger.listener;

import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.ledger.service.DoubleEntryLedgerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Service
public class LedgerPaymentEventListener {

    private static final Logger log = LoggerFactory.getLogger(LedgerPaymentEventListener.class);

    private final DoubleEntryLedgerService ledgerService;
    private final ObjectMapper objectMapper;

    public LedgerPaymentEventListener(DoubleEntryLedgerService ledgerService, ObjectMapper objectMapper) {
        this.ledgerService = ledgerService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = KafkaTopics.PAYMENTS_RESULTS, groupId = "ledger-service-payments-group")
    public void onPaymentResult(String messagePayload) {
        log.info("Ledger received payment result event: {}", messagePayload);
        try {
            JsonNode root = objectMapper.readTree(messagePayload);
            if (!root.has("settledAt") && !(root.has("externalTxId") && !root.get("externalTxId").isNull() && !root.has("failureReason"))) {
                log.debug("Ignoring non-settled payment result event in ledger");
                return;
            }
            PaymentSettledEvent event = objectMapper.readValue(messagePayload, PaymentSettledEvent.class);
            UUID eventId = UUID.nameUUIDFromBytes(
                    ("PAYMENT_SETTLED:" + event.paymentIntentId()).getBytes(StandardCharsets.UTF_8));
            ledgerService.recordPaymentSettled(eventId, event);
        } catch (Exception e) {
            log.error("Failed to process PaymentSettledEvent in ledger: {}", e.getMessage(), e);
        }
    }
}
