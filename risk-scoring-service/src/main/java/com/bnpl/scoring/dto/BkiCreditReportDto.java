package com.bnpl.scoring.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record BkiCreditReportDto(
        UUID reportId,
        UUID userId,
        String bureauCode,
        BigDecimal totalMonthlyObligations,
        int creditScore,
        int activeLoansCount,
        int overdueCount,
        Instant generatedAt
) {}
