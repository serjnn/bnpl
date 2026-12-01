package com.bnpl.bki.service;

import com.bnpl.bki.client.CustomerProfileClient;
import com.bnpl.bki.config.BkiProperties;
import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.dto.BkiExportRunResponse;
import com.bnpl.bki.dto.CustomerPiiResponse;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class BkiBatchExportJob {

    private static final Logger log = LoggerFactory.getLogger(BkiBatchExportJob.class);

    private final BkiQueueTransactionService queueTransactionService;
    private final CustomerProfileClient customerProfileClient;
    private final GostXmlExportBuilder gostXmlExportBuilder;
    private final BkiProperties properties;

    public BkiBatchExportJob(BkiQueueTransactionService queueTransactionService,
                             CustomerProfileClient customerProfileClient,
                             GostXmlExportBuilder gostXmlExportBuilder,
                             BkiProperties properties) {
        this.queueTransactionService = queueTransactionService;
        this.customerProfileClient = customerProfileClient;
        this.gostXmlExportBuilder = gostXmlExportBuilder;
        this.properties = properties;
    }

    /**
     * Nightly 218-FZ Credit Bureau batch export protected by Redis ShedLock.
     * STRICT TRANSACTION BOUNDARIES:
     * 1. Reads PENDING queue rows via Keyset/Cursor pagination.
     * 2. Calls customer-profile-service over HTTP and signs GOST XML strictly outside @Transactional.
     * 3. Updates individual queue item statuses via short transactions.
     */
    @Scheduled(cron = "${bnpl.bki.export-cron:0 0 3 * * ?}")
    @SchedulerLock(name = "nightlyBkiExportLock", lockAtMostFor = "10m", lockAtLeastFor = "10s")
    public BkiExportRunResponse executeBatchExport() {
        log.info("Starting nightly 218-FZ BKI batch export job with keyset pagination...");
        int batchSize = properties.exportBatchSize();
        UUID lastSeenId = null;
        int exportedCount = 0;
        int failedCount = 0;
        List<String> summaries = new ArrayList<>();

        while (true) {
            List<BkiExportQueueEntity> batch = queueTransactionService.fetchPendingBatch(lastSeenId, batchSize);
            if (batch.isEmpty()) {
                break;
            }

            for (BkiExportQueueEntity item : batch) {
                lastSeenId = item.getId();
                try {
                    // External HTTP call to PII Vault strictly outside @Transactional
                    CustomerPiiResponse pii = customerProfileClient.fetchCustomerPii(item.getUserId());
                    String signedXml = gostXmlExportBuilder.buildSignedXmlPackage(item, pii);
                    String safeSummary = gostXmlExportBuilder.buildSafeSummary(item, pii, signedXml);

                    queueTransactionService.markExported(item.getId());
                    summaries.add(safeSummary);
                    exportedCount++;
                    // Log only redacted summary — never raw PII
                    log.info("Dispatched BKI 218-FZ export package: {}", safeSummary);
                } catch (Exception e) {
                    log.error("Failed to export BKI queue item {} for contract {}: {}",
                            item.getId(), item.getContractId(), e.getMessage());
                    queueTransactionService.markFailed(item.getId());
                    failedCount++;
                }
            }
        }

        log.info("Nightly 218-FZ BKI export completed. exported={}, failed={}", exportedCount, failedCount);
        return new BkiExportRunResponse("COMPLETED", exportedCount, failedCount, summaries);
    }
}
