package com.bnpl.ledger.service;

import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.domain.LedgerAccountCodes;
import com.bnpl.ledger.domain.QuarantineNotFoundException;
import com.bnpl.ledger.domain.QuarantineStatus;
import com.bnpl.ledger.domain.ReconciliationQuarantineEntity;
import com.bnpl.ledger.dto.QuarantineItemResponse;
import com.bnpl.ledger.dto.ResolveQuarantineRequest;
import com.bnpl.ledger.dto.SettledOrderSummary;
import com.bnpl.ledger.repository.JournalEntryRepository;
import com.bnpl.ledger.repository.LedgerLineRepository;
import com.bnpl.ledger.repository.LedgerLineRepository.OrderClearingSumProjection;
import com.bnpl.ledger.repository.ReconciliationQuarantineRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class ReconciliationTransactionService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationTransactionService.class);

    private final LedgerLineRepository ledgerLineRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final ReconciliationQuarantineRepository quarantineRepository;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public ReconciliationTransactionService(LedgerLineRepository ledgerLineRepository,
                                            JournalEntryRepository journalEntryRepository,
                                            ReconciliationQuarantineRepository quarantineRepository,
                                            Clock clock) {
        this.ledgerLineRepository = ledgerLineRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.quarantineRepository = quarantineRepository;
        this.clock = clock;
        this.meterRegistry = null;
    }

    @Autowired
    public ReconciliationTransactionService(LedgerLineRepository ledgerLineRepository,
                                            JournalEntryRepository journalEntryRepository,
                                            ReconciliationQuarantineRepository quarantineRepository,
                                            Clock clock,
                                            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.ledgerLineRepository = ledgerLineRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.quarantineRepository = quarantineRepository;
        this.clock = clock;
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
    }

    /**
     * Batch payment-to-ledger reconciliation inside a single DB transaction (1 batch SUM read + 1 batch write),
     * eliminating N+1 queries and N+1 transactions during nightly sweeps.
     */
    @Transactional
    public int reconcileOrderBatch(List<SettledOrderSummary> batch, Instant asOf) {
        if (batch == null || batch.isEmpty()) {
            return 0;
        }
        List<UUID> orderIds = batch.stream().map(SettledOrderSummary::orderId).toList();
        Map<UUID, BigDecimal> ledgerSumsByOrder = loadClearingSumsMap(orderIds, asOf);

        List<ReconciliationQuarantineEntity> newQuarantines = new ArrayList<>();
        Set<UUID> mismatchedOrderIds = new HashSet<>();
        Map<UUID, BigDecimal> expectedMap = new HashMap<>();

        for (SettledOrderSummary summary : batch) {
            BigDecimal expected = summary.totalSettledAmount().setScale(2, RoundingMode.HALF_UP);
            BigDecimal actual = ledgerSumsByOrder.getOrDefault(summary.orderId(), BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);
            if (expected.compareTo(actual) != 0) {
                mismatchedOrderIds.add(summary.orderId());
                expectedMap.put(summary.orderId(), expected);
            }
        }

        if (mismatchedOrderIds.isEmpty()) {
            return 0;
        }

        Set<UUID> alreadyOpen = quarantineRepository
                .findByOrderIdInAndStatus(mismatchedOrderIds, QuarantineStatus.OPEN)
                .stream()
                .map(ReconciliationQuarantineEntity::getOrderId)
                .collect(Collectors.toSet());

        Instant now = Instant.now(clock);
        for (UUID orderId : mismatchedOrderIds) {
            if (alreadyOpen.contains(orderId)) {
                continue;
            }
            BigDecimal expected = expectedMap.get(orderId);
            BigDecimal actual = ledgerSumsByOrder.getOrDefault(orderId, BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);
            String reason = classifyMismatchReason(expected, actual);
            newQuarantines.add(new ReconciliationQuarantineEntity(
                    UUID.randomUUID(), orderId, expected, actual, reason, QuarantineStatus.OPEN, now));
        }

        if (!newQuarantines.isEmpty()) {
            quarantineRepository.saveAll(newQuarantines);
            recordQuarantines("payment_to_ledger", newQuarantines);
            log.warn("Quarantined {} discrepant orders in payment->ledger batch reconciliation", newQuarantines.size());
        }
        return newQuarantines.size();
    }

    /**
     * Reverse ledger-to-payment reconciliation batch detecting orphan/phantom ledger clearing entries.
     */
    @Transactional
    public int reconcileLedgerClearingBatch(List<OrderClearingSumProjection> ledgerBatch,
                                            Map<UUID, BigDecimal> paymentTotalsByOrderId) {
        if (ledgerBatch == null || ledgerBatch.isEmpty()) {
            return 0;
        }

        List<UUID> candidateMismatchIds = new ArrayList<>();
        Map<UUID, BigDecimal> ledgerByOrder = new HashMap<>();
        for (OrderClearingSumProjection row : ledgerBatch) {
            BigDecimal actual = row.getNetAmount().setScale(2, RoundingMode.HALF_UP);
            BigDecimal expected = paymentTotalsByOrderId.getOrDefault(row.getOrderId(), BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);
            if (expected.compareTo(actual) != 0) {
                candidateMismatchIds.add(row.getOrderId());
                ledgerByOrder.put(row.getOrderId(), actual);
            }
        }

        if (candidateMismatchIds.isEmpty()) {
            return 0;
        }

        Set<UUID> alreadyOpen = quarantineRepository
                .findByOrderIdInAndStatus(candidateMismatchIds, QuarantineStatus.OPEN)
                .stream()
                .map(ReconciliationQuarantineEntity::getOrderId)
                .collect(Collectors.toSet());

        Instant now = Instant.now(clock);
        List<ReconciliationQuarantineEntity> newQuarantines = new ArrayList<>();
        for (UUID orderId : candidateMismatchIds) {
            if (alreadyOpen.contains(orderId)) {
                continue;
            }
            BigDecimal expected = paymentTotalsByOrderId.getOrDefault(orderId, BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);
            BigDecimal actual = ledgerByOrder.get(orderId);
            String reason = expected.compareTo(BigDecimal.ZERO) == 0
                    ? "ORPHAN_LEDGER_CLEARING_ENTRY"
                    : classifyMismatchReason(expected, actual);
            newQuarantines.add(new ReconciliationQuarantineEntity(
                    UUID.randomUUID(), orderId, expected, actual, reason, QuarantineStatus.OPEN, now));
        }

        if (!newQuarantines.isEmpty()) {
            quarantineRepository.saveAll(newQuarantines);
            recordQuarantines("ledger_to_payment", newQuarantines);
            log.warn("Quarantined {} orphan/mismatched orders in ledger->payment sweep", newQuarantines.size());
        }
        return newQuarantines.size();
    }

    private void recordQuarantines(String direction, List<ReconciliationQuarantineEntity> quarantines) {
        if (meterRegistry == null) {
            return;
        }
        for (ReconciliationQuarantineEntity q : quarantines) {
            meterRegistry.counter("bnpl.reconciliation.quarantined",
                    "direction", direction,
                    "reason", q.getReason()).increment();
        }
    }

    @Transactional(readOnly = true)
    public List<OrderClearingSumProjection> loadClearingOrdersBatch(UUID lastOrderId, Instant asOf, int batchSize) {
        PageRequest page = PageRequest.of(0, batchSize);
        if (lastOrderId == null) {
            return ledgerLineRepository.findFirstClearingOrderSumsAsOf(
                    LedgerAccountCodes.ASSET_ACQUIRING_CLEARING, asOf, page);
        }
        return ledgerLineRepository.findNextClearingOrderSumsAsOf(
                LedgerAccountCodes.ASSET_ACQUIRING_CLEARING, asOf, lastOrderId, page);
    }

    @Transactional
    public boolean reconcileOrder(UUID orderId, BigDecimal expectedSettledAmount) {
        BigDecimal expected = expectedSettledAmount.setScale(2, RoundingMode.HALF_UP);
        BigDecimal actual = ledgerLineRepository
                .sumNetBalanceByReferenceIdAndAccountCode(orderId, LedgerAccountCodes.ASSET_ACQUIRING_CLEARING)
                .setScale(2, RoundingMode.HALF_UP);

        if (expected.compareTo(actual) == 0) {
            return false;
        }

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
    public List<QuarantineItemResponse> getQuarantines(QuarantineStatus status,
                                                       Instant lastCreatedAt,
                                                       UUID lastId,
                                                       int limit) {
        PageRequest page = PageRequest.of(0, limit);
        List<ReconciliationQuarantineEntity> items = (lastCreatedAt == null || lastId == null)
                ? quarantineRepository.findFirstBatchByStatus(status, page)
                : quarantineRepository.findNextBatchByStatus(status, lastCreatedAt, lastId, page);
        return items.stream().map(QuarantineItemResponse::fromEntity).toList();
    }

    @Transactional
    public QuarantineItemResponse resolveQuarantine(UUID quarantineId, ResolveQuarantineRequest request) {
        ReconciliationQuarantineEntity entity = quarantineRepository.findById(quarantineId)
                .orElseThrow(() -> new QuarantineNotFoundException("Quarantine item not found: " + quarantineId));
        entity.resolve(request.resolvedBy(), request.notes(), Instant.now(clock));
        return QuarantineItemResponse.fromEntity(quarantineRepository.save(entity));
    }

    private Map<UUID, BigDecimal> loadClearingSumsMap(List<UUID> orderIds, Instant asOf) {
        List<OrderClearingSumProjection> rows = ledgerLineRepository
                .sumNetBalancesByReferenceIdsAndAccountCodeAsOf(
                        orderIds, LedgerAccountCodes.ASSET_ACQUIRING_CLEARING, asOf);
        Map<UUID, BigDecimal> map = new HashMap<>(rows.size());
        for (OrderClearingSumProjection row : rows) {
            map.put(row.getOrderId(), row.getNetAmount());
        }
        return map;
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
