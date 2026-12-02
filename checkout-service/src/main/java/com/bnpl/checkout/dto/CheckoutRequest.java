package com.bnpl.checkout.dto;

import com.bnpl.common.crypto.CardUtils;
import com.bnpl.common.money.InstallmentPlanCalculator;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

public record CheckoutRequest(
        @NotNull UUID userId,
        @NotBlank @Size(max = 128) String merchantOrderId,
        @NotNull @DecimalMin("4.00") @Digits(integer = 17, fraction = 2) BigDecimal totalAmount,
        @Pattern(regexp = "RUB", message = "Only RUB currency is supported") String currency,
        @Size(max = 128) String paymentMethodToken,
        String pan
) {
    public CheckoutRequest {
        currency = (currency == null || currency.isBlank()) ? InstallmentPlanCalculator.DEFAULT_CURRENCY : currency;
        boolean hasToken = paymentMethodToken != null && !paymentMethodToken.isBlank();
        boolean hasPan = pan != null && !pan.isBlank();
        if (!hasToken && !hasPan) {
            throw new IllegalArgumentException("Either 'paymentMethodToken' or 'pan' must be provided");
        }
        if (hasPan) {
            CardUtils.normalizeAndValidatePan(pan);
        }
    }

    public CheckoutRequest(UUID userId, String merchantOrderId, BigDecimal totalAmount, String pan) {
        this(userId, merchantOrderId, totalAmount, InstallmentPlanCalculator.DEFAULT_CURRENCY, null, pan);
    }
}
