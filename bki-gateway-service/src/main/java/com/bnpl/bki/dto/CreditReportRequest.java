package com.bnpl.bki.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record CreditReportRequest(
        @NotNull UUID userId,
        @NotBlank String passportNumber
) {}
