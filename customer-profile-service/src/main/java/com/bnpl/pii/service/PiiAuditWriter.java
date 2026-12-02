package com.bnpl.pii.service;

import com.bnpl.pii.domain.PiiAuditLogEntity;
import com.bnpl.pii.repository.PiiAuditLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class PiiAuditWriter {

    private final PiiAuditLogRepository auditLogRepository;
    private final Clock clock;

    public PiiAuditWriter(PiiAuditLogRepository auditLogRepository, Clock clock) {
        this.auditLogRepository = auditLogRepository;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordIndependentAudit(UUID userId,
                                       String accessorService,
                                       String reason,
                                       String outcome,
                                       String traceId,
                                       String clientIp) {
        auditLogRepository.save(new PiiAuditLogEntity(
                UUID.randomUUID(),
                userId,
                accessorService,
                reason,
                outcome,
                traceId,
                clientIp,
                Instant.now(clock)
        ));
    }
}
