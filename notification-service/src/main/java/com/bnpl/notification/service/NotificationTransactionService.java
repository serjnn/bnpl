package com.bnpl.notification.service;

import com.bnpl.notification.config.NotificationProperties;
import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.domain.NotificationEntity;
import com.bnpl.notification.domain.NotificationStatus;
import com.bnpl.notification.dto.NotificationResponse;
import com.bnpl.notification.repository.NotificationRepository;
import com.bnpl.notification.repository.ProcessedEventRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class NotificationTransactionService {

    public record ClaimOutcome(boolean claimed, NotificationEntity entity) {}

    private final ProcessedEventRepository processedEventRepository;
    private final NotificationRepository notificationRepository;
    private final NotificationProperties properties;
    private final Clock clock;

    public NotificationTransactionService(ProcessedEventRepository processedEventRepository,
                                          NotificationRepository notificationRepository,
                                          NotificationProperties properties,
                                          Clock clock) {
        this.processedEventRepository = processedEventRepository;
        this.notificationRepository = notificationRepository;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Single atomic inbox transaction: claims eventId AND inserts PENDING notification together
     * so a crash before external dispatch leaves a retryable PENDING row instead of silent loss.
     */
    @Transactional
    public ClaimOutcome claimAndPersistPending(UUID eventId,
                                               UUID userId,
                                               NotificationChannel channel,
                                               String template) {
        Instant now = Instant.now(clock);
        if (processedEventRepository.claimEvent(eventId, now) == 0) {
            return new ClaimOutcome(false, notificationRepository.findByEventId(eventId).orElse(null));
        }

        NotificationEntity pending = new NotificationEntity(
                UUID.randomUUID(),
                eventId,
                userId,
                channel,
                template,
                NotificationStatus.PENDING,
                now
        );
        NotificationEntity saved = notificationRepository.saveAndFlush(pending);
        return new ClaimOutcome(true, saved);
    }

    @Transactional
    public NotificationEntity markSent(UUID notificationId) {
        NotificationEntity entity = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new IllegalStateException("Notification not found: " + notificationId));
        entity.markSent(Instant.now(clock));
        return notificationRepository.saveAndFlush(entity);
    }

    @Transactional
    public NotificationEntity recordDispatchFailure(UUID notificationId, String errorMessage) {
        NotificationEntity entity = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new IllegalStateException("Notification not found: " + notificationId));
        entity.recordDispatchFailure(
                errorMessage, Instant.now(clock), properties.maxRetries(), properties.retryBaseSeconds());
        return notificationRepository.saveAndFlush(entity);
    }

    @Transactional
    public List<NotificationEntity> claimDueForRetry(int batchSize) {
        Instant now = Instant.now(clock);
        Instant leaseUntil = now.plusSeconds(60);
        return notificationRepository.claimDueNotifications(now, leaseUntil, batchSize);
    }

    @Transactional(readOnly = true)
    public Optional<NotificationEntity> findByEventId(UUID eventId) {
        return notificationRepository.findByEventId(eventId);
    }

    @Transactional(readOnly = true)
    public List<NotificationResponse> findByUserId(UUID userId, Instant lastCreatedAt, UUID lastId, int limit) {
        int clampedLimit = Math.max(1, Math.min(limit, 200));
        PageRequest page = PageRequest.of(0, clampedLimit);
        List<NotificationEntity> entities = (lastCreatedAt == null || lastId == null)
                ? notificationRepository.findFirstUserNotifications(userId, page)
                : notificationRepository.findNextUserNotifications(userId, lastCreatedAt, lastId, page);
        return entities.stream().map(NotificationTransactionService::toResponse).toList();
    }

    public static NotificationResponse toResponse(NotificationEntity entity) {
        return new NotificationResponse(
                entity.getId(),
                entity.getEventId(),
                entity.getUserId(),
                entity.getChannel(),
                entity.getTemplate(),
                entity.getStatus(),
                entity.getCreatedAt(),
                entity.getRetryCount(),
                entity.getNextAttemptAt(),
                entity.getUpdatedAt()
        );
    }
}
