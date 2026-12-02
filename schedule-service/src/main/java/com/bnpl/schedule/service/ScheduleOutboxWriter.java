package com.bnpl.schedule.service;

import com.bnpl.common.enums.OutboxStatus;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.schedule.domain.OutboxMessageEntity;
import com.bnpl.schedule.repository.OutboxMessageRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
public class ScheduleOutboxWriter {

    private final OutboxMessageRepository outboxMessageRepository;
    private final ObjectMapper objectMapper;

    public ScheduleOutboxWriter(OutboxMessageRepository outboxMessageRepository, ObjectMapper objectMapper) {
        this.outboxMessageRepository = outboxMessageRepository;
        this.objectMapper = objectMapper;
    }

    public void enqueue(String aggregateType,
                        UUID aggregateId,
                        String topic,
                        UUID eventId,
                        String eventType,
                        String eventKey,
                        Object payload,
                        Instant now) {
        String existingCorr = MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY);
        String correlationId = (existingCorr != null && !existingCorr.isBlank())
                ? existingCorr
                : UUID.randomUUID().toString();

        String payloadJson = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, eventId, eventType, now, correlationId, payload);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(BnplKafkaHeaders.CE_ID, eventId.toString());
        headers.put(BnplKafkaHeaders.CE_TYPE, eventType);
        headers.put(BnplKafkaHeaders.CE_TIME, now.toString());
        headers.put(CorrelationConstants.CORRELATION_ID_HEADER, correlationId);
        String headersJson;
        try {
            headersJson = objectMapper.writeValueAsString(headers);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox headers", e);
        }

        outboxMessageRepository.save(new OutboxMessageEntity(
                UUID.randomUUID(),
                aggregateType,
                aggregateId,
                topic,
                eventType,
                eventKey,
                payloadJson,
                headersJson,
                OutboxStatus.PENDING,
                now
        ));
    }
}
