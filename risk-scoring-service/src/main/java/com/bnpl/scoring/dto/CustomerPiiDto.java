package com.bnpl.scoring.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record CustomerPiiDto(
        UUID userId,
        String fullName,
        String passportNumber,
        BigDecimal monthlyIncome
) {}
