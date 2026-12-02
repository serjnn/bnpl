package com.bnpl.bki.dto;

import com.bnpl.bki.domain.BkiEventType;
import com.bnpl.bki.domain.ExportStatus;

import java.time.Instant;
import java.util.UUID;

public record BkiQueueItemResponse(
        UUID id,
        UUID contractId,
        UUID userId,
        BkiEventType eventType,
        ExportStatus status,
        int retryCount,
        Instant nextAttemptAt,
        UUID exportBatchId,
        String gostDigest,
        Instant exportedAt,
        Instant createdAt
) {}
