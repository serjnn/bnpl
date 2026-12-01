package com.bnpl.scoring.repository;

import com.bnpl.scoring.domain.ScoringDecisionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ScoringDecisionRepository extends JpaRepository<ScoringDecisionEntity, UUID> {
    Optional<ScoringDecisionEntity> findByOrderId(UUID orderId);
}
