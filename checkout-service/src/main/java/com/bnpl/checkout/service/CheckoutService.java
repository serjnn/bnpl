package com.bnpl.checkout.service;

import com.bnpl.checkout.client.PaymentServiceClient;
import com.bnpl.checkout.client.RiskScoringClient;
import com.bnpl.checkout.config.CheckoutProperties;
import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.checkout.dto.CheckoutRequest;
import com.bnpl.checkout.dto.CheckoutResponse;
import com.bnpl.common.crypto.CardUtils;
import com.bnpl.common.money.InstallmentPlanCalculator;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    private final CheckoutTransactionService transactionService;
    private final PaymentServiceClient paymentServiceClient;
    private final RiskScoringClient riskScoringClient;
    private final CheckoutProperties checkoutProperties;
    private final MeterRegistry meterRegistry;

    public CheckoutService(CheckoutTransactionService transactionService,
                           PaymentServiceClient paymentServiceClient,
                           RiskScoringClient riskScoringClient,
                           CheckoutProperties checkoutProperties) {
        this(transactionService, paymentServiceClient, riskScoringClient, checkoutProperties, null);
    }

    @Autowired
    public CheckoutService(CheckoutTransactionService transactionService,
                           PaymentServiceClient paymentServiceClient,
                           RiskScoringClient riskScoringClient,
                           CheckoutProperties checkoutProperties,
                           MeterRegistry meterRegistry) {
        this.transactionService = transactionService;
        this.paymentServiceClient = paymentServiceClient;
        this.riskScoringClient = riskScoringClient;
        this.checkoutProperties = checkoutProperties;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Executes the checkout flow with strict transaction isolation:
     * 1. Short Tx: Atomically claim merchantOrderId via INSERT ON CONFLICT DO NOTHING (PAYMENT_PROCESSING).
     * 2. STRICTLY OUTSIDE Tx: Resolve card blind hash (tokenized or edge PAN) + call risk-scoring-service.
     * 3. STRICTLY OUTSIDE Tx: Call payment-service synchronously for 1st share (25%).
     * 4. Short Tx: Finalize order (AUTHORIZED / PAYMENT_UNKNOWN / REJECTED) + atomic Outbox write.
     */
    public CheckoutResponse checkout(CheckoutRequest request) {
        BigDecimal firstShare = InstallmentPlanCalculator.calculateFirstShare(request.totalAmount());
        String requestHash = computeRequestHash(request);

        // STEP 1 (Short Atomic Tx): Claim idempotency or return existing order / 409 / 422
        UUID candidateOrderId = UUID.randomUUID();
        CheckoutTransactionService.ClaimOrderResult claim =
                transactionService.claimOrGetOrder(candidateOrderId, request, requestHash);
        if (!claim.claimed()) {
            log.info("Order with merchantOrderId {} already exists with status {}",
                    request.merchantOrderId(), claim.order().getStatus());
            return CheckoutResponse.fromEntity(claim.order());
        }

        UUID orderId = claim.order().getId();
        boolean useToken = request.paymentMethodToken() != null && !request.paymentMethodToken().isBlank();

        // STEP 2 (STRICTLY OUTSIDE TRANSACTION): Resolve PCI-safe blind hash + synchronous risk scoring
        String cardBlindHash;
        if (useToken) {
            PaymentServiceClient.TokenMetadata tokenMeta = paymentServiceClient
                    .resolveToken(request.paymentMethodToken())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Unknown paymentMethodToken: " + request.paymentMethodToken()));
            cardBlindHash = tokenMeta.cardBlindHash();
        } else {
            cardBlindHash = CardUtils.calculateBlindHash(request.pan(), checkoutProperties.blindIndexPepper());
        }

        RiskScoringClient.ScoringResult scoringResult = riskScoringClient.evaluate(
                orderId, request.userId(), request.totalAmount(), cardBlindHash);

        if (!"APPROVED".equalsIgnoreCase(scoringResult.decision())) {
            log.warn("Order {} rejected by risk-scoring-service: track={}, reason={}",
                    orderId, scoringResult.track(), scoringResult.rejectionReason());
            BnplOrderEntity rejectedOrder = transactionService.finalizeOrder(
                    orderId, null, scoringResult.rejectionReason());
            recordCheckoutOutcome(rejectedOrder.getStatus().name());
            return CheckoutResponse.fromEntity(rejectedOrder);
        }

        // STEP 3 (STRICTLY OUTSIDE TRANSACTION): Synchronous call to payment-service (zero DB connection held)
        String idempotencyKey = "checkout-" + orderId;
        PaymentServiceClient.PaymentResult paymentResult = useToken
                ? paymentServiceClient.chargeFirstShareWithToken(
                        orderId, request.userId(), firstShare, request.paymentMethodToken(), idempotencyKey)
                : paymentServiceClient.chargeFirstShare(
                        orderId, request.userId(), firstShare, request.pan(), idempotencyKey);

        // STEP 4 (Short Atomic Tx): Finalize AUTHORIZED / PAYMENT_UNKNOWN / REJECTED + Outbox
        BnplOrderEntity finalizedOrder = transactionService.finalizeOrder(
                orderId, paymentResult, paymentResult.failureCode());
        recordCheckoutOutcome(finalizedOrder.getStatus().name());
        return CheckoutResponse.fromEntity(finalizedOrder);
    }

    private void recordCheckoutOutcome(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter("bnpl.checkout.outcomes", "outcome", outcome).increment();
        }
    }

    static String computeRequestHash(CheckoutRequest request) {
        String canonical = String.join("|",
                request.userId().toString(),
                request.merchantOrderId(),
                request.totalAmount().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                request.currency()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
