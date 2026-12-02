package com.bnpl.bki.repository;

import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.domain.ExportStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface BkiExportQueueRepository extends JpaRepository<BkiExportQueueEntity, UUID> {

    @Query("SELECT e FROM BkiExportQueueEntity e " +
           "WHERE e.status = :status AND e.nextAttemptAt <= :now " +
           "ORDER BY e.id ASC")
    List<BkiExportQueueEntity> findFirstDuePendingBatch(@Param("status") ExportStatus status,
                                                        @Param("now") Instant now,
                                                        Pageable pageable);

    @Query("SELECT e FROM BkiExportQueueEntity e " +
           "WHERE e.status = :status AND e.nextAttemptAt <= :now AND e.id > :lastSeenId " +
           "ORDER BY e.id ASC")
    List<BkiExportQueueEntity> findNextDuePendingBatch(@Param("status") ExportStatus status,
                                                       @Param("now") Instant now,
                                                       @Param("lastSeenId") UUID lastSeenId,
                                                       Pageable pageable);

    @Query("SELECT e FROM BkiExportQueueEntity e ORDER BY e.createdAt DESC, e.id DESC")
    List<BkiExportQueueEntity> findFirstQueuePage(Pageable pageable);

    @Query("SELECT e FROM BkiExportQueueEntity e " +
           "WHERE e.createdAt < :lastCreatedAt OR (e.createdAt = :lastCreatedAt AND e.id < :lastId) " +
           "ORDER BY e.createdAt DESC, e.id DESC")
    List<BkiExportQueueEntity> findNextQueuePage(@Param("lastCreatedAt") Instant lastCreatedAt,
                                                 @Param("lastId") UUID lastId,
                                                 Pageable pageable);

    @Query("SELECT e FROM BkiExportQueueEntity e WHERE e.status = :status ORDER BY e.createdAt DESC, e.id DESC")
    List<BkiExportQueueEntity> findFirstQueuePageByStatus(@Param("status") ExportStatus status, Pageable pageable);

    @Query("SELECT e FROM BkiExportQueueEntity e " +
           "WHERE e.status = :status " +
           "AND (e.createdAt < :lastCreatedAt OR (e.createdAt = :lastCreatedAt AND e.id < :lastId)) " +
           "ORDER BY e.createdAt DESC, e.id DESC")
    List<BkiExportQueueEntity> findNextQueuePageByStatus(@Param("status") ExportStatus status,
                                                         @Param("lastCreatedAt") Instant lastCreatedAt,
                                                         @Param("lastId") UUID lastId,
                                                         Pageable pageable);

    List<BkiExportQueueEntity> findAllByOrderByCreatedAtDesc();
}
