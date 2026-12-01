package com.bnpl.payment.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record SettledOrderSummary(
        UUID orderId,
        BigDecimal totalSettledAmount,
        long paymentCount
) {}
