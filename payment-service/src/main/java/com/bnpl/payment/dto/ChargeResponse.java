package com.bnpl.payment.dto;

import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.payment.domain.PaymentIntentEntity;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ChargeResponse(
        UUID paymentIntentId,
        UUID orderId,
        UUID userId,
        UUID installmentId,
        Integer installmentNumber,
        BigDecimal amount,
        String currency,
        PaymentStatus status,
        String externalTxId,
        String failureCode,
        String failureReason,
        String cardMask,
        String cardToken,
        Instant createdAt
) {
    public ChargeResponse(UUID paymentIntentId,
                          UUID orderId,
                          UUID userId,
                          UUID installmentId,
                          Integer installmentNumber,
                          BigDecimal amount,
                          String currency,
                          PaymentStatus status,
                          String externalTxId,
                          String cardMask,
                          String cardToken,
                          Instant createdAt) {
        this(paymentIntentId, orderId, userId, installmentId, installmentNumber, amount, currency,
                status, externalTxId, null, null, cardMask, cardToken, createdAt);
    }

    public static ChargeResponse fromEntity(PaymentIntentEntity entity) {
        return new ChargeResponse(
                entity.getId(),
                entity.getOrderId(),
                entity.getUserId(),
                entity.getInstallmentId(),
                entity.getInstallmentNumber(),
                entity.getAmount(),
                entity.getCurrency(),
                entity.getStatus(),
                entity.getExternalTxId(),
                entity.getFailureCode(),
                entity.getFailureReason(),
                entity.getCardMask(),
                entity.getCardToken(),
                entity.getCreatedAt()
        );
    }
}
