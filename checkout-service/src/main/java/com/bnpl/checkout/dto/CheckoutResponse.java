package com.bnpl.checkout.dto;

import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.common.enums.OrderStatus;
import com.bnpl.common.money.InstallmentPlanCalculator;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record CheckoutResponse(
        UUID orderId,
        String merchantOrderId,
        UUID userId,
        BigDecimal totalAmount,
        BigDecimal firstShareAmount,
        String currency,
        OrderStatus status,
        UUID paymentIntentId,
        String paymentExternalTxId,
        String cardToken,
        String rejectionReason,
        Instant createdAt
) {
    public static CheckoutResponse fromEntity(BnplOrderEntity entity) {
        BigDecimal firstShare = InstallmentPlanCalculator.calculateFirstShare(entity.getTotalAmount());
        return new CheckoutResponse(
                entity.getId(),
                entity.getMerchantOrderId(),
                entity.getUserId(),
                entity.getTotalAmount(),
                firstShare,
                entity.getCurrency(),
                entity.getStatus(),
                entity.getPaymentIntentId(),
                entity.getPaymentExternalTxId(),
                entity.getCardToken(),
                entity.getRejectionReason(),
                entity.getCreatedAt()
        );
    }
}
