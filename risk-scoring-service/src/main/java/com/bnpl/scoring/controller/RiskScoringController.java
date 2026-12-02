package com.bnpl.scoring.controller;

import com.bnpl.scoring.domain.CardStopListEntity;
import com.bnpl.scoring.dto.ScoringEvaluateRequest;
import com.bnpl.scoring.dto.ScoringEvaluateResponse;
import com.bnpl.scoring.dto.StopListRequest;
import com.bnpl.scoring.dto.StopListResponse;
import com.bnpl.scoring.service.RiskScoringService;
import com.bnpl.scoring.service.RiskScoringTransactionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

@Validated
@RestController
@RequestMapping("/v1/scoring")
public class RiskScoringController {

    private final RiskScoringService scoringService;
    private final RiskScoringTransactionService transactionService;

    public RiskScoringController(RiskScoringService scoringService,
                                 RiskScoringTransactionService transactionService) {
        this.scoringService = scoringService;
        this.transactionService = transactionService;
    }

    @PostMapping("/evaluate")
    public ResponseEntity<ScoringEvaluateResponse> evaluate(@Valid @RequestBody ScoringEvaluateRequest request) {
        return ResponseEntity.ok(scoringService.evaluate(request));
    }

    @PostMapping("/stop-list")
    public ResponseEntity<StopListResponse> addStopList(@Valid @RequestBody StopListRequest request) {
        CardStopListEntity saved = transactionService.addToStopList(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(RiskScoringTransactionService.toStopListResponse(saved));
    }

    @DeleteMapping("/stop-list/{cardBlindHash}")
    public ResponseEntity<Void> removeStopList(@PathVariable String cardBlindHash) {
        transactionService.removeFromStopList(cardBlindHash);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/stop-list")
    public ResponseEntity<List<StopListResponse>> listStopList(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant lastCreatedAt,
            @RequestParam(required = false) String lastHash,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return ResponseEntity.ok(transactionService.listActiveStopList(lastCreatedAt, lastHash, limit));
    }
}
