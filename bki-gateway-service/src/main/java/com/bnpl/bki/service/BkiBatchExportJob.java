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

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class BkiBatchExportJob {

    private static final Logger log = LoggerFactory.getLogger(BkiBatchExportJob.class);

    private final BkiQueueTransactionService queueTransactionService;
    private final CustomerProfileClient customerProfileClient;
    private final GostXmlExportBuilder gostXmlExportBuilder;
    private final BkiProperties properties;
    private final Clock clock;

    public BkiBatchExportJob(BkiQueueTransactionService queueTransactionService,
                             CustomerProfileClient customerProfileClient,
                             GostXmlExportBuilder gostXmlExportBuilder,
                             BkiProperties properties,
                             Clock clock) {
        this.queueTransactionService = queueTransactionService;
        this.customerProfileClient = customerProfileClient;
        this.gostXmlExportBuilder = gostXmlExportBuilder;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Nightly 218-FZ Credit Bureau batch export protected by Redis ShedLock.
     * STRICT TRANSACTION BOUNDARIES:
     * 1. Reads due PENDING queue rows via Keyset/Cursor pagination.
     * 2. Deduplicates userIds per batch and fetches PII in a single batch HTTP call strictly outside @Transactional.
     * 3. Persists GOST delivery digest + batch receipt OR retry backoff per queue item.
     */
    @Scheduled(cron = "${bnpl.bki.export-cron:0 0 3 * * ?}")
    @SchedulerLock(name = "nightlyBkiExportLock", lockAtMostFor = "10m", lockAtLeastFor = "10s")
    public BkiExportRunResponse executeBatchExport() {
        log.info("Starting nightly 218-FZ BKI batch export job with keyset pagination...");
        int batchSize = properties.exportBatchSize();
        Instant runCutoff = Instant.now(clock);
        UUID exportBatchId = UUID.randomUUID();
        UUID lastSeenId = null;
        int exportedCount = 0;
        int failedCount = 0;
        List<String> summaries = new ArrayList<>();

        while (true) {
            List<BkiExportQueueEntity> batch =
                    queueTransactionService.fetchDuePendingBatch(lastSeenId, runCutoff, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            lastSeenId = batch.get(batch.size() - 1).getId();

            List<UUID> distinctUserIds = batch.stream()
                    .map(BkiExportQueueEntity::getUserId)
                    .distinct()
                    .toList();

            Map<UUID, CustomerPiiResponse> piiByUserId;
            try {
                piiByUserId = customerProfileClient.fetchCustomerPiiBatch(distinctUserIds);
            } catch (Exception batchEx) {
                log.error("Batch PII fetch failed for {} users (exportBatchId={}): {}",
                        distinctUserIds.size(), exportBatchId, batchEx.getMessage());
                for (BkiExportQueueEntity item : batch) {
                    queueTransactionService.recordExportFailure(item.getId(), batchEx.getMessage());
                    failedCount++;
                }
                continue;
            }

            for (BkiExportQueueEntity item : batch) {
                try {
                    CustomerPiiResponse pii = piiByUserId.get(item.getUserId());
                    if (pii == null) {
                        throw new IllegalStateException("PII profile missing for userId: " + item.getUserId());
                    }

                    GostXmlExportBuilder.SignedExportArtifact artifact =
                            gostXmlExportBuilder.buildExportArtifact(item, pii);

                    queueTransactionService.markExported(
                            item.getId(), exportBatchId, artifact.gostDigest(), Instant.now(clock));
                    summaries.add(artifact.safeSummary());
                    exportedCount++;
                    log.info("Dispatched BKI 218-FZ export package: {}", artifact.safeSummary());
                } catch (Exception e) {
                    log.error("Failed to export BKI queue item {} for contract {}: {}",
                            item.getId(), item.getContractId(), e.getMessage());
                    queueTransactionService.recordExportFailure(item.getId(), e.getMessage());
                    failedCount++;
                }
            }
        }

        log.info("Nightly 218-FZ BKI export completed (exportBatchId={}). exported={}, failed={}",
                exportBatchId, exportedCount, failedCount);
        return new BkiExportRunResponse("COMPLETED", exportedCount, failedCount, summaries);
    }
}
