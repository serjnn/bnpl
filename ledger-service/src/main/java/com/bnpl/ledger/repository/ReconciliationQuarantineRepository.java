package com.bnpl.ledger.repository;

import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.domain.ReconciliationQuarantineEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ReconciliationQuarantineRepository extends JpaRepository<ReconciliationQuarantineEntity, UUID> {
    List<ReconciliationQuarantineEntity> findByStatusOrderByCreatedAtDesc(QuarantineStatus status);

    Optional<ReconciliationQuarantineEntity> findFirstByOrderIdAndStatus(UUID orderId, QuarantineStatus status);
}
