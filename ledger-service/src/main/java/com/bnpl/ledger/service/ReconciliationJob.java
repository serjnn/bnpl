package com.bnpl.ledger.service;

import com.bnpl.ledger.client.PaymentReconciliationClient;
import com.bnpl.ledger.config.LedgerProperties;
import com.bnpl.ledger.domain.JournalEntryEntity;
import com.bnpl.ledger.dto.ReconciliationRunResponse;
import com.bnpl.ledger.dto.SettledOrderSummary;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Service
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final PaymentReconciliationClient paymentReconciliationClient;
    private final ReconciliationTransactionService transactionService;
    private final LedgerProperties properties;

    public ReconciliationJob(PaymentReconciliationClient paymentReconciliationClient,
                             ReconciliationTransactionService transactionService,
                             LedgerProperties properties) {
        this.paymentReconciliationClient = paymentReconciliationClient;
        this.transactionService = transactionService;
        this.properties = properties;
    }

    /**
     * Nightly distributed reconciliation job protected by ShedLock (Redis).
     * STRICT TRANSACTION BOUNDARIES:
     * 1. Fetches settled payment batches over HTTP strictly outside any DB transaction.
     * 2. Uses Keyset/Cursor pagination (no OFFSET/LIMIT).
     * 3. Isolates discrepant orders into soft-quarantine without halting the batch.
     */
    @Scheduled(cron = "${bnpl.ledger.reconciliation-cron:0 30 2 * * ?}")
    @SchedulerLock(name = "nightlyReconciliationLock", lockAtMostFor = "10m", lockAtLeastFor = "10s")
    public ReconciliationRunResponse executeReconciliation() {
        log.info("Starting nightly ledger reconciliation job with keyset cursor pagination...");
        int batchSize = properties.reconciliationBatchSize();
        int ordersChecked = 0;
        int quarantinedCount = 0;

        UUID lastSeenOrderId = null;
        while (true) {
            // Network I/O strictly outside any @Transactional block
            List<SettledOrderSummary> batch = paymentReconciliationClient.fetchSettledOrdersBatch(lastSeenOrderId, batchSize);
            if (batch.isEmpty()) {
                break;
            }

            for (SettledOrderSummary summary : batch) {
                lastSeenOrderId = summary.orderId();
                ordersChecked++;
                try {
                    // FINTECH-CRITICAL: Soft-quarantine per order — if one order has a 1-kopek drift,
                    // missing event, or transient exception, quarantine only that orderId and proceed.
                    boolean quarantined = transactionService.reconcileOrder(
                            summary.orderId(), summary.totalSettledAmount());
                    if (quarantined) {
                        quarantinedCount++;
                    }
                } catch (Exception e) {
                    log.error("Error reconciling order {}, moving to quarantine and continuing batch: {}",
                            summary.orderId(), e.getMessage(), e);
                    try {
                        transactionService.quarantineOrder(
                                summary.orderId(),
                                summary.totalSettledAmount(),
                                BigDecimal.ZERO,
                                "RECONCILIATION_ERROR: " + e.getMessage()
                        );
                        quarantinedCount++;
                    } catch (Exception quarantineEx) {
                        log.error("Failed to record quarantine for order {}: {}",
                                summary.orderId(), quarantineEx.getMessage());
                    }
                }
            }
        }

        int journalEntriesAudited = auditJournalEntriesWithKeysetCursor(batchSize);

        log.info("Reconciliation completed. ordersChecked={}, quarantined={}, journalEntriesAudited={}",
                ordersChecked, quarantinedCount, journalEntriesAudited);
        return new ReconciliationRunResponse("COMPLETED", ordersChecked, quarantinedCount, journalEntriesAudited);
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
