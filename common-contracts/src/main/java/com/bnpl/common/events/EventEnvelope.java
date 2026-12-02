package com.bnpl.common.events;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.time.Instant;
import java.util.UUID;

/**
 * Canonical versioned event envelope for Kafka messaging across BNPL services.
 */
public record EventEnvelope<T>(
        @NotNull UUID eventId,
        @NotBlank String eventType,
        @Positive int schemaVersion,
        @NotNull Instant occurredAt,
        String correlationId,
        @NotNull @Valid T payload
) {
    public static <T> EventEnvelope<T> of(UUID eventId,
                                          String eventType,
                                          Instant occurredAt,
                                          String correlationId,
                                          T payload) {
        return new EventEnvelope<>(eventId, eventType, 1, occurredAt, correlationId, payload);
    }
}
