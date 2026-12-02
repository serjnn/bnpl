package com.bnpl.notification.dto;

import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.domain.NotificationStatus;

import java.time.Instant;
import java.util.UUID;

public record NotificationResponse(
        UUID id,
        UUID eventId,
        UUID userId,
        NotificationChannel channel,
        String template,
        NotificationStatus status,
        Instant createdAt,
        int retryCount,
        Instant nextAttemptAt,
        Instant updatedAt
) {}
