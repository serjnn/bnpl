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
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
    private static final BigDecimal BNPL_MONTHLY_DIVISOR = BigDecimal.valueOf(2);
    private static final BigDecimal MAX_STORABLE_PDN = new BigDecimal("99999.9999");

    private final RiskScoringTransactionService transactionService;
    private final VelocityCheckService velocityCheckService;
    private final BkiReportCacheService bkiCacheService;
    private final BkiGatewayClient bkiGatewayClient;
    private final CustomerProfileClient customerProfileClient;
    private final ScoringProperties properties;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public RiskScoringService(RiskScoringTransactionService transactionService,
                              VelocityCheckService velocityCheckService,
                              BkiReportCacheService bkiCacheService,
                              BkiGatewayClient bkiGatewayClient,
                              CustomerProfileClient customerProfileClient,
                              ScoringProperties properties,
                              Clock clock) {
        this(transactionService, velocityCheckService, bkiCacheService, bkiGatewayClient,
                customerProfileClient, properties, clock, null);
    }

    @Autowired
    public RiskScoringService(RiskScoringTransactionService transactionService,
                              VelocityCheckService velocityCheckService,
                              BkiReportCacheService bkiCacheService,
                              BkiGatewayClient bkiGatewayClient,
                              CustomerProfileClient customerProfileClient,
                              ScoringProperties properties,
                              Clock clock,
                              MeterRegistry meterRegistry) {
        this.transactionService = transactionService;
        this.velocityCheckService = velocityCheckService;
        this.bkiCacheService = bkiCacheService;
        this.bkiGatewayClient = bkiGatewayClient;
        this.customerProfileClient = customerProfileClient;
        this.properties = properties;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Evaluates BNPL underwriting rules strictly outside @Transactional:
     * 1. Idempotency check by orderId.
     * 2. Active card blind-hash stop-list check.
     * 3. Cumulative exposure check (active BNPL debt + new orderAmount >= 50,000 RUB -> HEAVY_TRACK).
     * 4. Atomic Redis sliding-window velocity check (fail-closed on Redis unavailability).
     * 5. Authoritative PII Vault KYC/income + single-flight BKI cache + regulatory PDN calculation.
     */
    public ScoringEvaluateResponse evaluate(ScoringEvaluateRequest request) {
        Optional<ScoringDecisionEntity> existing = transactionService.findExistingDecision(request.orderId());
        if (existing.isPresent()) {
            log.info("Returning idempotent scoring decision for orderId={}", request.orderId());
            return toResponse(existing.get(), false);
        }

        BigDecimal activeExposure = transactionService.getActiveExposure(request.userId());
        BigDecimal effectiveExposure = activeExposure.add(request.orderAmount());
        ScoringTrack track = effectiveExposure.compareTo(properties.heavyTrackThreshold()) >= 0
                ? ScoringTrack.HEAVY_TRACK
                : ScoringTrack.FAST_TRACK;

        Optional<CardStopListEntity> stopListed = transactionService.findActiveStopListEntry(request.cardBlindHash());
        if (stopListed.isPresent()) {
            return persistDecision(request, track, null, 100, ScoringDecision.REJECTED,
                    "CARD_IN_STOP_LIST: " + stopListed.get().getReason(), false);
        }

        VelocityCheckService.VelocityResult velocity =
                velocityCheckService.checkAndIncrement(request.userId(), request.cardBlindHash());
        if (velocity.exceeded()) {
            return persistDecision(request, track, null, 200, ScoringDecision.REJECTED,
                    "VELOCITY_LIMIT_EXCEEDED", false);
        }

        if (track == ScoringTrack.FAST_TRACK) {
            int fastScore = Math.max(600, 820 - (int) (velocity.userAttempts() * 20));
            return persistDecision(request, track, null, fastScore, ScoringDecision.APPROVED, null, false);
        }

        return evaluateHeavyTrack(request, track, activeExposure);
    }

    private ScoringEvaluateResponse evaluateHeavyTrack(ScoringEvaluateRequest request,
                                                       ScoringTrack track,
                                                       BigDecimal activeExposure) {
        Optional<CustomerPiiDto> piiOpt = customerProfileClient.fetchCustomerPii(request.userId());
        if (piiOpt.isEmpty()) {
            return persistDecision(request, track, null, 300, ScoringDecision.REJECTED,
                    "KYC_PROFILE_REQUIRED_FOR_HEAVY_TRACK", false);
        }

        CustomerPiiDto pii = piiOpt.get();
        String passportNumber = pii.passportNumber();
        BigDecimal monthlyIncome = pii.monthlyIncome();

        if (passportNumber == null || passportNumber.isBlank()
                || monthlyIncome == null || monthlyIncome.compareTo(BigDecimal.ZERO) <= 0) {
            return persistDecision(request, track, null, 300, ScoringDecision.REJECTED,
                    "MISSING_INCOME_OR_PASSPORT_FOR_PDN", false);
        }

        String passportHashPrefix = BkiReportCacheService.passportKeyHash(request.userId(), passportNumber);
        Optional<BkiCreditReportDto> cachedReport =
                bkiCacheService.getCachedReport(request.userId(), passportHashPrefix);
        boolean cacheHit = cachedReport.isPresent();
        BkiCreditReportDto report;
        if (cacheHit) {
            log.info("BKI credit report Redis cache HIT for userId={}", request.userId());
            report = cachedReport.get();
        } else {
            BkiFetchOutcome fetched = fetchWithSingleFlight(request.userId(), passportNumber, passportHashPrefix);
            report = fetched.report();
            cacheHit = fetched.cacheHit();
        }
        if (meterRegistry != null) {
            meterRegistry.counter("bnpl.bki.cache.requests", "result", cacheHit ? "hit" : "miss").increment();
        }

        // Regulatory PDN includes external BKI obligations + monthly burden of active & new BNPL orders
        BigDecimal newBnplMonthlyBurden = request.orderAmount()
                .divide(BNPL_MONTHLY_DIVISOR, 2, RoundingMode.HALF_UP);
        BigDecimal activeBnplMonthlyBurden = activeExposure
                .divide(BNPL_MONTHLY_DIVISOR, 2, RoundingMode.HALF_UP);
        BigDecimal totalMonthlyObligations = report.totalMonthlyObligations()
                .add(newBnplMonthlyBurden)
                .add(activeBnplMonthlyBurden);

        BigDecimal pdnRatio = totalMonthlyObligations.divide(monthlyIncome, 4, RoundingMode.HALF_UP);
        if (pdnRatio.compareTo(MAX_STORABLE_PDN) > 0) {
            pdnRatio = MAX_STORABLE_PDN;
        }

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

    private BkiFetchOutcome fetchWithSingleFlight(UUID userId,
                                                  String passportNumber,
                                                  String passportHashPrefix) {
        String lockToken = bkiCacheService.acquireFetchLock(userId, passportHashPrefix);
        if (lockToken != null) {
            try {
                Optional<BkiCreditReportDto> doubleCheck =
                        bkiCacheService.getCachedReport(userId, passportHashPrefix);
                if (doubleCheck.isPresent()) {
                    return new BkiFetchOutcome(doubleCheck.get(), true);
                }
                BkiCreditReportDto report = bkiGatewayClient.fetchCreditReport(userId, passportNumber);
                bkiCacheService.cacheReport(userId, passportHashPrefix, report);
                return new BkiFetchOutcome(report, false);
            } finally {
                bkiCacheService.releaseFetchLock(userId, passportHashPrefix, lockToken);
            }
        }

        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            Optional<BkiCreditReportDto> populated = bkiCacheService.getCachedReport(userId, passportHashPrefix);
            if (populated.isPresent()) {
                return new BkiFetchOutcome(populated.get(), true);
            }
        }

        BkiCreditReportDto report = bkiGatewayClient.fetchCreditReport(userId, passportNumber);
        bkiCacheService.cacheReport(userId, passportHashPrefix, report);
        return new BkiFetchOutcome(report, false);
    }

    private record BkiFetchOutcome(BkiCreditReportDto report, boolean cacheHit) {}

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
            if (meterRegistry != null) {
                meterRegistry.counter("bnpl.scoring.decisions",
                        "track", saved.getTrack().name(),
                        "decision", saved.getDecision().name()).increment();
            }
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
