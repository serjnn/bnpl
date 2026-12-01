package com.bnpl.scoring.dto;

import java.time.Instant;

public record StopListResponse(
        String cardBlindHash,
        String reason,
        Instant createdAt
) {}
