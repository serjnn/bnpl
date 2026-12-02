package com.bnpl.notification.service;

import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.domain.NotificationEntity;
import com.bnpl.notification.domain.NotificationStatus;
import com.bnpl.notification.dto.NotificationResponse;
import com.bnpl.notification.repository.NotificationRepository;
import com.bnpl.notification.repository.ProcessedEventRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class NotificationTransactionService {

    private final ProcessedEventRepository processedEventRepository;
    private final NotificationRepository notificationRepository;
    private final Clock clock;

    public NotificationTransactionService(ProcessedEventRepository processedEventRepository,
                                          NotificationRepository notificationRepository,
                                          Clock clock) {
        this.processedEventRepository = processedEventRepository;
        this.notificationRepository = notificationRepository;
        this.clock = clock;
    }

    @Transactional
    public boolean tryClaimEvent(UUID eventId) {
        // FINTECH-CRITICAL: Inbox / Idempotent Consumption — claimEvent atomically reserves eventId
        // in processed_events before dispatching external SMS/Push calls, preventing spam on retries.
        return processedEventRepository.claimEvent(eventId, Instant.now(clock)) == 1;
    }

    @Transactional
    public NotificationEntity saveNotification(UUID eventId,
                                                 UUID userId,
                                                 NotificationChannel channel,
                                                 String template,
                                                 NotificationStatus status) {
        NotificationEntity entity = new NotificationEntity(
                UUID.randomUUID(),
                eventId,
                userId,
                channel,
                template,
                status,
                Instant.now(clock)
        );
        return notificationRepository.save(entity);
    }

    @Transactional(readOnly = true)
    public Optional<NotificationEntity> findByEventId(UUID eventId) {
        return notificationRepository.findByEventId(eventId);
    }

    @Transactional(readOnly = true)
    public List<NotificationResponse> findByUserId(UUID userId) {
        return notificationRepository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(NotificationTransactionService::toResponse)
                .toList();
    }

    public static NotificationResponse toResponse(NotificationEntity entity) {
        return new NotificationResponse(
                entity.getId(),
                entity.getEventId(),
                entity.getUserId(),
                entity.getChannel(),
                entity.getTemplate(),
                entity.getStatus(),
                entity.getCreatedAt()
        );
    }
}
