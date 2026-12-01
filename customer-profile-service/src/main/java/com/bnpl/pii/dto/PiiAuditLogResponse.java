package com.bnpl.pii.dto;

import java.time.Instant;
import java.util.UUID;

public record PiiAuditLogResponse(
        UUID id,
        UUID userId,
        String accessorService,
        String reason,
        Instant accessedAt
) {}
