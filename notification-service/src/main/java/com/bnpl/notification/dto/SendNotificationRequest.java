package com.bnpl.notification.dto;

import com.bnpl.notification.domain.NotificationChannel;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record SendNotificationRequest(
        @NotNull UUID eventId,
        @NotNull UUID userId,
        @NotNull NotificationChannel channel,
        @NotBlank String template
) {}
