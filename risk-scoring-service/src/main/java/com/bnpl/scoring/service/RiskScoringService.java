package com.bnpl.scoring.service;

import com.bnpl.scoring.client.BkiGatewayClient;
import com.bnpl.scoring.client.CustomerProfileClient;
import com.bnpl.scoring.config.ScoringProperties;
import com.bnpl.scoring.domain.CardStopListEntity;
import com.bnpl.scoring.domain.ScoringDecision;
import com.bnpl.scoring.domain.ScoringDecisionEntity;
import com.bnpl.scoring.domain.ScoringTrack;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import com.bnpl.scoring.dto.CustomerPiiDto;
import com.bnpl.scoring.dto.ScoringEvaluateRequest;
import com.bnpl.scoring.dto.ScoringEvaluateResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class RiskScoringService {

    private static final Logger log = LoggerFactory.getLogger(RiskScoringService.class);

    private final RiskScoringTransactionService transactionService;
    private final VelocityCheckService velocityCheckService;
    private final BkiReportCacheService bkiCacheService;
    private final BkiGatewayClient bkiGatewayClient;
    private final CustomerProfileClient customerProfileClient;
    private final ScoringProperties properties;
    private final Clock clock;

    public RiskScoringService(RiskScoringTransactionService transactionService,
                              VelocityCheckService velocityCheckService,
                              BkiReportCacheService bkiCacheService,
                              BkiGatewayClient bkiGatewayClient,
                              CustomerProfileClient customerProfileClient,
                              ScoringProperties properties,
                              Clock clock) {
        this.transactionService = transactionService;
        this.velocityCheckService = velocityCheckService;
        this.bkiCacheService = bkiCacheService;
        this.bkiGatewayClient = bkiGatewayClient;
        this.customerProfileClient = customerProfileClient;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Evaluates BNPL underwriting rules with strict transaction isolation:
     * 1. Fast Track (< 50,000 RUB): card blind-hash stop-list + Redis velocity + internal rules.
     * 2. Heavy Track (>= 50,000 RUB): mandatory BKI credit report (Redis 24h cached) + PDN <= 50% rule.
     * All external HTTP and Redis I/O run strictly outside @Transactional blocks.
     */
    public ScoringEvaluateResponse evaluate(ScoringEvaluateRequest request) {
        Optional<ScoringDecisionEntity> existing = transactionService.findExistingDecision(request.orderId());
        if (existing.isPresent()) {
            log.info("Returning idempotent scoring decision for orderId={}", request.orderId());
            return toResponse(existing.get(), false);
        }

        ScoringTrack track = request.orderAmount().compareTo(properties.heavyTrackThreshold()) >= 0
                ? ScoringTrack.HEAVY_TRACK
                : ScoringTrack.FAST_TRACK;

        // 1. Card blind-hash stop-list check
        Optional<CardStopListEntity> stopListed = transactionService.findStopListEntry(request.cardBlindHash());
        if (stopListed.isPresent()) {
            return persistDecision(request, track, null, 100, ScoringDecision.REJECTED,
                    "CARD_IN_STOP_LIST: " + stopListed.get().getReason(), false);
        }

        // 2. Redis velocity anti-fraud check
        VelocityCheckService.VelocityResult velocity =
                velocityCheckService.checkAndIncrement(request.userId(), request.cardBlindHash());
        if (velocity.exceeded()) {
            return persistDecision(request, track, null, 200, ScoringDecision.REJECTED,
                    "VELOCITY_LIMIT_EXCEEDED", false);
        }

        // 3. Fast Track (< 50,000 RUB)
        if (track == ScoringTrack.FAST_TRACK) {
            int fastScore = Math.max(600, 820 - (int) (velocity.userAttempts() * 20));
            return persistDecision(request, track, null, fastScore, ScoringDecision.APPROVED, null, false);
        }

        // 4. Heavy Track (>= 50,000 RUB) — strictly outside @Transactional
        return evaluateHeavyTrack(request, track);
    }

    private ScoringEvaluateResponse evaluateHeavyTrack(ScoringEvaluateRequest request, ScoringTrack track) {
        String passportNumber = request.passportNumber();
        BigDecimal monthlyIncome = request.monthlyIncome();

        if (passportNumber == null || passportNumber.isBlank() || monthlyIncome == null) {
            Optional<CustomerPiiDto> piiOpt = customerProfileClient.fetchCustomerPii(request.userId());
            if (piiOpt.isEmpty()) {
                return persistDecision(request, track, null, 300, ScoringDecision.REJECTED,
                        "KYC_PROFILE_REQUIRED_FOR_HEAVY_TRACK", false);
            }
            CustomerPiiDto pii = piiOpt.get();
            if (passportNumber == null || passportNumber.isBlank()) {
                passportNumber = pii.passportNumber();
            }
            if (monthlyIncome == null) {
                monthlyIncome = pii.monthlyIncome();
            }
        }

        if (passportNumber == null || passportNumber.isBlank()
                || monthlyIncome == null || monthlyIncome.compareTo(BigDecimal.ZERO) <= 0) {
            return persistDecision(request, track, null, 300, ScoringDecision.REJECTED,
                    "MISSING_INCOME_OR_PASSPORT_FOR_PDN", false);
        }

        // FINTECH-CRITICAL: Paid API Protection — read BKI report from Redis 24h cache first
        // to avoid paying duplicate credit bureau fees on repeated checkout attempts.
        Optional<BkiCreditReportDto> cachedReport = bkiCacheService.getCachedReport(request.userId());
        boolean cacheHit = cachedReport.isPresent();
        BkiCreditReportDto report;
        if (cacheHit) {
            log.info("BKI credit report Redis cache HIT for userId={}", request.userId());
            report = cachedReport.get();
        } else {
            report = bkiGatewayClient.fetchCreditReport(request.userId(), passportNumber);
            bkiCacheService.cacheReport(request.userId(), report);
        }

        // FINTECH-CRITICAL: Regulatory PDN enforcement for orders >= 50,000 RUB — reject when
        // totalMonthlyObligations / monthlyIncome exceeds 50% (0.50) or active BKI delinquency exists.
        BigDecimal pdnRatio = report.totalMonthlyObligations()
                .divide(monthlyIncome, 2, RoundingMode.HALF_UP);

        if (report.overdueCount() > 0) {
            return persistDecision(request, track, pdnRatio, report.creditScore(), ScoringDecision.REJECTED,
                    "ACTIVE_BKI_DELINQUENCY", cacheHit);
        }

        if (pdnRatio.compareTo(properties.maxPdnRatio()) > 0) {
            return persistDecision(request, track, pdnRatio, 450, ScoringDecision.REJECTED,
                    "PDN_EXCEEDS_50_PERCENT", cacheHit);
        }

        return persistDecision(request, track, pdnRatio, report.creditScore(), ScoringDecision.APPROVED, null, cacheHit);
    }

    private ScoringEvaluateResponse persistDecision(ScoringEvaluateRequest request,
                                                    ScoringTrack track,
                                                    BigDecimal pdnRatio,
                                                    int score,
                                                    ScoringDecision decision,
                                                    String rejectionReason,
                                                    boolean cacheHit) {
        ScoringDecisionEntity entity = new ScoringDecisionEntity(
                UUID.randomUUID(),
                request.orderId(),
                request.userId(),
                request.orderAmount().setScale(2, RoundingMode.HALF_UP),
                track,
                pdnRatio,
                score,
                decision,
                rejectionReason,
                Instant.now(clock)
        );

        try {
            ScoringDecisionEntity saved = transactionService.saveDecision(entity);
            log.info("Scoring decision orderId={} track={} decision={} pdnRatio={} reason={} bkiCacheHit={}",
                    saved.getOrderId(), saved.getTrack(), saved.getDecision(),
                    saved.getPdnRatio(), saved.getRejectionReason(), cacheHit);
            return toResponse(saved, cacheHit);
        } catch (DataIntegrityViolationException e) {
            ScoringDecisionEntity existing = transactionService.findExistingDecision(request.orderId())
                    .orElseThrow(() -> e);
            return toResponse(existing, cacheHit);
        }
    }

    private static ScoringEvaluateResponse toResponse(ScoringDecisionEntity entity, boolean cacheHit) {
        return new ScoringEvaluateResponse(
                entity.getId(),
                entity.getOrderId(),
                entity.getUserId(),
                entity.getOrderAmount(),
                entity.getTrack(),
                entity.getPdnRatio(),
                entity.getScore(),
                entity.getDecision(),
                entity.getRejectionReason(),
                cacheHit,
                entity.getCreatedAt()
        );
    }
}
