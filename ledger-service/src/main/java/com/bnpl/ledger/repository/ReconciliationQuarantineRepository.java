package com.bnpl.ledger.repository;

import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.domain.ReconciliationQuarantineEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ReconciliationQuarantineRepository extends JpaRepository<ReconciliationQuarantineEntity, UUID> {
    List<ReconciliationQuarantineEntity> findByStatusOrderByCreatedAtDesc(QuarantineStatus status);

    Optional<ReconciliationQuarantineEntity> findFirstByOrderIdAndStatus(UUID orderId, QuarantineStatus status);

    List<ReconciliationQuarantineEntity> findByOrderIdInAndStatus(
            Collection<UUID> orderIds, QuarantineStatus status);

    @Query("SELECT q FROM ReconciliationQuarantineEntity q " +
           "WHERE q.status = :status " +
           "ORDER BY q.createdAt DESC, q.id DESC")
    List<ReconciliationQuarantineEntity> findFirstBatchByStatus(
            @Param("status") QuarantineStatus status, Pageable pageable);

    @Query("SELECT q FROM ReconciliationQuarantineEntity q " +
           "WHERE q.status = :status " +
           "AND (q.createdAt < :lastCreatedAt OR (q.createdAt = :lastCreatedAt AND q.id < :lastId)) " +
           "ORDER BY q.createdAt DESC, q.id DESC")
    List<ReconciliationQuarantineEntity> findNextBatchByStatus(
            @Param("status") QuarantineStatus status,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);
}
