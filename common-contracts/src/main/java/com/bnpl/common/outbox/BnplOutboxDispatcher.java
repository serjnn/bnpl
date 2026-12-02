package com.bnpl.common.outbox;

import com.bnpl.common.kafka.BnplKafkaHeaders;
import com.bnpl.common.web.CorrelationConstants;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Shared outbox dispatcher that:
 * 1. Claims ready rows via {@code FOR UPDATE SKIP LOCKED} in a short transaction.
 * 2. Sends Kafka {@link ProducerRecord} with CloudEvents & correlation headers strictly outside any transaction.
 * 3. Updates SENT or exponential-backoff PENDING/FAILED in a short transaction.
 */
public class BnplOutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(BnplOutboxDispatcher.class);
    private static final TypeReference<Map<String, String>> HEADERS_TYPE = new TypeReference<>() {};
    private static final Duration STALE_CLAIM_LEASE = Duration.ofMinutes(2);

    private final OutboxStore outboxStore;
    private final KafkaOperations<String, String> kafkaOperations;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final String sourceService;
    private final int batchSize;
    private final int maxRetries;
    private final MeterRegistry meterRegistry;

    public BnplOutboxDispatcher(OutboxStore outboxStore,
                                KafkaOperations<String, String> kafkaOperations,
                                ObjectMapper objectMapper,
                                Clock clock,
                                String sourceService) {
        this(outboxStore, kafkaOperations, objectMapper, clock, sourceService,
                50, OutboxBackoffPolicy.DEFAULT_MAX_RETRIES, null);
    }

    public BnplOutboxDispatcher(OutboxStore outboxStore,
                                KafkaOperations<String, String> kafkaOperations,
                                ObjectMapper objectMapper,
                                Clock clock,
                                String sourceService,
                                int batchSize,
                                int maxRetries) {
        this(outboxStore, kafkaOperations, objectMapper, clock, sourceService, batchSize, maxRetries, null);
    }

    public BnplOutboxDispatcher(OutboxStore outboxStore,
                                KafkaOperations<String, String> kafkaOperations,
                                ObjectMapper objectMapper,
                                Clock clock,
                                String sourceService,
                                int batchSize,
                                int maxRetries,
                                MeterRegistry meterRegistry) {
        this.outboxStore = outboxStore;
        this.kafkaOperations = kafkaOperations;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.sourceService = sourceService;
        this.batchSize = batchSize;
        this.maxRetries = maxRetries;
        this.meterRegistry = meterRegistry;
    }

    public int publishPendingMessages() {
        Instant now = Instant.now(clock);
        List<OutboxClaimedMessage> claimed = outboxStore.claimBatch(batchSize, now, now.minus(STALE_CLAIM_LEASE));
        if (claimed.isEmpty()) {
            return 0;
        }

        int publishedCount = 0;
        for (OutboxClaimedMessage message : claimed) {
            try {
                Map<String, String> headerMap = parseHeaders(message.headers());
                UUID eventId = parseUuid(headerMap.get(BnplKafkaHeaders.CE_ID), message.id());
                String correlationId = headerMap.get(CorrelationConstants.CORRELATION_ID_HEADER);
                Instant occurredAt = parseInstant(headerMap.get(BnplKafkaHeaders.CE_TIME), message.createdAt());

                ProducerRecord<String, String> record = BnplKafkaHeaders.buildProducerRecord(
                        message.topic(),
                        message.eventKey(),
                        message.payload(),
                        eventId,
                        message.eventType(),
                        sourceService,
                        occurredAt,
                        correlationId
                );

                kafkaOperations.send(record).get(5, TimeUnit.SECONDS);
                outboxStore.markSent(message.id(), Instant.now(clock));
                if (meterRegistry != null) {
                    meterRegistry.counter("bnpl.outbox.dispatched", "service", sourceService, "topic", message.topic())
                            .increment();
                }
                publishedCount++;
            } catch (Exception e) {
                int nextRetryCount = message.retryCount() + 1;
                boolean terminal = nextRetryCount >= maxRetries;
                Instant retryNow = Instant.now(clock);
                Instant nextAttemptAt = OutboxBackoffPolicy.computeNextAttemptAt(retryNow, nextRetryCount);
                String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                if (terminal) {
                    log.error("Outbox message {} in {} exhausted {} retries and transitioned to FAILED: {}",
                            message.id(), sourceService, maxRetries, errMsg, e);
                } else {
                    log.warn("Outbox message {} in {} failed attempt {}/{}; retrying at {}: {}",
                            message.id(), sourceService, nextRetryCount, maxRetries, nextAttemptAt, errMsg);
                }
                outboxStore.markRetryOrFailed(message.id(), nextRetryCount, nextAttemptAt, errMsg, terminal);
                if (meterRegistry != null) {
                    meterRegistry.counter("bnpl.outbox.failed",
                                    "service", sourceService,
                                    "topic", message.topic(),
                                    "terminal", String.valueOf(terminal))
                            .increment();
                }
            }
        }
        return publishedCount;
    }

    private Map<String, String> parseHeaders(String headersJson) {
        if (headersJson == null || headersJson.isBlank()) {
            return Collections.emptyMap();
        }
        try {
            return objectMapper.readValue(headersJson, HEADERS_TYPE);
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private static UUID parseUuid(String value, UUID fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static Instant parseInstant(String value, Instant fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(value);
        } catch (Exception e) {
            return fallback;
        }
    }
}
