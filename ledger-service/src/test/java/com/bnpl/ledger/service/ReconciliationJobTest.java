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
import java.util.Optional;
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
        reconciliationJob = new ReconciliationJob(paymentReconciliationClient, txService, properties);
    }

    @Test
    void shouldQuarantineOnlyDiscrepantOrdersAndContinueProcessingBatch() {
        UUID orderBalanced1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID orderDrift = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID orderBalanced2 = UUID.fromString("00000000-0000-0000-0000-000000000003");

        when(paymentReconciliationClient.fetchSettledOrdersBatch(null, 2))
                .thenReturn(List.of(
                        new SettledOrderSummary(orderBalanced1, new BigDecimal("50.00"), 2),
                        new SettledOrderSummary(orderDrift, new BigDecimal("25.01"), 1)
                ));
        when(paymentReconciliationClient.fetchSettledOrdersBatch(orderDrift, 2))
                .thenReturn(List.of(
                        new SettledOrderSummary(orderBalanced2, new BigDecimal("75.00"), 3)
                ));
        when(paymentReconciliationClient.fetchSettledOrdersBatch(orderBalanced2, 2))
                .thenReturn(Collections.emptyList());

        when(ledgerLineRepository.sumNetBalanceByReferenceIdAndAccountCode(orderBalanced1, LedgerAccountCodes.ASSET_ACQUIRING_CLEARING))
                .thenReturn(new BigDecimal("50.00"));
        when(ledgerLineRepository.sumNetBalanceByReferenceIdAndAccountCode(orderDrift, LedgerAccountCodes.ASSET_ACQUIRING_CLEARING))
                .thenReturn(new BigDecimal("25.00"));
        when(ledgerLineRepository.sumNetBalanceByReferenceIdAndAccountCode(orderBalanced2, LedgerAccountCodes.ASSET_ACQUIRING_CLEARING))
                .thenReturn(new BigDecimal("75.00"));

        when(quarantineRepository.findFirstByOrderIdAndStatus(orderDrift, QuarantineStatus.OPEN))
                .thenReturn(Optional.empty());
        when(journalEntryRepository.findFirstJournalEntryIdBatch(any())).thenReturn(Collections.emptyList());

        ReconciliationRunResponse result = reconciliationJob.executeReconciliation();

        assertThat(result.ordersChecked()).isEqualTo(3);
        assertThat(result.quarantinedCount()).isEqualTo(1);

        ArgumentCaptor<ReconciliationQuarantineEntity> captor =
                ArgumentCaptor.forClass(ReconciliationQuarantineEntity.class);
        verify(quarantineRepository).save(captor.capture());

        ReconciliationQuarantineEntity quarantined = captor.getValue();
        assertThat(quarantined.getOrderId()).isEqualTo(orderDrift);
        assertThat(quarantined.getExpectedAmount()).isEqualByComparingTo("25.01");
        assertThat(quarantined.getActualAmount()).isEqualByComparingTo("25.00");
        assertThat(quarantined.getReason()).contains("PENNY_ROUNDING_DRIFT");
        assertThat(quarantined.getStatus()).isEqualTo(QuarantineStatus.OPEN);
    }
}
