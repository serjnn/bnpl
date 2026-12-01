package com.bnpl.bki.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record CustomerPiiResponse(
        UUID userId,
        String fullName,
        String passportNumber,
        String snils,
        String inn,
        String phone,
        String phoneMasked,
        LocalDate birthDate,
        String registrationAddress,
        BigDecimal monthlyIncome,
        Instant createdAt
) {}
