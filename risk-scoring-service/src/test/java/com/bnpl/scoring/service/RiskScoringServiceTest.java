package com.bnpl.scoring.service;

import com.bnpl.scoring.client.BkiGatewayClient;
import com.bnpl.scoring.client.CustomerProfileClient;
import com.bnpl.scoring.config.ScoringProperties;
import com.bnpl.scoring.domain.CardStopListEntity;
import com.bnpl.scoring.domain.ScoringDecision;
import com.bnpl.scoring.domain.ScoringDecisionEntity;
import com.bnpl.scoring.domain.ScoringTrack;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import com.bnpl.scoring.dto.ScoringEvaluateRequest;
import com.bnpl.scoring.dto.ScoringEvaluateResponse;
import com.bnpl.scoring.repository.CardStopListRepository;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
        RiskScoringTransactionService txService = new RiskScoringTransactionService(decisionRepository, stopListRepository, FIXED_CLOCK);
        scoringService = new RiskScoringService(
                txService, velocityCheckService, bkiCacheService, bkiGatewayClient, customerProfileClient, properties, FIXED_CLOCK);

        lenient().when(decisionRepository.findByOrderId(any())).thenReturn(Optional.empty());
        lenient().when(stopListRepository.findById(anyString())).thenReturn(Optional.empty());
        lenient().when(velocityCheckService.checkAndIncrement(any(), anyString()))
                .thenReturn(new VelocityCheckService.VelocityResult(1, 1, false));
        lenient().when(decisionRepository.save(any(ScoringDecisionEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void shouldApproveFastTrackOrderWithoutCallingBki() {
        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25000.00"),
                "hash_card_1", null, null
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.track()).isEqualTo(ScoringTrack.FAST_TRACK);
        assertThat(resp.decision()).isEqualTo(ScoringDecision.APPROVED);
        assertThat(resp.pdnRatio()).isNull();
        verify(bkiGatewayClient, never()).fetchCreditReport(any(), anyString());
    }

    @Test
    void shouldRejectStopListedCardImmediately() {
        when(stopListRepository.findById("hash_fraud"))
                .thenReturn(Optional.of(new CardStopListEntity("hash_fraud", "STOLEN_CARD", Instant.now())));

        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10000.00"),
                "hash_fraud", null, null
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.decision()).isEqualTo(ScoringDecision.REJECTED);
        assertThat(resp.rejectionReason()).contains("CARD_IN_STOP_LIST");
        verify(velocityCheckService, never()).checkAndIncrement(any(), anyString());
    }

    @Test
    void shouldRejectHeavyTrackWhenPdnExceeds50Percent() {
        UUID userId = UUID.randomUUID();
        when(bkiCacheService.getCachedReport(userId)).thenReturn(Optional.empty());
        when(bkiGatewayClient.fetchCreditReport(userId, "45109999")).thenReturn(new BkiCreditReportDto(
                UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("90000.00"), 620, 4, 0, Instant.now()
        ));

        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("60000.00"),
                "hash_ok", "45109999", new BigDecimal("100000.00")
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.track()).isEqualTo(ScoringTrack.HEAVY_TRACK);
        assertThat(resp.decision()).isEqualTo(ScoringDecision.REJECTED);
        assertThat(resp.pdnRatio()).isEqualByComparingTo("0.90");
        assertThat(resp.rejectionReason()).isEqualTo("PDN_EXCEEDS_50_PERCENT");
        verify(bkiCacheService).cacheReport(any(), any());
    }

    @Test
    void shouldUseCachedBkiReportWithoutCallingPaidBkiGateway() {
        UUID userId = UUID.randomUUID();
        BkiCreditReportDto cached = new BkiCreditReportDto(
                UUID.randomUUID(), userId, "NBKI_MOCK", new BigDecimal("15000.00"), 760, 1, 0, Instant.now()
        );
        when(bkiCacheService.getCachedReport(userId)).thenReturn(Optional.of(cached));

        ScoringEvaluateRequest req = new ScoringEvaluateRequest(
                UUID.randomUUID(), userId, new BigDecimal("75000.00"),
                "hash_ok", "4510123456", new BigDecimal("100000.00")
        );

        ScoringEvaluateResponse resp = scoringService.evaluate(req);

        assertThat(resp.track()).isEqualTo(ScoringTrack.HEAVY_TRACK);
        assertThat(resp.decision()).isEqualTo(ScoringDecision.APPROVED);
        assertThat(resp.pdnRatio()).isEqualByComparingTo("0.15");
        assertThat(resp.bkiCacheHit()).isTrue();
        verify(bkiGatewayClient, never()).fetchCreditReport(any(), anyString());
    }
}
