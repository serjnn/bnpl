package com.bnpl.pii.repository;

import com.bnpl.pii.domain.PiiAuditLogEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface PiiAuditLogRepository extends JpaRepository<PiiAuditLogEntity, UUID> {
    List<PiiAuditLogEntity> findByUserIdOrderByAccessedAtDesc(UUID userId);

    @Query("SELECT a FROM PiiAuditLogEntity a " +
           "WHERE a.userId = :userId " +
           "ORDER BY a.accessedAt DESC, a.id DESC")
    List<PiiAuditLogEntity> findFirstAuditLogsByUserId(@Param("userId") UUID userId, Pageable pageable);

    @Query("SELECT a FROM PiiAuditLogEntity a " +
           "WHERE a.userId = :userId " +
           "AND (a.accessedAt < :lastAccessedAt OR (a.accessedAt = :lastAccessedAt AND a.id < :lastId)) " +
           "ORDER BY a.accessedAt DESC, a.id DESC")
    List<PiiAuditLogEntity> findNextAuditLogsByUserId(
            @Param("userId") UUID userId,
            @Param("lastAccessedAt") Instant lastAccessedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);
}
