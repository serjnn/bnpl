package com.bnpl.bki.controller;

import com.bnpl.bki.dto.BkiExportRunResponse;
import com.bnpl.bki.dto.BkiQueueItemResponse;
import com.bnpl.bki.dto.CreditReportRequest;
import com.bnpl.bki.dto.CreditReportResponse;
import com.bnpl.bki.service.BkiBatchExportJob;
import com.bnpl.bki.service.BkiQueueTransactionService;
import com.bnpl.bki.service.MockBkiCreditReportService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class BkiController {

    private final MockBkiCreditReportService creditReportService;
    private final BkiBatchExportJob batchExportJob;
    private final BkiQueueTransactionService queueTransactionService;

    public BkiController(MockBkiCreditReportService creditReportService,
                         BkiBatchExportJob batchExportJob,
                         BkiQueueTransactionService queueTransactionService) {
        this.creditReportService = creditReportService;
        this.batchExportJob = batchExportJob;
        this.queueTransactionService = queueTransactionService;
    }

    @PostMapping("/internal/v1/bki/credit-report")
    public ResponseEntity<CreditReportResponse> getCreditReport(@Valid @RequestBody CreditReportRequest request) {
        return ResponseEntity.ok(creditReportService.generateCreditReport(request));
    }

    @PostMapping("/v1/bki/export/run")
    public ResponseEntity<BkiExportRunResponse> triggerExport() {
        return ResponseEntity.ok(batchExportJob.executeBatchExport());
    }

    @GetMapping("/v1/bki/queue")
    public ResponseEntity<List<BkiQueueItemResponse>> getQueue() {
        return ResponseEntity.ok(queueTransactionService.listQueue());
    }
}
