package com.bnpl.ledger.controller;

import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.dto.AccountBalanceResponse;
import com.bnpl.ledger.dto.JournalEntryResponse;
import com.bnpl.ledger.dto.QuarantineItemResponse;
import com.bnpl.ledger.dto.ReconciliationRunResponse;
import com.bnpl.ledger.service.DoubleEntryLedgerService;
import com.bnpl.ledger.service.ReconciliationJob;
import com.bnpl.ledger.service.ReconciliationTransactionService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1/ledger")
public class LedgerController {

    private final DoubleEntryLedgerService ledgerService;
    private final ReconciliationJob reconciliationJob;
    private final ReconciliationTransactionService reconciliationTransactionService;

    public LedgerController(DoubleEntryLedgerService ledgerService,
                            ReconciliationJob reconciliationJob,
                            ReconciliationTransactionService reconciliationTransactionService) {
        this.ledgerService = ledgerService;
        this.reconciliationJob = reconciliationJob;
        this.reconciliationTransactionService = reconciliationTransactionService;
    }

    @GetMapping("/entries/{orderId}")
    public ResponseEntity<List<JournalEntryResponse>> getEntriesByOrderId(@PathVariable UUID orderId) {
        return ResponseEntity.ok(ledgerService.getEntriesByReferenceId(orderId));
    }

    @GetMapping("/accounts")
    public ResponseEntity<List<AccountBalanceResponse>> getAccountBalances() {
        return ResponseEntity.ok(ledgerService.getAccountBalances());
    }

    @GetMapping("/quarantine")
    public ResponseEntity<List<QuarantineItemResponse>> getOpenQuarantines() {
        return ResponseEntity.ok(reconciliationTransactionService.getOpenQuarantines());
    }

    @PostMapping("/reconciliation/run")
    public ResponseEntity<ReconciliationRunResponse> triggerReconciliation() {
        return ResponseEntity.ok(reconciliationJob.executeReconciliation());
    }

    @PostMapping("/entries/{entryId}/reverse")
    public ResponseEntity<JournalEntryResponse> reverseEntry(@PathVariable UUID entryId) {
        JournalEntryEntity reversed = ledgerService.reverseJournalEntry(entryId);
        return ResponseEntity.ok(DoubleEntryLedgerService.toResponse(reversed));
    }
}
