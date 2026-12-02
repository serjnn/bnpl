package com.bnpl.common.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Single source of truth for BNPL 4-installment financial math shared by checkout-service and schedule-service.
 *
 * <p>FINTECH-CRITICAL: Uses {@link RoundingMode#DOWN} for shares 1..3 and places any remainder
 * (0..3 kopeks) on share 4 so {@code share4 >= share1 > 0} and {@code share1 + share2 + share3 + share4 == totalAmount}
 * holds without negative or zero final installments.
 */
public final class InstallmentPlanCalculator {

    public static final BigDecimal MINIMUM_ORDER_AMOUNT = new BigDecimal("4.00");
    public static final String DEFAULT_CURRENCY = "RUB";
    private static final BigDecimal INSTALLMENT_COUNT = BigDecimal.valueOf(4);
    private static final BigDecimal THREE = BigDecimal.valueOf(3);

    public record InstallmentPlan(
            BigDecimal totalAmount,
            BigDecimal share1,
            BigDecimal share2,
            BigDecimal share3,
            BigDecimal share4
    ) {
        public BigDecimal remainingDebtAfterFirstShare() {
            return totalAmount.subtract(share1);
        }
    }

    private InstallmentPlanCalculator() {}

    public static InstallmentPlan calculate(BigDecimal totalAmount) {
        Objects.requireNonNull(totalAmount, "totalAmount must not be null");
        if (totalAmount.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("totalAmount must have at most 2 decimal places");
        }
        BigDecimal normalizedTotal = totalAmount.setScale(2, RoundingMode.UNNECESSARY);
        if (normalizedTotal.compareTo(MINIMUM_ORDER_AMOUNT) < 0) {
            throw new IllegalArgumentException(
                    "totalAmount must be at least " + MINIMUM_ORDER_AMOUNT + " " + DEFAULT_CURRENCY
            );
        }

        BigDecimal standardShare = normalizedTotal.divide(INSTALLMENT_COUNT, 2, RoundingMode.DOWN);
        BigDecimal share4 = normalizedTotal.subtract(standardShare.multiply(THREE));
        return new InstallmentPlan(normalizedTotal, standardShare, standardShare, standardShare, share4);
    }

    public static BigDecimal calculateFirstShare(BigDecimal totalAmount) {
        return calculate(totalAmount).share1();
    }
}
