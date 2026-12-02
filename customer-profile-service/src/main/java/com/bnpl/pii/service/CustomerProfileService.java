package com.bnpl.pii.service;

import com.bnpl.common.web.CorrelationConstants;
import com.bnpl.pii.domain.CustomerProfileEntity;
import com.bnpl.pii.dto.CreateProfileRequest;
import com.bnpl.pii.dto.DecryptedPiiResponse;
import com.bnpl.pii.dto.PiiAuditLogResponse;
import com.bnpl.pii.dto.PiiPayload;
import com.bnpl.pii.dto.ProfileLookupRequest;
import com.bnpl.pii.dto.ProfileLookupResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class CustomerProfileService {

    private static final Logger log = LoggerFactory.getLogger(CustomerProfileService.class);

    private final EnvelopeEncryptionService encryptionService;
    private final CustomerProfileTransactionService transactionService;
    private final Clock clock;

    public CustomerProfileService(EnvelopeEncryptionService encryptionService,
                                  CustomerProfileTransactionService transactionService,
                                  Clock clock) {
        this.encryptionService = encryptionService;
        this.transactionService = transactionService;
        this.clock = clock;
    }

    public ProfileLookupResponse createProfile(CreateProfileRequest request) {
        // Crypto & blind hashing strictly outside @Transactional
        String phoneMasked = encryptionService.maskPhone(request.phone());
        String passportBlindHash = encryptionService.computePassportBlindHash(request.passportNumber());
        String snilsBlindHash = encryptionService.computeSnilsBlindHash(request.snils());
        EnvelopeEncryptionService.EncryptedEnvelope envelope =
                encryptionService.encrypt(request.userId(), toPayload(request));

        CustomerProfileEntity entity = new CustomerProfileEntity(
                request.userId(),
                phoneMasked,
                passportBlindHash,
                snilsBlindHash,
                envelope.encryptedPiiBlob(),
                envelope.encryptedDek(),
                envelope.iv(),
                envelope.kekVersion(),
                Instant.now(clock)
        );

        CustomerProfileEntity saved = transactionService.saveProfileAtomically(entity);
        log.info("Stored encrypted PII profile for userId={}, phoneMasked={}, kekVersion={}",
                saved.getUserId(), saved.getPhoneMasked(), saved.getKekVersion());
        return CustomerProfileTransactionService.toLookupResponse(saved);
    }

    public ProfileLookupResponse updateProfile(UUID userId, CreateProfileRequest request) {
        if (!userId.equals(request.userId())) {
            throw new IllegalArgumentException("Path userId must match body userId");
        }
        String phoneMasked = encryptionService.maskPhone(request.phone());
        String passportBlindHash = encryptionService.computePassportBlindHash(request.passportNumber());
        String snilsBlindHash = encryptionService.computeSnilsBlindHash(request.snils());
        EnvelopeEncryptionService.EncryptedEnvelope envelope =
                encryptionService.encrypt(userId, toPayload(request));

        CustomerProfileEntity updated = transactionService.updateProfileAtomically(
                userId,
                phoneMasked,
                passportBlindHash,
                snilsBlindHash,
                envelope.encryptedPiiBlob(),
                envelope.encryptedDek(),
                envelope.iv(),
                envelope.kekVersion()
        );
        return CustomerProfileTransactionService.toLookupResponse(updated);
    }

    public void eraseProfile(UUID userId, String accessorService, String reason, String clientIp) {
        String caller = requireCallerService(accessorService);
        String effectiveReason = (reason == null || reason.isBlank()) ? "152_FZ_ERASURE" : reason.trim();
        transactionService.deleteProfileWithAudit(userId, caller, effectiveReason, resolveTraceId(), clientIp);
    }

    public DecryptedPiiResponse getDecryptedPii(UUID userId,
                                                String accessorService,
                                                String reason,
                                                String clientIp) {
        String caller = requireCallerService(accessorService);
        String effectiveReason = (reason == null || reason.isBlank()) ? "INTERNAL_SERVICE_READ" : reason.trim();

        CustomerProfileEntity entity = transactionService.loadProfileAndWriteAudit(
                userId, caller, effectiveReason, resolveTraceId(), clientIp);

        PiiPayload payload = encryptionService.decrypt(
                entity.getUserId(),
                entity.getKekVersion(),
                entity.getEncryptedPiiBlob(),
                entity.getEncryptedDek(),
                entity.getIv()
        );

        log.info("Decrypted PII profile for userId={} accessed by service={} reason={}",
                userId, caller, effectiveReason);
        return toDecryptedResponse(entity, payload);
    }

    public List<DecryptedPiiResponse> getDecryptedPiiBatch(List<UUID> userIds,
                                                           String accessorService,
                                                           String reason,
                                                           String clientIp) {
        String caller = requireCallerService(accessorService);
        String effectiveReason = (reason == null || reason.isBlank())
                ? "218_FZ_BKI_BATCH_EXPORT"
                : reason.trim();
        List<UUID> distinctIds = userIds.stream().distinct().toList();

        List<CustomerProfileEntity> entities = transactionService.loadProfilesBatchAndWriteAudit(
                distinctIds, caller, effectiveReason, resolveTraceId(), clientIp);

        List<DecryptedPiiResponse> result = new ArrayList<>(entities.size());
        for (CustomerProfileEntity entity : entities) {
            PiiPayload payload = encryptionService.decrypt(
                    entity.getUserId(),
                    entity.getKekVersion(),
                    entity.getEncryptedPiiBlob(),
                    entity.getEncryptedDek(),
                    entity.getIv()
            );
            result.add(toDecryptedResponse(entity, payload));
        }
        return result;
    }

    public ProfileLookupResponse lookup(ProfileLookupRequest request) {
        if (request.passportNumber() != null && !request.passportNumber().isBlank()) {
            String blindHash = encryptionService.computePassportBlindHash(request.passportNumber());
            log.info("Performing O(1) passport blind-index lookup");
            return transactionService.findByPassportBlindHash(blindHash);
        }
        String blindHash = encryptionService.computeSnilsBlindHash(request.snils());
        log.info("Performing O(1) SNILS blind-index lookup");
        return transactionService.findBySnilsBlindHash(blindHash);
    }

    public List<PiiAuditLogResponse> getAuditLogs(UUID userId, Instant lastAccessedAt, UUID lastId, int limit) {
        return transactionService.getAuditLogs(userId, lastAccessedAt, lastId, limit);
    }

    private static PiiPayload toPayload(CreateProfileRequest request) {
        return new PiiPayload(
                request.fullName(),
                request.passportNumber(),
                request.snils(),
                request.inn(),
                request.phone(),
                request.birthDate(),
                request.registrationAddress(),
                request.monthlyIncome()
        );
    }

    private static DecryptedPiiResponse toDecryptedResponse(CustomerProfileEntity entity, PiiPayload payload) {
        return new DecryptedPiiResponse(
                entity.getUserId(),
                payload.fullName(),
                payload.passportNumber(),
                payload.snils(),
                payload.inn(),
                payload.phone(),
                entity.getPhoneMasked(),
                payload.birthDate(),
                payload.registrationAddress(),
                payload.monthlyIncome(),
                entity.getCreatedAt()
        );
    }

    private static String requireCallerService(String accessorService) {
        if (accessorService == null || accessorService.isBlank()) {
            throw new IllegalArgumentException("X-Caller-Service header is required for PII access");
        }
        return accessorService.trim();
    }

    private static String resolveTraceId() {
        String traceId = MDC.get(CorrelationConstants.TRACE_ID_MDC_KEY);
        if (traceId == null || traceId.isBlank()) {
            traceId = MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY);
        }
        return traceId;
    }
}
