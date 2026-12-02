package com.bnpl.ledger.service;

import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.ledger.config.LedgerProperties;
import com.bnpl.ledger.domain.AccountType;
import com.bnpl.ledger.domain.DuplicateReversalException;
import com.bnpl.ledger.domain.EntryStatus;
import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.domain.LedgerAccountCodes;
import com.bnpl.ledger.domain.LedgerAccountEntity;
import com.bnpl.ledger.domain.LedgerLineEntity;
import com.bnpl.ledger.domain.LineDirection;
import com.bnpl.ledger.domain.UnbalancedJournalEntryException;
import com.bnpl.ledger.repository.JournalEntryRepository;
import com.bnpl.ledger.repository.LedgerAccountRepository;
import com.bnpl.ledger.repository.LedgerLineRepository;
import com.bnpl.ledger.repository.ProcessedEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DoubleEntryLedgerServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private LedgerAccountRepository accountRepository;

    @Mock
    private JournalEntryRepository journalEntryRepository;

    @Mock
    private LedgerLineRepository ledgerLineRepository;

    @Mock
    private ProcessedEventRepository processedEventRepository;

    private DoubleEntryLedgerService ledgerService;

    private LedgerAccountEntity receivables;
    private LedgerAccountEntity merchantPayable;
    private LedgerAccountEntity mdrFee;
    private LedgerAccountEntity acquiringClearing;

    @BeforeEach
    void setUp() {
        LedgerProperties properties = new LedgerProperties(
                new BigDecimal("0.04"),
                "http://localhost:8082",
                "0 30 2 * * ?",
                50,
                5000
        );
        ledgerService = new DoubleEntryLedgerService(
                accountRepository,
                journalEntryRepository,
                ledgerLineRepository,
                processedEventRepository,
                properties,
                FIXED_CLOCK
        );

        receivables = new LedgerAccountEntity(UUID.randomUUID(), LedgerAccountCodes.ASSET_RECEIVABLES, AccountType.ASSET);
        merchantPayable = new LedgerAccountEntity(UUID.randomUUID(), LedgerAccountCodes.LIABILITY_MERCHANT_PAYABLE, AccountType.LIABILITY);
        mdrFee = new LedgerAccountEntity(UUID.randomUUID(), LedgerAccountCodes.REVENUE_MDR_FEE, AccountType.REVENUE);
        acquiringClearing = new LedgerAccountEntity(UUID.randomUUID(), LedgerAccountCodes.ASSET_ACQUIRING_CLEARING, AccountType.ASSET);

        lenient().when(accountRepository.findAll())
                .thenReturn(List.of(receivables, merchantPayable, mdrFee, acquiringClearing));
        lenient().when(journalEntryRepository.saveAndFlush(any(JournalEntryEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void shouldRejectUnbalancedJournalEntry() {
        UUID orderId = UUID.randomUUID();
        List<DoubleEntryLedgerService.PostingLine> unbalanced = List.of(
                new DoubleEntryLedgerService.PostingLine(LedgerAccountCodes.ASSET_RECEIVABLES, LineDirection.DEBIT, new BigDecimal("100.00")),
                new DoubleEntryLedgerService.PostingLine(LedgerAccountCodes.LIABILITY_MERCHANT_PAYABLE, LineDirection.CREDIT, new BigDecimal("99.99"))
        );

        assertThatThrownBy(() -> ledgerService.postJournalEntry(orderId, "MANUAL", EntryStatus.POSTED, unbalanced))
                .isInstanceOf(UnbalancedJournalEntryException.class)
                .hasMessageContaining("Double-entry invariant violated");

        verify(journalEntryRepository, never()).save(any());
    }

    @Test
    void shouldRejectZeroOrNegativeAmounts() {
        UUID orderId = UUID.randomUUID();
        List<DoubleEntryLedgerService.PostingLine> zeroLines = List.of(
                new DoubleEntryLedgerService.PostingLine(LedgerAccountCodes.ASSET_RECEIVABLES, LineDirection.DEBIT, BigDecimal.ZERO),
                new DoubleEntryLedgerService.PostingLine(LedgerAccountCodes.LIABILITY_MERCHANT_PAYABLE, LineDirection.CREDIT, BigDecimal.ZERO)
        );

        assertThatThrownBy(() -> ledgerService.postJournalEntry(orderId, "MANUAL", EntryStatus.POSTED, zeroLines))
                .isInstanceOf(UnbalancedJournalEntryException.class)
                .hasMessageContaining("strictly positive");
    }

    @Test
    void shouldRecordPennyExactMdrForOrderAuthorized() {
        UUID eventId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        OrderAuthorizedEvent event = new OrderAuthorizedEvent(
                eventId, orderId, UUID.randomUUID(), "M-10013", new BigDecimal("100.13"), "RUB", "tok_123", Instant.now(FIXED_CLOCK)
        );

        when(processedEventRepository.claimEvent(any(UUID.class), any(Instant.class))).thenReturn(1);

        JournalEntryEntity entry = ledgerService.recordOrderAuthorized(eventId, event);

        assertThat(entry).isNotNull();
        assertThat(entry.getStatus()).isEqualTo(EntryStatus.POSTED);
        assertThat(entry.getLines()).hasSize(3);

        BigDecimal debitTotal = sumByDirection(entry.getLines(), LineDirection.DEBIT);
        BigDecimal creditTotal = sumByDirection(entry.getLines(), LineDirection.CREDIT);
        assertThat(debitTotal).isEqualByComparingTo("100.13");
        assertThat(creditTotal).isEqualByComparingTo("100.13");

        assertThat(amountForAccount(entry.getLines(), LedgerAccountCodes.ASSET_RECEIVABLES))
                .isEqualByComparingTo("100.13");
        assertThat(amountForAccount(entry.getLines(), LedgerAccountCodes.LIABILITY_MERCHANT_PAYABLE))
                .isEqualByComparingTo("96.12");
        assertThat(amountForAccount(entry.getLines(), LedgerAccountCodes.REVENUE_MDR_FEE))
                .isEqualByComparingTo("4.01");
    }

    @Test
    void shouldRecordPaymentSettledClearingEntryAndDeduplicateReplay() {
        UUID eventId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        PaymentSettledEvent event = new PaymentSettledEvent(
                eventId, UUID.randomUUID(), orderId, UUID.randomUUID(), null, 1,
                new BigDecimal("25.00"), "RUB", "tx_abc", Instant.now(FIXED_CLOCK)
        );

        when(processedEventRepository.claimEvent(any(UUID.class), any(Instant.class)))
                .thenReturn(1)
                .thenReturn(0);

        JournalEntryEntity first = ledgerService.recordPaymentSettled(eventId, event);
        JournalEntryEntity duplicate = ledgerService.recordPaymentSettled(eventId, event);

        assertThat(first).isNotNull();
        assertThat(duplicate).isNull();
        assertThat(first.getLines()).hasSize(2);
        assertThat(amountForAccount(first.getLines(), LedgerAccountCodes.ASSET_ACQUIRING_CLEARING))
                .isEqualByComparingTo("25.00");
        assertThat(amountForAccount(first.getLines(), LedgerAccountCodes.ASSET_RECEIVABLES))
                .isEqualByComparingTo("25.00");
    }

    @Test
    void shouldCreateCompensatingReversedEntryWithoutMutatingOriginal() {
        UUID entryId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        JournalEntryEntity original = new JournalEntryEntity(
                entryId, orderId, "PAYMENT_SETTLED", EntryStatus.POSTED, Instant.now(FIXED_CLOCK)
        );
        original.addLine(new LedgerLineEntity(UUID.randomUUID(), acquiringClearing, LineDirection.DEBIT, new BigDecimal("25.00")));
        original.addLine(new LedgerLineEntity(UUID.randomUUID(), receivables, LineDirection.CREDIT, new BigDecimal("25.00")));

        when(journalEntryRepository.findByIdWithLines(entryId)).thenReturn(Optional.of(original));
        when(journalEntryRepository.existsByReversedEntryId(entryId)).thenReturn(false).thenReturn(true);

        JournalEntryEntity reversal = ledgerService.reverseJournalEntry(entryId);

        assertThat(original.getStatus()).isEqualTo(EntryStatus.POSTED);
        assertThat(reversal.getId()).isNotEqualTo(original.getId());
        assertThat(reversal.getStatus()).isEqualTo(EntryStatus.REVERSED);
        assertThat(reversal.getReversedEntryId()).isEqualTo(entryId);
        assertThat(reversal.getEventType()).isEqualTo("REVERSAL_PAYMENT_SETTLED");
        assertThat(reversal.getLines()).hasSize(2);
        assertThat(reversal.getLines().get(0).getDirection()).isEqualTo(LineDirection.CREDIT);
        assertThat(reversal.getLines().get(1).getDirection()).isEqualTo(LineDirection.DEBIT);

        assertThatThrownBy(() -> ledgerService.reverseJournalEntry(entryId))
                .isInstanceOf(DuplicateReversalException.class);
    }

    private BigDecimal sumByDirection(List<LedgerLineEntity> lines, LineDirection direction) {
        return lines.stream()
                .filter(l -> l.getDirection() == direction)
                .map(LedgerLineEntity::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal amountForAccount(List<LedgerLineEntity> lines, String accountCode) {
        return lines.stream()
                .filter(l -> l.getAccount().getCode().equals(accountCode))
                .map(LedgerLineEntity::getAmount)
                .findFirst()
                .orElseThrow();
    }
}
