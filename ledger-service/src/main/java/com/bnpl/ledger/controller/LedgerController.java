package com.bnpl.ledger.controller;

import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.dto.AccountBalanceResponse;
import com.bnpl.ledger.dto.JournalEntryResponse;
import com.bnpl.ledger.dto.QuarantineItemResponse;
import com.bnpl.ledger.dto.ResolveQuarantineRequest;
import com.bnpl.ledger.service.DoubleEntryLedgerService;
import com.bnpl.ledger.service.ReconciliationJob;
import com.bnpl.ledger.service.ReconciliationTransactionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Validated
@RestController
@RequestMapping("/v1/ledger")
public class LedgerController {

    private static final Logger log = LoggerFactory.getLogger(LedgerController.class);

    private final DoubleEntryLedgerService ledgerService;
    private final ReconciliationJob reconciliationJob;
    private final ReconciliationTransactionService reconciliationTransactionService;
    private final Executor reconciliationExecutor;

    public LedgerController(DoubleEntryLedgerService ledgerService,
                            ReconciliationJob reconciliationJob,
                            ReconciliationTransactionService reconciliationTransactionService,
                            @Qualifier("reconciliationExecutor") Executor reconciliationExecutor) {
        this.ledgerService = ledgerService;
        this.reconciliationJob = reconciliationJob;
        this.reconciliationTransactionService = reconciliationTransactionService;
        this.reconciliationExecutor = reconciliationExecutor;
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
    public ResponseEntity<List<QuarantineItemResponse>> getQuarantines(
            @RequestParam(defaultValue = "OPEN") QuarantineStatus status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant lastCreatedAt,
            @RequestParam(required = false) UUID lastId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return ResponseEntity.ok(
                reconciliationTransactionService.getQuarantines(status, lastCreatedAt, lastId, limit));
    }

    @PatchMapping("/quarantine/{id}/resolve")
    public ResponseEntity<QuarantineItemResponse> resolveQuarantine(
            @PathVariable UUID id,
            @Valid @RequestBody ResolveQuarantineRequest request) {
        return ResponseEntity.ok(reconciliationTransactionService.resolveQuarantine(id, request));
    }

    @PostMapping("/reconciliation/run")
    public ResponseEntity<Map<String, String>> triggerReconciliation() {
        CompletableFuture.runAsync(() -> {
            try {
                reconciliationJob.executeReconciliation();
            } catch (Exception e) {
                log.error("Async reconciliation job failed: {}", e.getMessage(), e);
            }
        }, reconciliationExecutor);
        return ResponseEntity.accepted().body(Map.of(
                "status", "ACCEPTED",
                "message", "Ledger reconciliation job scheduled asynchronously"
        ));
    }

    @PostMapping("/entries/{entryId}/reverse")
    public ResponseEntity<JournalEntryResponse> reverseEntry(@PathVariable UUID entryId) {
        JournalEntryEntity reversed = ledgerService.reverseJournalEntry(entryId);
        return ResponseEntity.ok(DoubleEntryLedgerService.toResponse(reversed));
    }
}
