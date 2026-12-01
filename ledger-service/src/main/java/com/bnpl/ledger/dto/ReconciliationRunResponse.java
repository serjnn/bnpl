package com.bnpl.ledger.dto;

public record ReconciliationRunResponse(
        String status,
        int ordersChecked,
        int quarantinedCount,
        int journalEntriesAudited
) {}
