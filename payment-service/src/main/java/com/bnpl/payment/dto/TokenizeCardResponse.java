package com.bnpl.payment.dto;

import java.util.UUID;

public record TokenizeCardResponse(
        String cardToken,
        UUID userId,
        String cardMask,
        String cardBlindHash
) {}
