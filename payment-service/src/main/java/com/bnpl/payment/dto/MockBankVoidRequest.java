package com.bnpl.payment.dto;

import jakarta.validation.constraints.NotBlank;

public record MockBankVoidRequest(
        @NotBlank String transactionId,
        @NotBlank String reason
) {}
