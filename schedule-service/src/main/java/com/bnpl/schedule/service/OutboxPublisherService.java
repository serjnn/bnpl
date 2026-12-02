package com.bnpl.schedule.service;

import com.bnpl.common.outbox.BnplOutboxDispatcher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;

@Service
public class OutboxPublisherService {

    private final BnplOutboxDispatcher dispatcher;

    public OutboxPublisherService(OutboxTransactionService outboxTransactionService,
                                  KafkaTemplate<String, String> kafkaTemplate,
                                  ObjectMapper objectMapper,
                                  Clock clock) {
        this.dispatcher = new BnplOutboxDispatcher(
                outboxTransactionService, kafkaTemplate, objectMapper, clock, "schedule-service");
    }

    @Scheduled(fixedDelay = 1000)
    public int publishPendingMessages() {
        return dispatcher.publishPendingMessages();
    }
}
