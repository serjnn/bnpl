package com.bnpl.pii.service;

import com.bnpl.pii.domain.CustomerProfileEntity;
import com.bnpl.pii.domain.PiiAuditLogEntity;
import com.bnpl.pii.dto.PiiAuditLogResponse;
import com.bnpl.pii.dto.ProfileLookupResponse;
import com.bnpl.pii.repository.CustomerProfileRepository;
import com.bnpl.pii.repository.PiiAuditLogRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class CustomerProfileTransactionService {

    private final CustomerProfileRepository profileRepository;
    private final PiiAuditLogRepository auditLogRepository;
    private final PiiAuditWriter auditWriter;
    private final Clock clock;

    public CustomerProfileTransactionService(CustomerProfileRepository profileRepository,
                                             PiiAuditLogRepository auditLogRepository,
                                             PiiAuditWriter auditWriter,
                                             Clock clock) {
        this.profileRepository = profileRepository;
        this.auditLogRepository = auditLogRepository;
        this.auditWriter = auditWriter;
        this.clock = clock;
    }

    @Transactional
    public CustomerProfileEntity saveProfileAtomically(CustomerProfileEntity entity) {
        return profileRepository.saveAndFlush(entity);
    }

    @Transactional
    public CustomerProfileEntity updateProfileAtomically(UUID userId,
                                                         String phoneMasked,
                                                         String passportBlindHash,
                                                         String snilsBlindHash,
                                                         byte[] encryptedPiiBlob,
                                                         byte[] encryptedDek,
                                                         byte[] iv,
                                                         String kekVersion) {
        CustomerProfileEntity profile = profileRepository.findById(userId)
                .orElseThrow(() -> new ProfileNotFoundException("Customer profile not found for userId: " + userId));
        profile.updateEncryptedProfile(
                phoneMasked, passportBlindHash, snilsBlindHash,
                encryptedPiiBlob, encryptedDek, iv, kekVersion, Instant.now(clock));
        return profileRepository.saveAndFlush(profile);
    }

    @Transactional
    public void deleteProfileWithAudit(UUID userId,
                                       String accessorService,
                                       String reason,
                                       String traceId,
                                       String clientIp) {
        CustomerProfileEntity profile = profileRepository.findById(userId)
                .orElseThrow(() -> new ProfileNotFoundException("Customer profile not found for userId: " + userId));
        profileRepository.delete(profile);
        auditLogRepository.save(new PiiAuditLogEntity(
                UUID.randomUUID(), userId, accessorService, reason, "ERASED",
                traceId, clientIp, Instant.now(clock)));
    }

    @Transactional
    public CustomerProfileEntity loadProfileAndWriteAudit(UUID userId,
                                                          String accessorService,
                                                          String reason,
                                                          String traceId,
                                                          String clientIp) {
        Optional<CustomerProfileEntity> profileOpt = profileRepository.findById(userId);
        if (profileOpt.isEmpty()) {
            auditWriter.recordIndependentAudit(userId, accessorService, reason, "NOT_FOUND", traceId, clientIp);
            throw new ProfileNotFoundException("Customer profile not found for userId: " + userId);
        }

        auditLogRepository.save(new PiiAuditLogEntity(
                UUID.randomUUID(),
                userId,
                accessorService,
                reason,
                "GRANTED",
                traceId,
                clientIp,
                Instant.now(clock)
        ));
        return profileOpt.get();
    }

    @Transactional
    public List<CustomerProfileEntity> loadProfilesBatchAndWriteAudit(List<UUID> userIds,
                                                                      String accessorService,
                                                                      String reason,
                                                                      String traceId,
                                                                      String clientIp) {
        List<CustomerProfileEntity> profiles = profileRepository.findAllById(userIds);
        Instant now = Instant.now(clock);
        List<PiiAuditLogEntity> logs = new ArrayList<>(profiles.size());
        for (CustomerProfileEntity profile : profiles) {
            logs.add(new PiiAuditLogEntity(
                    UUID.randomUUID(),
                    profile.getUserId(),
                    accessorService,
                    reason,
                    "GRANTED",
                    traceId,
                    clientIp,
                    now
            ));
        }
        if (!logs.isEmpty()) {
            auditLogRepository.saveAll(logs);
        }
        return profiles;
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
    public List<PiiAuditLogResponse> getAuditLogs(UUID userId,
                                                  Instant lastAccessedAt,
                                                  UUID lastId,
                                                  int limit) {
        PageRequest page = PageRequest.of(0, limit);
        List<PiiAuditLogEntity> rows = (lastAccessedAt == null || lastId == null)
                ? auditLogRepository.findFirstAuditLogsByUserId(userId, page)
                : auditLogRepository.findNextAuditLogsByUserId(userId, lastAccessedAt, lastId, page);
        return rows.stream().map(PiiAuditLogResponse::fromEntity).toList();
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
