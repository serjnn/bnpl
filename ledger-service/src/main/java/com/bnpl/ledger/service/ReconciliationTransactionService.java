package com.bnpl.ledger.service;

import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.domain.LedgerAccountCodes;
import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.domain.ReconciliationQuarantineEntity;
import com.bnpl.ledger.dto.QuarantineItemResponse;
import com.bnpl.ledger.repository.JournalEntryRepository;
import com.bnpl.ledger.repository.LedgerLineRepository;
import com.bnpl.ledger.repository.ReconciliationQuarantineRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class ReconciliationTransactionService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationTransactionService.class);

    private final LedgerLineRepository ledgerLineRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final ReconciliationQuarantineRepository quarantineRepository;
    private final Clock clock;

    public ReconciliationTransactionService(LedgerLineRepository ledgerLineRepository,
                                            JournalEntryRepository journalEntryRepository,
                                            ReconciliationQuarantineRepository quarantineRepository,
                                            Clock clock) {
        this.ledgerLineRepository = ledgerLineRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.quarantineRepository = quarantineRepository;
        this.clock = clock;
    }

    /**
     * Reconciles a single order's settled payment total against ledger clearing entries inside a short transaction.
     *
     * @return true if a mismatch was detected and quarantined, false if balanced
     */
    @Transactional
    public boolean reconcileOrder(UUID orderId, BigDecimal expectedSettledAmount) {
        BigDecimal expected = expectedSettledAmount.setScale(2, RoundingMode.HALF_UP);
        BigDecimal actual = ledgerLineRepository
                .sumNetBalanceByReferenceIdAndAccountCode(orderId, LedgerAccountCodes.ASSET_ACQUIRING_CLEARING)
                .setScale(2, RoundingMode.HALF_UP);

        if (expected.compareTo(actual) == 0) {
            return false;
        }

        // FINTECH-CRITICAL: Reconciliation Soft-Quarantine — isolate only the discrepant order_id
        // into reconciliation_quarantine for manual review rather than failing or halting the batch.
        String reason = classifyMismatchReason(expected, actual);
        quarantineOrder(orderId, expected, actual, reason);
        return true;
    }

    @Transactional
    public void quarantineOrder(UUID orderId, BigDecimal expected, BigDecimal actual, String reason) {
        Optional<ReconciliationQuarantineEntity> existingOpen =
                quarantineRepository.findFirstByOrderIdAndStatus(orderId, QuarantineStatus.OPEN);
        if (existingOpen.isPresent()) {
            log.debug("Order {} already has an OPEN quarantine record {}", orderId, existingOpen.get().getId());
            return;
        }

        ReconciliationQuarantineEntity quarantine = new ReconciliationQuarantineEntity(
                UUID.randomUUID(),
                orderId,
                expected.setScale(2, RoundingMode.HALF_UP),
                actual.setScale(2, RoundingMode.HALF_UP),
                reason,
                QuarantineStatus.OPEN,
                Instant.now(clock)
        );
        quarantineRepository.save(quarantine);
        log.warn("Quarantined order {} due to reconciliation mismatch (expected={}, actual={}, reason={})",
                orderId, expected, actual, reason);
    }

    /**
     * Audits a keyset-paginated batch of journal entries with JOIN FETCH to prevent N+1 queries.
     */
    @Transactional(readOnly = true)
    public List<JournalEntryEntity> loadJournalEntryAuditBatch(UUID lastSeenId, int batchSize) {
        PageRequest pageRequest = PageRequest.of(0, batchSize);
        List<UUID> ids = (lastSeenId == null)
                ? journalEntryRepository.findFirstJournalEntryIdBatch(pageRequest)
                : journalEntryRepository.findNextJournalEntryIdBatch(lastSeenId, pageRequest);
        if (ids.isEmpty()) {
            return List.of();
        }
        return journalEntryRepository.findAllByIdInWithLines(ids);
    }

    @Transactional(readOnly = true)
    public List<QuarantineItemResponse> getOpenQuarantines() {
        return quarantineRepository.findByStatusOrderByCreatedAtDesc(QuarantineStatus.OPEN).stream()
                .map(q -> new QuarantineItemResponse(
                        q.getId(),
                        q.getOrderId(),
                        q.getExpectedAmount(),
                        q.getActualAmount(),
                        q.getReason(),
                        q.getStatus(),
                        q.getCreatedAt()
                ))
                .toList();
    }

    private String classifyMismatchReason(BigDecimal expected, BigDecimal actual) {
        if (actual.compareTo(BigDecimal.ZERO) == 0 && expected.compareTo(BigDecimal.ZERO) > 0) {
            return "MISSING_LEDGER_SETTLEMENT_EVENT";
        }
        BigDecimal drift = expected.subtract(actual).abs();
        if (drift.compareTo(new BigDecimal("0.05")) <= 0) {
            return "PENNY_ROUNDING_DRIFT: diff=" + drift;
        }
        return "SETTLEMENT_AMOUNT_MISMATCH: expected=" + expected + ", actual=" + actual;
    }
}
