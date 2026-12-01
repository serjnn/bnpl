package com.bnpl.scoring.dto;

import com.bnpl.scoring.domain.ScoringDecision;
import com.bnpl.scoring.domain.ScoringTrack;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ScoringEvaluateResponse(
        UUID decisionId,
        UUID orderId,
        UUID userId,
        BigDecimal orderAmount,
        ScoringTrack track,
        BigDecimal pdnRatio,
        int score,
        ScoringDecision decision,
        String rejectionReason,
        boolean bkiCacheHit,
        Instant createdAt
) {}
