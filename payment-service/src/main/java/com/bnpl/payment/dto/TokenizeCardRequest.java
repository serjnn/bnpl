package com.bnpl.payment.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record TokenizeCardRequest(
        @NotNull UUID userId,
        @NotBlank String pan
) {}
