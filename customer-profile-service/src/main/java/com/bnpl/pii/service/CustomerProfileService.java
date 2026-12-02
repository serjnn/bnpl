package com.bnpl.pii.service;

import com.bnpl.pii.domain.CustomerProfileEntity;
import com.bnpl.pii.dto.CreateProfileRequest;
import com.bnpl.pii.dto.DecryptedPiiResponse;
import com.bnpl.pii.dto.PiiAuditLogResponse;
import com.bnpl.pii.dto.PiiPayload;
import com.bnpl.pii.dto.ProfileLookupResponse;
import com.bnpl.pii.repository.CustomerProfileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class CustomerProfileService {

    private static final Logger log = LoggerFactory.getLogger(CustomerProfileService.class);

    private final EnvelopeEncryptionService encryptionService;
    private final CustomerProfileTransactionService transactionService;
    private final CustomerProfileRepository profileRepository;
    private final Clock clock;

    public CustomerProfileService(EnvelopeEncryptionService encryptionService,
                                  CustomerProfileTransactionService transactionService,
                                  CustomerProfileRepository profileRepository,
                                  Clock clock) {
        this.encryptionService = encryptionService;
        this.transactionService = transactionService;
        this.profileRepository = profileRepository;
        this.clock = clock;
    }

    /**
     * Encrypts customer PII strictly outside @Transactional and persists the encrypted vault record.
     */
    public ProfileLookupResponse createProfile(CreateProfileRequest request) {
        Optional<CustomerProfileEntity> existing = profileRepository.findById(request.userId());
        if (existing.isPresent()) {
            log.info("Customer profile already exists for userId={}, phoneMasked={}",
                    request.userId(), existing.get().getPhoneMasked());
            return CustomerProfileTransactionService.toLookupResponse(existing.get());
        }

        // Crypto & blind hashing strictly outside @Transactional
        String phoneMasked = encryptionService.maskPhone(request.phone());
        String passportBlindHash = encryptionService.computePassportBlindHash(request.passportNumber());
        String snilsBlindHash = encryptionService.computeSnilsBlindHash(request.snils());

        PiiPayload payload = new PiiPayload(
                request.fullName(),
                request.passportNumber(),
                request.snils(),
                request.inn(),
                request.phone(),
                request.birthDate(),
                request.registrationAddress(),
                request.monthlyIncome()
        );
        EnvelopeEncryptionService.EncryptedEnvelope envelope = encryptionService.encrypt(payload);

        CustomerProfileEntity entity = new CustomerProfileEntity(
                request.userId(),
                phoneMasked,
                passportBlindHash,
                snilsBlindHash,
                envelope.encryptedPiiBlob(),
                envelope.encryptedDek(),
                envelope.iv(),
                Instant.now(clock)
        );

        CustomerProfileEntity saved = transactionService.saveProfile(entity);
        // Never log raw PII fields
        log.info("Stored encrypted PII profile for userId={}, phoneMasked={}", saved.getUserId(), saved.getPhoneMasked());
        return CustomerProfileTransactionService.toLookupResponse(saved);
    }

    /**
     * Audits the PII access inside a short DB transaction, then decrypts the envelope strictly outside @Transactional.
     */
    public DecryptedPiiResponse getDecryptedPii(UUID userId, String accessorService, String reason) {
        if (accessorService == null || accessorService.isBlank()) {
            throw new IllegalArgumentException("X-Caller-Service header is required for PII access");
        }
        String effectiveReason = (reason == null || reason.isBlank()) ? "INTERNAL_SERVICE_READ" : reason;

        // Short Tx: read ciphertext + durably insert audit log
        CustomerProfileEntity entity = transactionService.loadProfileAndWriteAudit(
                userId, accessorService.trim(), effectiveReason.trim());

        // Crypto strictly outside @Transactional
        PiiPayload payload = encryptionService.decrypt(
                entity.getEncryptedPiiBlob(),
                entity.getEncryptedDek(),
                entity.getIv()
        );

        log.info("Decrypted PII profile for userId={} accessed by service={} reason={}",
                userId, accessorService, effectiveReason);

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

    /**
     * Performs O(1) lookup via HMAC-SHA256 blind index without decrypting any PII blob.
     */
    public ProfileLookupResponse lookup(String passport, String snils) {
        if (passport != null && !passport.isBlank()) {
            String blindHash = encryptionService.computePassportBlindHash(passport);
            log.info("Performing O(1) passport blind-index lookup");
            return transactionService.findByPassportBlindHash(blindHash);
        }
        if (snils != null && !snils.isBlank()) {
            String blindHash = encryptionService.computeSnilsBlindHash(snils);
            log.info("Performing O(1) SNILS blind-index lookup");
            return transactionService.findBySnilsBlindHash(blindHash);
        }
        throw new IllegalArgumentException("Either passport or snils query parameter must be provided");
    }

    public List<PiiAuditLogResponse> getAuditLogs(UUID userId) {
        return transactionService.getAuditLogs(userId);
    }
}
