package com.bnpl.ledger.service;

import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.ledger.config.LedgerProperties;
import com.bnpl.ledger.domain.EntryStatus;
import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.domain.LedgerAccountCodes;
import com.bnpl.ledger.domain.LedgerAccountEntity;
import com.bnpl.ledger.domain.LedgerLineEntity;
import com.bnpl.ledger.domain.LineDirection;
import com.bnpl.ledger.domain.UnbalancedJournalEntryException;
import com.bnpl.ledger.dto.AccountBalanceResponse;
import com.bnpl.ledger.dto.JournalEntryResponse;
import com.bnpl.ledger.dto.LedgerLineResponse;
import com.bnpl.ledger.repository.JournalEntryRepository;
import com.bnpl.ledger.repository.LedgerAccountRepository;
import com.bnpl.ledger.repository.LedgerLineRepository;
import com.bnpl.ledger.repository.ProcessedEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class DoubleEntryLedgerService {

    private static final Logger log = LoggerFactory.getLogger(DoubleEntryLedgerService.class);

    public record PostingLine(String accountCode, LineDirection direction, BigDecimal amount) {}

    private final LedgerAccountRepository accountRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final LedgerLineRepository ledgerLineRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final LedgerProperties ledgerProperties;
    private final Clock clock;

    public DoubleEntryLedgerService(LedgerAccountRepository accountRepository,
                                    JournalEntryRepository journalEntryRepository,
                                    LedgerLineRepository ledgerLineRepository,
                                    ProcessedEventRepository processedEventRepository,
                                    LedgerProperties ledgerProperties,
                                    Clock clock) {
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.ledgerLineRepository = ledgerLineRepository;
        this.processedEventRepository = processedEventRepository;
        this.ledgerProperties = ledgerProperties;
        this.clock = clock;
    }

    /**
     * Records an ORDER_AUTHORIZED event in the General Ledger:
     * - DEBIT  ASSET_RECEIVABLES          totalAmount
     * - CREDIT LIABILITY_MERCHANT_PAYABLE totalAmount - mdrFee
     * - CREDIT REVENUE_MDR_FEE            mdrFee (4% HALF_UP)
     */
    @Transactional
    public JournalEntryEntity recordOrderAuthorized(UUID eventId, OrderAuthorizedEvent event) {
        // FINTECH-CRITICAL: Inbox / Idempotent Consumption — claimEvent atomically records eventId
        // inside the same DB transaction as the journal write, guaranteeing exactly-once accounting
        // effects despite Kafka at-least-once redeliveries.
        if (processedEventRepository.claimEvent(eventId, Instant.now(clock)) == 0) {
            log.info("Skipping duplicate ORDER_AUTHORIZED event {} for order {}", eventId, event.orderId());
            return null;
        }

        BigDecimal totalAmount = event.totalAmount().setScale(2, RoundingMode.HALF_UP);
        BigDecimal mdrFee = totalAmount.multiply(ledgerProperties.mdrRate()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal merchantPayable = totalAmount.subtract(mdrFee).setScale(2, RoundingMode.HALF_UP);

        List<PostingLine> lines = new ArrayList<>();
        lines.add(new PostingLine(LedgerAccountCodes.ASSET_RECEIVABLES, LineDirection.DEBIT, totalAmount));
        lines.add(new PostingLine(LedgerAccountCodes.LIABILITY_MERCHANT_PAYABLE, LineDirection.CREDIT, merchantPayable));
        if (mdrFee.compareTo(BigDecimal.ZERO) > 0) {
            lines.add(new PostingLine(LedgerAccountCodes.REVENUE_MDR_FEE, LineDirection.CREDIT, mdrFee));
        }

        return postJournalEntry(event.orderId(), "ORDER_AUTHORIZED", EntryStatus.POSTED, lines);
    }

    /**
     * Records a PAYMENT_SETTLED event in the General Ledger:
     * - DEBIT  ASSET_ACQUIRING_CLEARING amount
     * - CREDIT ASSET_RECEIVABLES        amount
     */
    @Transactional
    public JournalEntryEntity recordPaymentSettled(UUID eventId, PaymentSettledEvent event) {
        // FINTECH-CRITICAL: Inbox / Idempotent Consumption — claimEvent prevents double-crediting
        // customer receivables if PAYMENT_SETTLED is delivered more than once.
        if (processedEventRepository.claimEvent(eventId, Instant.now(clock)) == 0) {
            log.info("Skipping duplicate PAYMENT_SETTLED event {} for paymentIntent {}",
                    eventId, event.paymentIntentId());
            return null;
        }

        BigDecimal settledAmount = event.amount().setScale(2, RoundingMode.HALF_UP);
        List<PostingLine> lines = List.of(
                new PostingLine(LedgerAccountCodes.ASSET_ACQUIRING_CLEARING, LineDirection.DEBIT, settledAmount),
                new PostingLine(LedgerAccountCodes.ASSET_RECEIVABLES, LineDirection.CREDIT, settledAmount)
        );

        return postJournalEntry(event.orderId(), "PAYMENT_SETTLED", EntryStatus.POSTED, lines);
    }

    /**
     * Validates the double-entry bookkeeping invariant and appends an immutable journal entry.
     */
    @Transactional
    public JournalEntryEntity postJournalEntry(UUID referenceId,
                                               String eventType,
                                               EntryStatus status,
                                               List<PostingLine> postingLines) {
        // FINTECH-CRITICAL: Double-entry invariant enforcement — reject any posting whose line amounts
        // are non-positive or where sum(DEBIT) != sum(CREDIT) before creating persistent rows.
        validatePostingLines(postingLines);

        Map<String, LedgerAccountEntity> accountsByCode = accountRepository.findAll().stream()
                .collect(Collectors.toMap(LedgerAccountEntity::getCode, account -> account));

        JournalEntryEntity entry = new JournalEntryEntity(
                UUID.randomUUID(),
                referenceId,
                eventType,
                status,
                Instant.now(clock)
        );

        for (PostingLine line : postingLines) {
            LedgerAccountEntity account = accountsByCode.get(line.accountCode());
            if (account == null) {
                throw new IllegalArgumentException("Unknown ledger account code: " + line.accountCode());
            }
            entry.addLine(new LedgerLineEntity(
                    UUID.randomUUID(),
                    account,
                    line.direction(),
                    line.amount().setScale(2, RoundingMode.HALF_UP)
            ));
        }

        entry.validateDoubleEntryInvariant();
        JournalEntryEntity saved = journalEntryRepository.save(entry);
        log.info("Posted append-only JournalEntry {} ({}) for reference {} with {} lines",
                saved.getId(), saved.getEventType(), saved.getReferenceId(), saved.getLines().size());
        return saved;
    }

    /**
     * Appends a compensating REVERSED journal entry with inverted DEBIT/CREDIT lines without
     * ever modifying or deleting the original historical journal entry.
     */
    @Transactional
    public JournalEntryEntity reverseJournalEntry(UUID originalEntryId) {
        // FINTECH-CRITICAL: Append-only correction — original journal_entries and ledger_lines rows
        // remain immutable; reversals append a new REVERSED entry with flipped directions.
        JournalEntryEntity original = journalEntryRepository.findByIdWithLines(originalEntryId)
                .orElseThrow(() -> new IllegalArgumentException("Journal entry not found: " + originalEntryId));

        if (original.getStatus() == EntryStatus.REVERSED) {
            throw new IllegalArgumentException("Journal entry " + originalEntryId + " is already a reversal entry");
        }

        List<PostingLine> reversedLines = original.getLines().stream()
                .map(line -> new PostingLine(
                        line.getAccount().getCode(),
                        line.getDirection() == LineDirection.DEBIT ? LineDirection.CREDIT : LineDirection.DEBIT,
                        line.getAmount()
                ))
                .toList();

        return postJournalEntry(
                original.getReferenceId(),
                "REVERSAL_" + original.getEventType(),
                EntryStatus.REVERSED,
                reversedLines
        );
    }

    @Transactional(readOnly = true)
    public List<JournalEntryResponse> getEntriesByReferenceId(UUID referenceId) {
        return journalEntryRepository.findByReferenceIdWithLines(referenceId).stream()
                .map(DoubleEntryLedgerService::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<AccountBalanceResponse> getAccountBalances() {
        return ledgerLineRepository.findAccountBalances();
    }

    public static JournalEntryResponse toResponse(JournalEntryEntity entry) {
        List<LedgerLineResponse> lineResponses = entry.getLines().stream()
                .map(line -> new LedgerLineResponse(
                        line.getId(),
                        line.getAccount().getCode(),
                        line.getDirection(),
                        line.getAmount()
                ))
                .toList();
        return new JournalEntryResponse(
                entry.getId(),
                entry.getReferenceId(),
                entry.getEventType(),
                entry.getStatus(),
                entry.getCreatedAt(),
                lineResponses
        );
    }

    private void validatePostingLines(List<PostingLine> postingLines) {
        if (postingLines == null || postingLines.isEmpty()) {
            throw new UnbalancedJournalEntryException("Journal entry must contain ledger lines");
        }

        BigDecimal debitSum = BigDecimal.ZERO;
        BigDecimal creditSum = BigDecimal.ZERO;

        for (PostingLine line : postingLines) {
            if (line.amount() == null || line.amount().compareTo(BigDecimal.ZERO) <= 0) {
                throw new UnbalancedJournalEntryException(
                        "Posting line amount must be strictly positive, got: " + line.amount());
            }
            BigDecimal normalized = line.amount().setScale(2, RoundingMode.HALF_UP);
            if (line.direction() == LineDirection.DEBIT) {
                debitSum = debitSum.add(normalized);
            } else if (line.direction() == LineDirection.CREDIT) {
                creditSum = creditSum.add(normalized);
            } else {
                throw new UnbalancedJournalEntryException("Unsupported line direction: " + line.direction());
            }
        }

        if (debitSum.compareTo(BigDecimal.ZERO) <= 0 || debitSum.compareTo(creditSum) != 0) {
            throw new UnbalancedJournalEntryException(
                    "Double-entry invariant violated: sum(DEBIT)=" + debitSum + " != sum(CREDIT)=" + creditSum);
        }
    }
}
