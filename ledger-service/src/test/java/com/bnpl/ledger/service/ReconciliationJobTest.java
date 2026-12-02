package com.bnpl.ledger.service;

import com.bnpl.ledger.client.PaymentReconciliationClient;
import com.bnpl.ledger.config.LedgerProperties;
import com.bnpl.ledger.domain.LedgerAccountCodes;
import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.domain.ReconciliationQuarantineEntity;
import com.bnpl.ledger.dto.ReconciliationRunResponse;
import com.bnpl.ledger.dto.SettledOrderSummary;
import com.bnpl.ledger.repository.JournalEntryRepository;
import com.bnpl.ledger.repository.LedgerLineRepository;
import com.bnpl.ledger.repository.LedgerLineRepository.OrderClearingSumProjection;
import com.bnpl.ledger.repository.ReconciliationQuarantineRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReconciliationJobTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private PaymentReconciliationClient paymentReconciliationClient;

    @Mock
    private LedgerLineRepository ledgerLineRepository;

    @Mock
    private JournalEntryRepository journalEntryRepository;

    @Mock
    private ReconciliationQuarantineRepository quarantineRepository;

    private ReconciliationJob reconciliationJob;

    @BeforeEach
    void setUp() {
        LedgerProperties properties = new LedgerProperties(
                new BigDecimal("0.04"),
                "http://localhost:8082",
                "0 30 2 * * ?",
                2,
                5000
        );
        ReconciliationTransactionService txService = new ReconciliationTransactionService(
                ledgerLineRepository,
                journalEntryRepository,
                quarantineRepository,
                FIXED_CLOCK
        );
        reconciliationJob = new ReconciliationJob(paymentReconciliationClient, txService, properties, FIXED_CLOCK);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldBatchReconcileQuarantineDiscrepanciesAndDetectOrphansBidirectionally() {
        UUID orderBalanced1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID orderDrift = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID orderBalanced2 = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID orphanLedgerOrder = UUID.fromString("00000000-0000-0000-0000-000000000004");
        Instant expectedAsOf = Instant.parse("2026-12-01T09:59:00Z");

        when(paymentReconciliationClient.fetchSettledOrdersBatch(null, 2, expectedAsOf))
                .thenReturn(List.of(
                        new SettledOrderSummary(orderBalanced1, new BigDecimal("50.00"), 2),
                        new SettledOrderSummary(orderDrift, new BigDecimal("25.01"), 1)
                ));
        when(paymentReconciliationClient.fetchSettledOrdersBatch(orderDrift, 2, expectedAsOf))
                .thenReturn(List.of(
                        new SettledOrderSummary(orderBalanced2, new BigDecimal("75.00"), 3)
                ));
        when(paymentReconciliationClient.fetchSettledOrdersBatch(orderBalanced2, 2, expectedAsOf))
                .thenReturn(Collections.emptyList());

        when(ledgerLineRepository.sumNetBalancesByReferenceIdsAndAccountCodeAsOf(
                eq(List.of(orderBalanced1, orderDrift)), eq(LedgerAccountCodes.ASSET_ACQUIRING_CLEARING), eq(expectedAsOf)))
                .thenReturn(List.of(
                        projection(orderBalanced1, "50.00"),
                        projection(orderDrift, "25.00")
                ));
        when(ledgerLineRepository.sumNetBalancesByReferenceIdsAndAccountCodeAsOf(
                eq(List.of(orderBalanced2)), eq(LedgerAccountCodes.ASSET_ACQUIRING_CLEARING), eq(expectedAsOf)))
                .thenReturn(List.of(projection(orderBalanced2, "75.00")));

        when(quarantineRepository.findByOrderIdInAndStatus(any(), eq(QuarantineStatus.OPEN)))
                .thenReturn(Collections.emptyList());

        // Reverse ledger -> payment sweep detects an orphan ledger clearing row not in payment-service
        when(ledgerLineRepository.findFirstClearingOrderSumsAsOf(
                eq(LedgerAccountCodes.ASSET_ACQUIRING_CLEARING), eq(expectedAsOf), any()))
                .thenReturn(List.of(projection(orphanLedgerOrder, "30.00")));
        when(ledgerLineRepository.findNextClearingOrderSumsAsOf(
                eq(LedgerAccountCodes.ASSET_ACQUIRING_CLEARING), eq(expectedAsOf), eq(orphanLedgerOrder), any()))
                .thenReturn(Collections.emptyList());
        when(paymentReconciliationClient.lookupSettledOrders(List.of(orphanLedgerOrder), expectedAsOf))
                .thenReturn(Collections.emptyList());

        when(journalEntryRepository.findFirstJournalEntryIdBatch(any())).thenReturn(Collections.emptyList());

        ReconciliationRunResponse result = reconciliationJob.executeReconciliation();

        assertThat(result.ordersChecked()).isEqualTo(3);
        assertThat(result.quarantinedCount()).isEqualTo(2);

        ArgumentCaptor<List<ReconciliationQuarantineEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(quarantineRepository, org.mockito.Mockito.times(2)).saveAll(captor.capture());

        List<ReconciliationQuarantineEntity> allQuarantined = captor.getAllValues().stream()
                .flatMap(List::stream)
                .toList();
        assertThat(allQuarantined).hasSize(2);
        assertThat(allQuarantined).anyMatch(q ->
                q.getOrderId().equals(orderDrift) && q.getReason().contains("PENNY_ROUNDING_DRIFT"));
        assertThat(allQuarantined).anyMatch(q ->
                q.getOrderId().equals(orphanLedgerOrder) && q.getReason().equals("ORPHAN_LEDGER_CLEARING_ENTRY"));
    }

    private static OrderClearingSumProjection projection(UUID orderId, String amount) {
        return new OrderClearingSumProjection() {
            @Override
            public UUID getOrderId() {
                return orderId;
            }

            @Override
            public BigDecimal getNetAmount() {
                return new BigDecimal(amount);
            }
        };
    }
}
