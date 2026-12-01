package com.bnpl.bki.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record CreditReportResponse(
        UUID reportId,
        UUID userId,
        String bureauCode,
        BigDecimal totalMonthlyObligations,
        int creditScore,
        int activeLoansCount,
        int overdueCount,
        Instant generatedAt
) {}
