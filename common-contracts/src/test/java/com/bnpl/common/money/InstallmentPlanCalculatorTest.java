package com.bnpl.common.money;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InstallmentPlanCalculatorTest {

    @Test
    void shouldSplitExactAmountEvenly() {
        InstallmentPlanCalculator.InstallmentPlan plan =
                InstallmentPlanCalculator.calculate(new BigDecimal("100.00"));

        assertThat(plan.share1()).isEqualByComparingTo("25.00");
        assertThat(plan.share2()).isEqualByComparingTo("25.00");
        assertThat(plan.share3()).isEqualByComparingTo("25.00");
        assertThat(plan.share4()).isEqualByComparingTo("25.00");
        assertThat(plan.remainingDebtAfterFirstShare()).isEqualByComparingTo("75.00");
    }

    @Test
    void shouldUseRoundingDownForFirstThreeSharesAndPutRemainderOnFourthShare() {
        InstallmentPlanCalculator.InstallmentPlan plan =
                InstallmentPlanCalculator.calculate(new BigDecimal("100.03"));

        assertThat(plan.share1()).isEqualByComparingTo("25.00");
        assertThat(plan.share2()).isEqualByComparingTo("25.00");
        assertThat(plan.share3()).isEqualByComparingTo("25.00");
        assertThat(plan.share4()).isEqualByComparingTo("25.03");
        assertThat(plan.share1().add(plan.share2()).add(plan.share3()).add(plan.share4()))
                .isEqualByComparingTo("100.03");
    }

    @Test
    void shouldRejectAmountsBelowMinimumOrWithTooManyDecimals() {
        assertThatThrownBy(() -> InstallmentPlanCalculator.calculate(new BigDecimal("3.99")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InstallmentPlanCalculator.calculate(new BigDecimal("0.02")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InstallmentPlanCalculator.calculate(new BigDecimal("100.005")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
