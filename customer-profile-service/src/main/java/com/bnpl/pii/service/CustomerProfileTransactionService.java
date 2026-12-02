package com.bnpl.pii.service;

import com.bnpl.pii.domain.CustomerProfileEntity;
import com.bnpl.pii.domain.PiiAuditLogEntity;
import com.bnpl.pii.dto.PiiAuditLogResponse;
import com.bnpl.pii.dto.ProfileLookupResponse;
import com.bnpl.pii.repository.CustomerProfileRepository;
import com.bnpl.pii.repository.PiiAuditLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class CustomerProfileTransactionService {

    private final CustomerProfileRepository profileRepository;
    private final PiiAuditLogRepository auditLogRepository;
    private final Clock clock;

    public CustomerProfileTransactionService(CustomerProfileRepository profileRepository,
                                             PiiAuditLogRepository auditLogRepository,
                                             Clock clock) {
        this.profileRepository = profileRepository;
        this.auditLogRepository = auditLogRepository;
        this.clock = clock;
    }

    @Transactional
    public CustomerProfileEntity saveProfile(CustomerProfileEntity entity) {
        return profileRepository.save(entity);
    }

    /**
     * Loads the encrypted profile and atomically writes a mandatory 152-FZ PII audit record.
     * Decryption executes strictly outside this short database transaction.
     */
    @Transactional
    public CustomerProfileEntity loadProfileAndWriteAudit(UUID userId, String accessorService, String reason) {
        CustomerProfileEntity profile = profileRepository.findById(userId)
                .orElseThrow(() -> new ProfileNotFoundException("Customer profile not found for userId: " + userId));

        // FINTECH-CRITICAL: 152-FZ compliance — every PII decryption read MUST record an immutable
        // audit log entry identifying the calling service and reason before returning encrypted envelope bytes.
        PiiAuditLogEntity audit = new PiiAuditLogEntity(
                UUID.randomUUID(),
                userId,
                accessorService,
                reason,
                Instant.now(clock)
        );
        auditLogRepository.save(audit);
        return profile;
    }

    @Transactional(readOnly = true)
    public ProfileLookupResponse findByPassportBlindHash(String passportBlindHash) {
        CustomerProfileEntity profile = profileRepository.findByPassportBlindHash(passportBlindHash)
                .orElseThrow(() -> new ProfileNotFoundException("Customer profile not found for passport blind index"));
        return toLookupResponse(profile);
    }

    @Transactional(readOnly = true)
    public ProfileLookupResponse findBySnilsBlindHash(String snilsBlindHash) {
        CustomerProfileEntity profile = profileRepository.findBySnilsBlindHash(snilsBlindHash)
                .orElseThrow(() -> new ProfileNotFoundException("Customer profile not found for SNILS blind index"));
        return toLookupResponse(profile);
    }

    @Transactional(readOnly = true)
    public List<PiiAuditLogResponse> getAuditLogs(UUID userId) {
        return auditLogRepository.findByUserIdOrderByAccessedAtDesc(userId).stream()
                .map(log -> new PiiAuditLogResponse(
                        log.getId(),
                        log.getUserId(),
                        log.getAccessorService(),
                        log.getReason(),
                        log.getAccessedAt()
                ))
                .toList();
    }

    public static ProfileLookupResponse toLookupResponse(CustomerProfileEntity entity) {
        return new ProfileLookupResponse(
                entity.getUserId(),
                entity.getPhoneMasked(),
                entity.getPassportBlindHash(),
                entity.getSnilsBlindHash(),
                entity.getCreatedAt()
        );
    }
}
