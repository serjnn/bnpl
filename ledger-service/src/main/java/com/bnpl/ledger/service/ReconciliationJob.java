package com.bnpl.ledger.service;

import com.bnpl.ledger.client.PaymentReconciliationClient;
import com.bnpl.ledger.config.LedgerProperties;
import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.dto.ReconciliationRunResponse;
import com.bnpl.ledger.dto.SettledOrderSummary;
import com.bnpl.ledger.repository.LedgerLineRepository.OrderClearingSumProjection;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);
    private static final Duration RECONCILIATION_SNAPSHOT_LAG = Duration.ofSeconds(60);

    private final PaymentReconciliationClient paymentReconciliationClient;
    private final ReconciliationTransactionService transactionService;
    private final LedgerProperties properties;
    private final Clock clock;

    public ReconciliationJob(PaymentReconciliationClient paymentReconciliationClient,
                             ReconciliationTransactionService transactionService,
                             LedgerProperties properties,
                             Clock clock) {
        this.paymentReconciliationClient = paymentReconciliationClient;
        this.transactionService = transactionService;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Nightly distributed bidirectional reconciliation job protected by ShedLock (Redis).
     * Uses an {@code asOf} snapshot watermark, Keyset/Cursor pagination, batch SUM queries,
     * and external HTTP calls strictly outside @Transactional.
     */
    @Scheduled(cron = "${bnpl.ledger.reconciliation-cron:0 30 2 * * ?}")
    @SchedulerLock(name = "nightlyReconciliationLock", lockAtMostFor = "10m", lockAtLeastFor = "10s")
    public ReconciliationRunResponse executeReconciliation() {
        return executeReconciliationAsOf(Instant.now(clock).minus(RECONCILIATION_SNAPSHOT_LAG));
    }

    public ReconciliationRunResponse executeReconciliationAsOf(Instant asOf) {
        log.info("Starting bidirectional ledger reconciliation asOf={}...", asOf);
        int batchSize = properties.reconciliationBatchSize();
        int ordersChecked = 0;
        int quarantinedCount = 0;

        // Sweep 1: payment -> ledger (batch SUM + 1 write Tx per batch)
        UUID lastSeenOrderId = null;
        while (true) {
            List<SettledOrderSummary> batch =
                    paymentReconciliationClient.fetchSettledOrdersBatch(lastSeenOrderId, batchSize, asOf);
            if (batch.isEmpty()) {
                break;
            }
            ordersChecked += batch.size();
            lastSeenOrderId = batch.get(batch.size() - 1).orderId();
            quarantinedCount += reconcilePaymentBatchWithFallback(batch, asOf);
        }

        // Sweep 2: ledger -> payment (detect orphan/phantom clearing postings)
        UUID lastLedgerOrderId = null;
        while (true) {
            List<OrderClearingSumProjection> ledgerBatch =
                    transactionService.loadClearingOrdersBatch(lastLedgerOrderId, asOf, batchSize);
            if (ledgerBatch.isEmpty()) {
                break;
            }
            lastLedgerOrderId = ledgerBatch.get(ledgerBatch.size() - 1).getOrderId();
            List<UUID> orderIds = ledgerBatch.stream().map(OrderClearingSumProjection::getOrderId).toList();
            Map<UUID, BigDecimal> paymentTotals = paymentReconciliationClient.lookupSettledOrders(orderIds, asOf)
                    .stream()
                    .collect(Collectors.toMap(
                            SettledOrderSummary::orderId,
                            SettledOrderSummary::totalSettledAmount,
                            BigDecimal::add));
            quarantinedCount += transactionService.reconcileLedgerClearingBatch(ledgerBatch, paymentTotals);
        }

        // Sweep 3: double-entry audit of journal entries
        int journalEntriesAudited = auditJournalEntriesWithKeysetCursor(batchSize);

        log.info("Reconciliation completed. ordersChecked={}, quarantined={}, journalEntriesAudited={}",
                ordersChecked, quarantinedCount, journalEntriesAudited);
        return new ReconciliationRunResponse("COMPLETED", ordersChecked, quarantinedCount, journalEntriesAudited);
    }

    private int reconcilePaymentBatchWithFallback(List<SettledOrderSummary> batch, Instant asOf) {
        try {
            return transactionService.reconcileOrderBatch(batch, asOf);
        } catch (Exception e) {
            log.warn("Batch reconciliation failed ({}), isolating individual orders via soft-quarantine",
                    e.getMessage());
            int quarantined = 0;
            for (SettledOrderSummary summary : batch) {
                try {
                    if (transactionService.reconcileOrder(summary.orderId(), summary.totalSettledAmount())) {
                        quarantined++;
                    }
                } catch (Exception orderEx) {
                    transactionService.quarantineOrder(
                            summary.orderId(),
                            summary.totalSettledAmount(),
                            BigDecimal.ZERO,
                            "RECONCILIATION_ERROR: " + orderEx.getMessage()
                    );
                    quarantined++;
                }
            }
            return quarantined;
        }
    }

    private int auditJournalEntriesWithKeysetCursor(int batchSize) {
        int audited = 0;
        UUID lastSeenEntryId = null;
        while (true) {
            List<JournalEntryEntity> entries = transactionService.loadJournalEntryAuditBatch(lastSeenEntryId, batchSize);
            if (entries.isEmpty()) {
                break;
            }
            for (JournalEntryEntity entry : entries) {
                lastSeenEntryId = entry.getId();
                audited++;
                try {
                    entry.validateDoubleEntryInvariant();
                } catch (Exception e) {
                    log.error("Corrupted journal entry {} for reference {}: {}",
                            entry.getId(), entry.getReferenceId(), e.getMessage());
                    transactionService.quarantineOrder(
                            entry.getReferenceId(),
                            BigDecimal.ZERO,
                            BigDecimal.ZERO,
                            "CORRUPTED_JOURNAL_ENTRY: " + entry.getId()
                    );
                }
            }
        }
        return audited;
    }
}
