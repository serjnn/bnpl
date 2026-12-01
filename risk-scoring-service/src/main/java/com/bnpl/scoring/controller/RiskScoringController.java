package com.bnpl.scoring.controller;

import com.bnpl.scoring.domain.CardStopListEntity;
import com.bnpl.scoring.dto.ScoringEvaluateRequest;
import com.bnpl.scoring.dto.ScoringEvaluateResponse;
import com.bnpl.scoring.dto.StopListRequest;
import com.bnpl.scoring.dto.StopListResponse;
import com.bnpl.scoring.service.RiskScoringService;
import com.bnpl.scoring.service.RiskScoringTransactionService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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
        return ResponseEntity.status(HttpStatus.CREATED).body(
                new StopListResponse(saved.getCardBlindHash(), saved.getReason(), saved.getCreatedAt()));
    }
}
