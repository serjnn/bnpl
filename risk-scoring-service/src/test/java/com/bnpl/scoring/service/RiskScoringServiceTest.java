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
import com.bnpl.scoring.repository.CardStopListRepository;
import com.bnpl.scoring.repository.CustomerExposureRepository;
import com.bnpl.scoring.repository.ProcessedEventRepository;
import com.bnpl.scoring.repository.ScoringDecisionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RiskScoringServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private ScoringDecisionRepository decisionRepository;

    @Mock
    private CardStopListRepository stopListRepository;

    @Mock
    private CustomerExposureRepository exposureRepository;

    @Mock
    private ProcessedEventRepository processedEventRepository;

    @Mock
    private VelocityCheckService velocityCheckService;

    @Mock
    private BkiReportCacheService bkiCacheService;

    @Mock
    private BkiGatewayClient bkiGatewayClient;

    @Mock
    private CustomerProfileClient customerProfileClient;

    private RiskScoringService scoringService;

    @BeforeEach
    void setUp() {
        ScoringProperties properties = new ScoringProperties(
                new BigDecimal("50000.00"),
                new BigDecimal("0.50"),
                24,
                600,
                5,
                "http://localhost:8086",
                "http://localhost:8085",
                1200,
                800
        );
        RiskScoringTransactionService txService = new RiskScoringTransactionService(
                decisionRepository, stopListRepository, exposureRepository, processedEventRepository, FIXED_CLOCK);
        scoringService = new RiskScoringService(
                txService, velocityCheckService, bkiCacheService, bkiGatewayClient, customerProfileClient, properties, FIXED_CLOCK);

        lenient().when(decisionRepository.findByOrderId(any())).thenReturn(Optional.empty());
        lenient().when(stopListRepository.findByCardBlindHashAndActiveTrue(anyString())).thenReturn(Optional.empty());
        lenient().when(exposureRepository.findById(any())).thenReturn(Optional.empty());
        lenient().when(velocityCheckService.checkAndIncrement(any(), anyString()))
                .thenReturn(new VelocityCheckService.VelocityResult(1, 1, false));
        lenient().when(decisionRepository.save(any(ScoringDecisionEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void shouldApproveFastTrackOrderWithoutCallingBki() {
        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25000.00"), "hash_card_1"
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.track()).isEqualTo(ScoringTrack.FAST_TRACK);
        assertThat(resp.decision()).isEqualTo(ScoringDecision.APPROVED);
        assertThat(resp.pdnRatio()).isNull();
        verify(bkiGatewayClient, never()).fetchCreditReport(any(), anyString());
    }

    @Test
    void shouldEscalateToHeavyTrackWhenCumulativeExposureReachesThreshold() {
        UUID userId = UUID.randomUUID();
        String passport = "4510123456";
        String hashPrefix = BkiReportCacheService.passportKeyHash(userId, passport);

        when(exposureRepository.findById(userId)).thenReturn(Optional.of(
                new com.bnpl.scoring.domain.CustomerExposureEntity(userId, new BigDecimal("25000.00"), FIXED_CLOCK.instant())));
        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(Optional.of(
                new CustomerPiiDto(userId, "Ivan", passport, new BigDecimal("200000.00"))));
        when(bkiCacheService.getCachedReport(userId, hashPrefix)).thenReturn(Optional.of(
                new BkiCreditReportDto(UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("10000.00"), 750, 1, 0, Instant.now())));

        ScoringEvaluateRequest structuringReq = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("30000.00"), "hash_structuring"
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(structuringReq);

        // 25,000 active + 30,000 new = 55,000 >= 50,000 -> escalated to HEAVY_TRACK
        assertThat(resp.track()).isEqualTo(ScoringTrack.HEAVY_TRACK);
        assertThat(resp.decision()).isEqualTo(ScoringDecision.APPROVED);
        verify(customerProfileClient).fetchCustomerPii(userId);
    }

    @Test
    void shouldRejectStopListedCardImmediately() {
        when(stopListRepository.findByCardBlindHashAndActiveTrue("hash_fraud"))
                .thenReturn(Optional.of(new CardStopListEntity("hash_fraud", "STOLEN_CARD", Instant.now())));

        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10000.00"), "hash_fraud"
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.decision()).isEqualTo(ScoringDecision.REJECTED);
        assertThat(resp.rejectionReason()).contains("CARD_IN_STOP_LIST");
        verify(velocityCheckService, never()).checkAndIncrement(any(), anyString());
    }

    @Test
    void shouldFailClosedWhenVelocityStoreIsUnavailable() {
        when(velocityCheckService.checkAndIncrement(any(), anyString()))
                .thenThrow(new VelocityUnavailableException("Redis down", new RuntimeException("timeout")));

        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10000.00"), "hash_ok"
        );

        assertThatThrownBy(() -> scoringService.evaluate(req))
                .isInstanceOf(VelocityUnavailableException.class);
        verify(decisionRepository, never()).save(any());
    }

    @Test
    void shouldIncludeNewBnplBurdenInRegulatoryPdnCalculation() {
        UUID userId = UUID.randomUUID();
        String passport = "45109999";
        String hashPrefix = BkiReportCacheService.passportKeyHash(userId, passport);

        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(Optional.of(
                new CustomerPiiDto(userId, "Pavel", passport, new BigDecimal("100000.00"))));
        when(bkiCacheService.getCachedReport(userId, hashPrefix)).thenReturn(Optional.empty());
        when(bkiCacheService.acquireFetchLock(userId, hashPrefix)).thenReturn("lock-1");
        when(bkiGatewayClient.fetchCreditReport(userId, passport)).thenReturn(new BkiCreditReportDto(
                UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("30000.00"), 680, 2, 0, Instant.now()
        ));

        // 30,000 external BKI + (50,000 / 2 = 25,000 new BNPL burden) = 55,000 / 100,000 = 0.5500 > 0.50
        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("50000.00"), "hash_ok"
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.track()).isEqualTo(ScoringTrack.HEAVY_TRACK);
        assertThat(resp.decision()).isEqualTo(ScoringDecision.REJECTED);
        assertThat(resp.pdnRatio()).isEqualByComparingTo("0.5500");
        assertThat(resp.rejectionReason()).isEqualTo("PDN_EXCEEDS_50_PERCENT");
        verify(bkiCacheService).cacheReport(eq(userId), eq(hashPrefix), any(BkiCreditReportDto.class));
    }

    @Test
    void shouldUseCachedBkiReportWithPassportHashKeyWithoutCallingPaidBkiGateway() {
        UUID userId = UUID.randomUUID();
        String passport = "4510123456";
        String hashPrefix = BkiReportCacheService.passportKeyHash(userId, passport);
        BkiCreditReportDto cached = new BkiCreditReportDto(
                UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("15000.00"), 760, 1, 0, Instant.now()
        );

        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(Optional.of(
                new CustomerPiiDto(userId, "Olga", passport, new BigDecimal("120000.00"))));
        when(bkiCacheService.getCachedReport(userId, hashPrefix)).thenReturn(Optional.of(cached));

        // (15,000 + 60,000 / 2 = 45,000) / 120,000 = 0.3750
        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("60000.00"), "hash_ok"
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.track()).isEqualTo(ScoringTrack.HEAVY_TRACK);
        assertThat(resp.decision()).isEqualTo(ScoringDecision.APPROVED);
        assertThat(resp.pdnRatio()).isEqualByComparingTo("0.3750");
        assertThat(resp.bkiCacheHit()).isTrue();
        verify(bkiGatewayClient, never()).fetchCreditReport(any(), anyString());
    }

    @Test
    void shouldClampExtremePdnRatioWithoutNumericOverflow() {
        UUID userId = UUID.randomUUID();
        String passport = "45109999";
        String hashPrefix = BkiReportCacheService.passportKeyHash(userId, passport);

        when(customerProfileClient.fetchCustomerPii(userId)).thenReturn(Optional.of(
                new CustomerPiiDto(userId, "Low Income", passport, new BigDecimal("1.00"))));
        when(bkiCacheService.getCachedReport(userId, hashPrefix)).thenReturn(Optional.of(
                new BkiCreditReportDto(UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("500000.00"), 600, 1, 0, Instant.now())));

        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("80000.00"), "hash_clamp"
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.decision()).isEqualTo(ScoringDecision.REJECTED);
        assertThat(resp.pdnRatio()).isEqualByComparingTo("99999.9999");
    }
}
