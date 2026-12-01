package com.bnpl.pii.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

public record CreateProfileRequest(
        @NotNull UUID userId,
        @NotBlank String fullName,
        @NotBlank @Pattern(regexp = "^[0-9A-Za-z\\s-]{6,20}$", message = "Invalid passport format") String passportNumber,
        @NotBlank @Pattern(regexp = "^[0-9\\s-]{11,14}$", message = "Invalid SNILS format") String snils,
        @Pattern(regexp = "^[0-9]{10,12}$", message = "INN must be 10 or 12 digits") String inn,
        @NotBlank @Pattern(regexp = "^\\+?[0-9\\s()-]{10,18}$", message = "Invalid phone format") String phone,
        @NotNull LocalDate birthDate,
        @NotBlank String registrationAddress,
        @NotNull @Positive BigDecimal monthlyIncome
) {}
