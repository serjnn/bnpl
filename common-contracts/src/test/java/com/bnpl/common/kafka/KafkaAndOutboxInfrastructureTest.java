package com.bnpl.common.kafka;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.outbox.BnplOutboxDispatcher;
import com.bnpl.common.outbox.OutboxBackoffPolicy;
import com.bnpl.common.outbox.OutboxClaimedMessage;
import com.bnpl.common.outbox.OutboxStore;
import com.bnpl.common.web.CorrelationConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.kafka.core.KafkaOperations;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KafkaAndOutboxInfrastructureTest {

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Clock fixedClock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void shouldSerializeAndDeserializeEventEnvelopeWithExplicitEventType() {
        UUID eventId = UUID.randomUUID();
        OrderAuthorizedEvent event = new OrderAuthorizedEvent(
                eventId, UUID.randomUUID(), UUID.randomUUID(), "M-1",
                new BigDecimal("100.00"), "RUB", "tok_123", Instant.now(fixedClock)
        );

        String json = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, eventId, EventTypes.ORDER_AUTHORIZED, Instant.now(fixedClock), "corr-abc", event);

        assertThat(json).doesNotStartWith("\"");
        String eventType = BnplKafkaEventSupport.resolveEventType(objectMapper, json, null);
        assertThat(eventType).isEqualTo(EventTypes.ORDER_AUTHORIZED);

        BnplKafkaEventSupport.ParsedEvent<OrderAuthorizedEvent> parsed =
                BnplKafkaEventSupport.deserializePayload(objectMapper, json, null, OrderAuthorizedEvent.class);

        assertThat(parsed.eventId()).isEqualTo(eventId);
        assertThat(parsed.correlationId()).isEqualTo("corr-abc");
        assertThat(parsed.payload())
                .usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(event);
    }

    @Test
    void shouldRejectPayloadWithoutExplicitEventTypeOrEnvelope() {
        assertThatThrownBy(() -> BnplKafkaEventSupport.resolveEventType(objectMapper, "{\"settledAt\":\"2026-01-01T00:00:00Z\"}", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("eventType");
    }

    @Test
    void shouldPropagateHeadersAndTransitionOutboxToFailedAfterMaxRetries() {
        OutboxStore store = mock(OutboxStore.class);
        @SuppressWarnings("unchecked")
        KafkaOperations<String, String> kafka = mock(KafkaOperations.class);

        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        UUID ceId = UUID.randomUUID();
        String headers = "{\"ce_id\":\"" + ceId + "\",\"ce_type\":\"ORDER_AUTHORIZED\",\"X-Correlation-Id\":\"corr-99\"}";

        OutboxClaimedMessage msg1 = new OutboxClaimedMessage(
                id1, "BnplOrder", UUID.randomUUID(), "bnpl.orders.events",
                "ORDER_AUTHORIZED", "key-1", "{\"eventType\":\"ORDER_AUTHORIZED\",\"payload\":{}}",
                headers, 0, Instant.now(fixedClock));
        OutboxClaimedMessage msg2 = new OutboxClaimedMessage(
                id2, "BnplOrder", UUID.randomUUID(), "bnpl.orders.events",
                "ORDER_AUTHORIZED", "key-2", "{\"eventType\":\"ORDER_AUTHORIZED\",\"payload\":{}}",
                headers, 2, Instant.now(fixedClock));

        when(store.claimBatch(anyInt(), any(), any())).thenReturn(List.of(msg1, msg2));

        AtomicReference<ProducerRecord<String, String>> capturedRecord = new AtomicReference<>();
        when(kafka.send(any(ProducerRecord.class)))
                .thenAnswer(inv -> {
                    capturedRecord.set(inv.getArgument(0));
                    return CompletableFuture.completedFuture(null);
                })
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Kafka broker unavailable")));

        BnplOutboxDispatcher dispatcher = new BnplOutboxDispatcher(
                store, kafka, objectMapper, fixedClock, "checkout-service", 50, 3);

        int published = dispatcher.publishPendingMessages();

        assertThat(published).isEqualTo(1);
        assertThat(capturedRecord.get().headers().lastHeader(BnplKafkaHeaders.CE_TYPE).value())
                .isEqualTo("ORDER_AUTHORIZED".getBytes(StandardCharsets.UTF_8));
        assertThat(capturedRecord.get().headers().lastHeader(CorrelationConstants.CORRELATION_ID_HEADER).value())
                .isEqualTo("corr-99".getBytes(StandardCharsets.UTF_8));

        verify(store).markSent(eq(id1), eq(Instant.now(fixedClock)));
        verify(store).markRetryOrFailed(
                eq(id2), eq(3), eq(OutboxBackoffPolicy.computeNextAttemptAt(Instant.now(fixedClock), 3)),
                any(), eq(true));
    }

    @Test
    void shouldRestoreMdcAfterCorrelationBlock() {
        MDC.clear();
        BnplKafkaEventSupport.withCorrelationMdc("corr-kafka-1", null, () ->
                assertThat(MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY)).isEqualTo("corr-kafka-1"));
        assertThat(MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY)).isNull();
    }
}
