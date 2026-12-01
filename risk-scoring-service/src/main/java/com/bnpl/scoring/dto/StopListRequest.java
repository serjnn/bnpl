package com.bnpl.scoring.dto;

import jakarta.validation.constraints.NotBlank;

public record StopListRequest(
        @NotBlank String cardBlindHash,
        @NotBlank String reason
) {}
