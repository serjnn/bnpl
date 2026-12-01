package com.bnpl.notification.service;

import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.domain.NotificationEntity;
import com.bnpl.notification.domain.NotificationStatus;
import com.bnpl.notification.dto.NotificationResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationTransactionService transactionService;
    private final MockNotificationGateway notificationGateway;

    public NotificationService(NotificationTransactionService transactionService,
                               MockNotificationGateway notificationGateway) {
        this.transactionService = transactionService;
        this.notificationGateway = notificationGateway;
    }

    /**
     * Processes a notification idempotently with strict transaction isolation:
     * 1. Short Tx: Atomically claim eventId in processed_events.
     * 2. Outside Tx: Dispatch SMS/Push notification through gateway.
     * 3. Short Tx: Persist SENT/FAILED audit row in notifications.
     */
    public Optional<NotificationResponse> sendIdempotently(UUID eventId,
                                                           UUID userId,
                                                           NotificationChannel channel,
                                                           String template) {
        boolean claimed = transactionService.tryClaimEvent(eventId);
        if (!claimed) {
            log.info("Skipping duplicate notification for eventId={}, template={}", eventId, template);
            return transactionService.findByEventId(eventId)
                    .map(NotificationTransactionService::toResponse);
        }

        // Dispatch strictly outside @Transactional
        boolean delivered;
        try {
            delivered = notificationGateway.dispatch(userId, channel, template);
        } catch (Exception e) {
            log.error("Notification dispatch failed for eventId={}, userId={}: {}", eventId, userId, e.getMessage());
            delivered = false;
        }

        NotificationStatus status = delivered ? NotificationStatus.SENT : NotificationStatus.FAILED;
        NotificationEntity saved = transactionService.saveNotification(eventId, userId, channel, template, status);
        return Optional.of(NotificationTransactionService.toResponse(saved));
    }

    public List<NotificationResponse> getNotificationsForUser(UUID userId) {
        return transactionService.findByUserId(userId);
    }
}
