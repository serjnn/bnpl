package com.bnpl.bki.controller;

import com.bnpl.bki.domain.ExportStatus;
import com.bnpl.bki.dto.BkiExportRunResponse;
import com.bnpl.bki.dto.BkiQueueItemResponse;
import com.bnpl.bki.dto.CreditReportRequest;
import com.bnpl.bki.dto.CreditReportResponse;
import com.bnpl.bki.service.BkiBatchExportJob;
import com.bnpl.bki.service.BkiQueueTransactionService;
import com.bnpl.bki.service.MockBkiCreditReportService;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Validated
@RestController
public class BkiController {

    private static final Logger log = LoggerFactory.getLogger(BkiController.class);

    private final MockBkiCreditReportService creditReportService;
    private final BkiBatchExportJob batchExportJob;
    private final BkiQueueTransactionService queueTransactionService;
    private final Executor bkiExportExecutor;

    public BkiController(MockBkiCreditReportService creditReportService,
                         BkiBatchExportJob batchExportJob,
                         BkiQueueTransactionService queueTransactionService,
                         @Qualifier("bkiExportExecutor") Executor bkiExportExecutor) {
        this.creditReportService = creditReportService;
        this.batchExportJob = batchExportJob;
        this.queueTransactionService = queueTransactionService;
        this.bkiExportExecutor = bkiExportExecutor;
    }

    @PostMapping("/internal/v1/bki/credit-report")
    public ResponseEntity<CreditReportResponse> getCreditReport(@Valid @RequestBody CreditReportRequest request) {
        return ResponseEntity.ok(creditReportService.generateCreditReport(request));
    }

    @PostMapping("/v1/bki/export/run")
    public ResponseEntity<BkiExportRunResponse> triggerExport() {
        CompletableFuture.runAsync(() -> {
            try {
                batchExportJob.executeBatchExport();
            } catch (Exception e) {
                log.error("Async BKI export job failed: {}", e.getMessage(), e);
            }
        }, bkiExportExecutor);
        return ResponseEntity.accepted().body(new BkiExportRunResponse("ACCEPTED", 0, 0, List.of()));
    }

    @GetMapping("/v1/bki/queue")
    public ResponseEntity<List<BkiQueueItemResponse>> getQueue(
            @RequestParam(required = false) ExportStatus status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant lastCreatedAt,
            @RequestParam(required = false) UUID lastId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return ResponseEntity.ok(queueTransactionService.listQueue(status, lastCreatedAt, lastId, limit));
    }
}
