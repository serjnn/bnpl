package com.bnpl.checkout.service;

import com.bnpl.checkout.client.PaymentServiceClient;
import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.common.enums.PaymentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Recovers orders stuck in {@code PAYMENT_UNKNOWN} after ambiguous payment-service timeouts/5xx
 * by inquiring payment-service strictly outside DB transactions and either finalizing AUTHORIZED
 * or voiding expired ghost charges.
 */
@Service
public class CheckoutPaymentRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutPaymentRecoveryService.class);

    private final CheckoutTransactionService transactionService;
    private final PaymentServiceClient paymentServiceClient;
    private final Clock clock;
    private final Duration recoveryWindow;
    private final int batchSize;

    public CheckoutPaymentRecoveryService(
            CheckoutTransactionService transactionService,
            PaymentServiceClient paymentServiceClient,
            Clock clock,
            @Value("${bnpl.checkout.recovery-window-seconds:900}") long recoveryWindowSeconds,
            @Value("${bnpl.checkout.recovery-batch-size:50}") int batchSize) {
        this.transactionService = transactionService;
        this.paymentServiceClient = paymentServiceClient;
        this.clock = clock;
        this.recoveryWindow = Duration.ofSeconds(recoveryWindowSeconds);
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${bnpl.checkout.recovery-interval-ms:15000}")
    public int recoverUnknownPayments() {
        Instant now = Instant.now(clock);
        Instant lastCreatedAt = null;
        UUID lastId = null;
        int recoveredCount = 0;

        while (true) {
            List<BnplOrderEntity> batch = transactionService.loadPaymentUnknownBatch(lastCreatedAt, lastId, batchSize);
            if (batch.isEmpty()) {
                break;
            }

            for (BnplOrderEntity order : batch) {
                lastCreatedAt = order.getCreatedAt();
                lastId = order.getId();
                if (recoverSingleOrder(order, now)) {
                    recoveredCount++;
                }
            }
        }
        return recoveredCount;
    }

    private boolean recoverSingleOrder(BnplOrderEntity order, Instant now) {
        String idempotencyKey = "checkout-" + order.getId();
        boolean expired = Duration.between(order.getCreatedAt(), now).compareTo(recoveryWindow) > 0;

        try {
            Optional<PaymentServiceClient.PaymentResult> paymentOpt =
                    paymentServiceClient.findByIdempotencyKey(idempotencyKey);

            if (paymentOpt.isEmpty()) {
                if (Duration.between(order.getCreatedAt(), now).compareTo(Duration.ofMinutes(2)) > 0) {
                    transactionService.finalizeOrder(order.getId(), null, "PAYMENT_INTENT_NOT_FOUND");
                    return true;
                }
                return false;
            }

            PaymentServiceClient.PaymentResult payment = paymentOpt.get();
            if (payment.status() == PaymentStatus.SUCCEEDED) {
                if (!expired) {
                    transactionService.finalizeOrder(order.getId(), payment, null);
                    log.info("Recovered PAYMENT_UNKNOWN order {} as AUTHORIZED via payment inquiry", order.getId());
                } else {
                    paymentServiceClient.voidPayment(payment.paymentIntentId(), "CHECKOUT_RECOVERY_EXPIRED");
                    transactionService.finalizeOrder(order.getId(), null, "CHECKOUT_EXPIRED_VOIDED");
                    log.warn("Voided expired ghost charge {} for PAYMENT_UNKNOWN order {}",
                            payment.paymentIntentId(), order.getId());
                }
                return true;
            }

            if (payment.status() == PaymentStatus.FAILED) {
                transactionService.finalizeOrder(
                        order.getId(),
                        payment,
                        payment.failureCode() != null ? payment.failureCode() : "PAYMENT_FAILED_CONFIRMED"
                );
                return true;
            }

            // Still PROCESSING / UNKNOWN — if recovery window elapsed, void and reject
            if (expired && payment.paymentIntentId() != null) {
                paymentServiceClient.voidPayment(payment.paymentIntentId(), "CHECKOUT_RECOVERY_EXPIRED");
                transactionService.finalizeOrder(order.getId(), null, "CHECKOUT_EXPIRED_VOIDED");
                return true;
            }
            return false;
        } catch (Exception e) {
            log.warn("Failed to recover PAYMENT_UNKNOWN order {}: {}", order.getId(), e.getMessage());
            return false;
        }
    }
}
