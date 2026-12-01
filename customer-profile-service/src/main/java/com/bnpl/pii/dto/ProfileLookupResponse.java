package com.bnpl.pii.dto;

import java.time.Instant;
import java.util.UUID;

public record ProfileLookupResponse(
        UUID userId,
        String phoneMasked,
        String passportBlindHash,
        String snilsBlindHash,
        Instant createdAt
) {}
