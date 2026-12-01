package com.bnpl.pii.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record DecryptedPiiResponse(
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
