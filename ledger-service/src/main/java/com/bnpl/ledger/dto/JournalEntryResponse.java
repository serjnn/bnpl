package com.bnpl.ledger.dto;

import com.bnpl.ledger.domain.EntryStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record JournalEntryResponse(
        UUID id,
        UUID referenceId,
        String eventType,
        EntryStatus status,
        Instant createdAt,
        List<LedgerLineResponse> lines
) {}
