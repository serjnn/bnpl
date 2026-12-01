package com.bnpl.pii.repository;

import com.bnpl.pii.domain.PiiAuditLogEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface PiiAuditLogRepository extends JpaRepository<PiiAuditLogEntity, UUID> {
    List<PiiAuditLogEntity> findByUserIdOrderByAccessedAtDesc(UUID userId);
}
