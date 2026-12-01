package com.bnpl.pii.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

public record PiiPayload(
        String fullName,
        String passportNumber,
        String snils,
        String inn,
        String phone,
        LocalDate birthDate,
        String registrationAddress,
        BigDecimal monthlyIncome
) {}
