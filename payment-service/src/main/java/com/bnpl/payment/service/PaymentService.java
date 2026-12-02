package com.bnpl.payment.service;

import com.bnpl.common.crypto.CardUtils;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.payment.client.AcquiringBankClient;
import com.bnpl.payment.config.PaymentProperties;
import com.bnpl.payment.domain.PaymentIntentEntity;
import com.bnpl.payment.domain.PaymentMethodEntity;
import com.bnpl.payment.dto.ChargeRequest;
import com.bnpl.payment.dto.ChargeResponse;
import com.bnpl.payment.dto.MockBankChargeRequest;
import com.bnpl.payment.dto.MockBankChargeResponse;
import com.bnpl.payment.dto.TokenizeCardRequest;
import com.bnpl.payment.dto.TokenizeCardResponse;
import com.bnpl.payment.dto.WebhookRequest;
import com.bnpl.payment.exception.IdempotencyMismatchException;
import com.bnpl.payment.exception.PaymentInProgressException;
import com.bnpl.payment.exception.PaymentIntentNotFoundException;
import com.bnpl.payment.repository.PaymentIntentRepository;
import com.bnpl.payment.repository.PaymentMethodRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private record ResolvedCard(String cardMask, String cardToken, String cardBlindHash) {}

    private final PaymentIntentRepository paymentIntentRepository;
    private final PaymentMethodRepository paymentMethodRepository;
    private final PaymentTransactionService transactionService;
    private final AcquiringBankClient acquiringBankClient;
    private final IdempotencyService idempotencyService;
    private final PaymentProperties paymentProperties;

    public PaymentService(PaymentIntentRepository paymentIntentRepository,
                          PaymentMethodRepository paymentMethodRepository,
                          PaymentTransactionService transactionService,
                          AcquiringBankClient acquiringBankClient,
                          IdempotencyService idempotencyService,
                          PaymentProperties paymentProperties) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.paymentMethodRepository = paymentMethodRepository;
        this.transactionService = transactionService;
        this.acquiringBankClient = acquiringBankClient;
        this.idempotencyService = idempotencyService;
        this.paymentProperties = paymentProperties;
    }

    public TokenizeCardResponse tokenizeCard(TokenizeCardRequest request) {
        String cardMask = CardUtils.maskCard(request.pan());
        String cardBlindHash = CardUtils.calculateBlindHash(request.pan(), paymentProperties.blindIndexPepper());
        String cardToken = CardUtils.generateCardToken();

        PaymentMethodEntity saved = transactionService.registerTokenizedPaymentMethod(
                cardToken, request.userId(), cardMask, cardBlindHash);
        return new TokenizeCardResponse(
                saved.getCardToken(), saved.getUserId(), saved.getCardMask(), saved.getCardBlindHash());
    }

    public Optional<TokenizeCardResponse> resolveCardToken(String cardToken) {
        return paymentMethodRepository.findById(cardToken)
                .map(pm -> new TokenizeCardResponse(
                        pm.getCardToken(), pm.getUserId(), pm.getCardMask(), pm.getCardBlindHash()))
                .or(() -> paymentIntentRepository.findFirstByCardTokenOrderByCreatedAtDesc(cardToken)
                        .map(pi -> new TokenizeCardResponse(
                                pi.getCardToken(), pi.getUserId(), pi.getCardMask(), pi.getCardBlindHash())));
    }

    /**
     * Executes the charge flow with strict transaction isolation, fail-closed Redis Lua locking,
     * request payload hash verification, and no caching of non-terminal states.
     */
    public ChargeResponse processCharge(ChargeRequest request) {
        String idempotencyKey = request.idempotencyKey();
        ResolvedCard resolvedCard = resolveCard(request);
        String requestHash = computeRequestHash(request, resolvedCard.cardBlindHash());

        Optional<IdempotencyService.CachedPaymentEntry> cachedOpt = idempotencyService.getCachedEntry(idempotencyKey);
        if (cachedOpt.isPresent()) {
            IdempotencyService.CachedPaymentEntry cached = cachedOpt.get();
            verifyRequestHashMatch(idempotencyKey, cached.requestHash(), requestHash);
            log.info("Returning cached terminal response for idempotency key: {}", idempotencyKey);
            return cached.response();
        }

        Optional<ChargeResponse> dbExisting = checkExistingIntent(idempotencyKey, requestHash);
        if (dbExisting.isPresent()) {
            return dbExisting.get();
        }

        Optional<String> lockTokenOpt = idempotencyService.acquireLock(idempotencyKey);
        if (lockTokenOpt.isEmpty()) {
            return checkExistingIntent(idempotencyKey, requestHash)
                    .orElseThrow(() -> new PaymentInProgressException(
                            "Payment already in progress for idempotency key: " + idempotencyKey));
        }

        String lockToken = lockTokenOpt.get();
        try {
            // Re-check DB after acquiring lock in case another worker finished right before we acquired
            Optional<ChargeResponse> rechecked = checkExistingIntent(idempotencyKey, requestHash);
            if (rechecked.isPresent()) {
                return rechecked.get();
            }

            UUID intentId = UUID.randomUUID();
            try {
                transactionService.createInitialPaymentIntent(
                        intentId,
                        request,
                        requestHash,
                        resolvedCard.cardMask(),
                        resolvedCard.cardToken(),
                        resolvedCard.cardBlindHash()
                );
            } catch (DataIntegrityViolationException e) {
                log.info("Concurrent DB unique key collision for idempotencyKey={}, re-reading intent", idempotencyKey);
                return checkExistingIntent(idempotencyKey, requestHash)
                        .orElseThrow(() -> new PaymentInProgressException(
                                "Payment already in progress for idempotency key: " + idempotencyKey));
            }

            MockBankChargeRequest bankRequest = new MockBankChargeRequest(
                    resolvedCard.cardMask(), request.amount(), intentId.toString());
            AcquiringBankClient.AcquiringOutcome outcome = acquiringBankClient.charge(bankRequest);

            PaymentIntentEntity finalizedEntity = transactionService.finalizePaymentIntentOutcome(intentId, outcome);
            ChargeResponse chargeResponse = ChargeResponse.fromEntity(finalizedEntity);

            if (chargeResponse.status() == PaymentStatus.SUCCEEDED
                    || chargeResponse.status() == PaymentStatus.FAILED) {
                idempotencyService.saveTerminalResponse(idempotencyKey, requestHash, chargeResponse, lockToken);
            }
            return chargeResponse;
        } finally {
            idempotencyService.releaseLock(idempotencyKey, lockToken);
        }
    }

    public void processWebhook(WebhookRequest webhook) {
        transactionService.finalizeFromWebhook(webhook)
                .ifPresent(idempotencyService::evictCachedResponse);
    }

    public PaymentIntentEntity finalizePaymentIntent(UUID intentId, MockBankChargeResponse bankResponse) {
        PaymentIntentEntity updated = transactionService.finalizePaymentIntent(intentId, bankResponse);
        idempotencyService.evictCachedResponse(updated.getIdempotencyKey());
        return updated;
    }

    public ChargeResponse voidPayment(UUID intentId, String reason) {
        PaymentIntentEntity intent = paymentIntentRepository.findById(intentId)
                .orElseThrow(() -> new PaymentIntentNotFoundException("Payment intent not found: " + intentId));

        if (intent.getStatus() == PaymentStatus.SUCCEEDED && intent.getExternalTxId() != null) {
            acquiringBankClient.voidTransaction(intent.getExternalTxId(), reason);
        }

        PaymentIntentEntity voided = transactionService.voidPaymentIntent(intentId, reason);
        idempotencyService.evictCachedResponse(voided.getIdempotencyKey());
        return ChargeResponse.fromEntity(voided);
    }

    private Optional<ChargeResponse> checkExistingIntent(String idempotencyKey, String requestHash) {
        Optional<PaymentIntentEntity> existingOpt = paymentIntentRepository.findByIdempotencyKey(idempotencyKey);
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        PaymentIntentEntity intent = existingOpt.get();
        verifyRequestHashMatch(idempotencyKey, intent.getRequestHash(), requestHash);

        if (intent.getStatus() == PaymentStatus.PROCESSING) {
            throw new PaymentInProgressException(
                    "Payment already in progress for idempotency key: " + idempotencyKey);
        }

        ChargeResponse response = ChargeResponse.fromEntity(intent);
        if (intent.getStatus() == PaymentStatus.SUCCEEDED || intent.getStatus() == PaymentStatus.FAILED) {
            idempotencyService.saveTerminalResponse(idempotencyKey, requestHash, response, null);
        }
        return Optional.of(response);
    }

    private ResolvedCard resolveCard(ChargeRequest request) {
        if (request.pan() != null && !request.pan().isBlank()) {
            String cardMask = CardUtils.maskCard(request.pan());
            String cardToken = (request.cardToken() != null && !request.cardToken().isBlank())
                    ? request.cardToken()
                    : CardUtils.generateCardToken();
            String cardBlindHash = CardUtils.calculateBlindHash(
                    request.pan(), paymentProperties.blindIndexPepper());
            return new ResolvedCard(cardMask, cardToken, cardBlindHash);
        }

        String token = request.cardToken();
        TokenizeCardResponse existing = resolveCardToken(token)
                .orElseThrow(() -> new IllegalArgumentException("Unknown cardToken: " + token));
        return new ResolvedCard(existing.cardMask(), existing.cardToken(), existing.cardBlindHash());
    }

    private static void verifyRequestHashMatch(String idempotencyKey, String storedHash, String incomingHash) {
        if (storedHash != null && !storedHash.equals(incomingHash)) {
            throw new IdempotencyMismatchException(
                    "Idempotency key '" + idempotencyKey + "' reused with mismatched payment parameters");
        }
    }

    static String computeRequestHash(ChargeRequest request, String cardBlindHash) {
        String canonical = String.join("|",
                request.orderId().toString(),
                request.userId().toString(),
                request.installmentId() != null ? request.installmentId().toString() : "",
                request.amount().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                request.currency(),
                cardBlindHash
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
