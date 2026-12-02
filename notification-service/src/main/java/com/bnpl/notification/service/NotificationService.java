package com.bnpl.notification.service;

import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.domain.NotificationEntity;
import com.bnpl.notification.dto.NotificationResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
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
     * Processes a notification idempotently with crash-safe atomic inbox persistence:
     * 1. Single Tx: Claim eventId in processed_events + insert PENDING row in notifications.
     * 2. Outside Tx: Dispatch SMS/Push notification through gateway.
     * 3. Short Tx: Update notification to SENT or RETRYING/FAILED with exponential backoff.
     */
    public Optional<NotificationResponse> sendIdempotently(UUID eventId,
                                                           UUID userId,
                                                           NotificationChannel channel,
                                                           String template) {
        NotificationTransactionService.ClaimOutcome claim =
                transactionService.claimAndPersistPending(eventId, userId, channel, template);
        if (!claim.claimed()) {
            log.info("Skipping duplicate notification for eventId={}, template={}", eventId, template);
            return Optional.ofNullable(claim.entity()).map(NotificationTransactionService::toResponse);
        }

        NotificationEntity updated = dispatchAndUpdateStatus(claim.entity());
        return Optional.of(NotificationTransactionService.toResponse(updated));
    }

    public NotificationEntity dispatchAndUpdateStatus(NotificationEntity pendingEntity) {
        boolean delivered;
        String failureMessage = null;
        try {
            delivered = notificationGateway.dispatch(
                    pendingEntity.getUserId(), pendingEntity.getChannel(), pendingEntity.getTemplate());
            if (!delivered) {
                failureMessage = "Gateway returned delivered=false";
            }
        } catch (Exception e) {
            log.error("Notification dispatch failed for notificationId={}, eventId={}, userId={}: {}",
                    pendingEntity.getId(), pendingEntity.getEventId(), pendingEntity.getUserId(), e.getMessage());
            delivered = false;
            failureMessage = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }

        return delivered
                ? transactionService.markSent(pendingEntity.getId())
                : transactionService.recordDispatchFailure(pendingEntity.getId(), failureMessage);
    }

    public List<NotificationResponse> getNotificationsForUser(UUID userId) {
        return getNotificationsForUser(userId, null, null, 50);
    }

    public List<NotificationResponse> getNotificationsForUser(UUID userId,
                                                              Instant lastCreatedAt,
                                                              UUID lastId,
                                                              int limit) {
        return transactionService.findByUserId(userId, lastCreatedAt, lastId, limit);
    }
}
