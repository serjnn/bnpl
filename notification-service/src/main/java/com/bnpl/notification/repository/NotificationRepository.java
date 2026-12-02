package com.bnpl.notification.repository;

import com.bnpl.notification.domain.NotificationEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface NotificationRepository extends JpaRepository<NotificationEntity, UUID> {

    List<NotificationEntity> findByUserIdOrderByCreatedAtDesc(UUID userId);

    Optional<NotificationEntity> findByEventId(UUID eventId);

    @Query("SELECT n FROM NotificationEntity n " +
           "WHERE n.userId = :userId " +
           "ORDER BY n.createdAt DESC, n.id DESC")
    List<NotificationEntity> findFirstUserNotifications(@Param("userId") UUID userId, Pageable pageable);

    @Query("SELECT n FROM NotificationEntity n " +
           "WHERE n.userId = :userId " +
           "AND (n.createdAt < :lastCreatedAt OR (n.createdAt = :lastCreatedAt AND n.id < :lastId)) " +
           "ORDER BY n.createdAt DESC, n.id DESC")
    List<NotificationEntity> findNextUserNotifications(@Param("userId") UUID userId,
                                                       @Param("lastCreatedAt") Instant lastCreatedAt,
                                                       @Param("lastId") UUID lastId,
                                                       Pageable pageable);

    @Query(value = """
            WITH next_batch AS (
                SELECT id
                FROM notification_schema.notifications
                WHERE status IN ('PENDING', 'RETRYING')
                  AND next_attempt_at <= :now
                ORDER BY next_attempt_at ASC, id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
            )
            UPDATE notification_schema.notifications n
            SET next_attempt_at = :leaseUntil,
                updated_at = :now
            FROM next_batch
            WHERE n.id = next_batch.id
            RETURNING n.*
            """, nativeQuery = true)
    List<NotificationEntity> claimDueNotifications(@Param("now") Instant now,
                                                     @Param("leaseUntil") Instant leaseUntil,
                                                     @Param("batchSize") int batchSize);
}
