package com.bnpl.common.kafka;

import com.bnpl.common.events.EventEnvelope;
import com.bnpl.common.web.CorrelationConstants;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.UUID;

/**
 * Canonical EventEnvelope serialization, explicit event-type routing (no payload property sniffing),
 * and MDC correlation propagation for Kafka producers and consumers.
 */
public final class BnplKafkaEventSupport {

    public record ParsedEvent<T>(
            UUID eventId,
            String eventType,
            String correlationId,
            Instant occurredAt,
            T payload
    ) {}

    private BnplKafkaEventSupport() {}

    public static String serializeEnvelope(ObjectMapper objectMapper,
                                           UUID eventId,
                                           String eventType,
                                           Instant occurredAt,
                                           String correlationId,
                                           Object payload) {
        try {
            EventEnvelope<Object> envelope = EventEnvelope.of(eventId, eventType, occurredAt, correlationId, payload);
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize EventEnvelope for type " + eventType, e);
        }
    }

    public static String resolveEventType(ObjectMapper objectMapper, String rawJson, String ceTypeHeader) {
        if (ceTypeHeader != null && !ceTypeHeader.isBlank()) {
            return ceTypeHeader.trim();
        }
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            JsonNode typeNode = root.get("eventType");
            if (typeNode != null && typeNode.isTextual() && !typeNode.asText().isBlank()) {
                return typeNode.asText().trim();
            }
            throw new IllegalArgumentException("Missing explicit eventType on Kafka message");
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Malformed JSON Kafka payload", e);
        }
    }

    public static <T> ParsedEvent<T> deserializePayload(ObjectMapper objectMapper,
                                                        String rawJson,
                                                        String ceTypeHeader,
                                                        Class<T> payloadType) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            if (root.has("eventType") && root.has("payload")) {
                JavaType envelopeType = objectMapper.getTypeFactory()
                        .constructParametricType(EventEnvelope.class, payloadType);
                EventEnvelope<T> envelope = objectMapper.treeToValue(root, envelopeType);
                if (envelope.payload() == null) {
                    throw new IllegalArgumentException("EventEnvelope payload must not be null");
                }
                return new ParsedEvent<>(
                        envelope.eventId(),
                        envelope.eventType(),
                        envelope.correlationId(),
                        envelope.occurredAt(),
                        envelope.payload()
                );
            }
            if (ceTypeHeader == null || ceTypeHeader.isBlank()) {
                throw new IllegalArgumentException("Missing EventEnvelope wrapper and ce_type Kafka header");
            }
            T payload = objectMapper.treeToValue(root, payloadType);
            UUID eventId = root.hasNonNull("eventId")
                    ? UUID.fromString(root.get("eventId").asText())
                    : null;
            return new ParsedEvent<>(eventId, ceTypeHeader.trim(), null, null, payload);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to deserialize Kafka event for " + payloadType.getSimpleName(), e);
        }
    }

    public static void withCorrelationMdc(String headerCorrelationId, String envelopeCorrelationId, Runnable action) {
        String effective = (headerCorrelationId != null && !headerCorrelationId.isBlank())
                ? headerCorrelationId
                : envelopeCorrelationId;
        String prevCorrelationId = MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY);
        String prevTraceId = MDC.get(CorrelationConstants.TRACE_ID_MDC_KEY);
        if (effective != null && !effective.isBlank()) {
            MDC.put(CorrelationConstants.CORRELATION_ID_MDC_KEY, effective);
            if (prevTraceId == null || prevTraceId.isBlank()) {
                MDC.put(CorrelationConstants.TRACE_ID_MDC_KEY, effective);
            }
        }
        try {
            action.run();
        } finally {
            restoreMdc(CorrelationConstants.CORRELATION_ID_MDC_KEY, prevCorrelationId);
            restoreMdc(CorrelationConstants.TRACE_ID_MDC_KEY, prevTraceId);
        }
    }

    private static void restoreMdc(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }
}
