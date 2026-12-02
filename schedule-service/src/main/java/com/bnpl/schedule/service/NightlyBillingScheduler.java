package com.bnpl.schedule.service;

import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class NightlyBillingScheduler {

    private static final Logger log = LoggerFactory.getLogger(NightlyBillingScheduler.class);
    private static final Duration STUCK_PROCESSING_THRESHOLD = Duration.ofMinutes(30);

    private final InstallmentRepository installmentRepository;
    private final InstallmentStateService installmentStateService;
    private final OutboxPublisherService outboxPublisherService;
    private final Clock clock;
    private final int batchSize;

    public NightlyBillingScheduler(InstallmentRepository installmentRepository,
                                   InstallmentStateService installmentStateService,
                                   OutboxPublisherService outboxPublisherService,
                                   Clock clock,
                                   @Value("${bnpl.billing.batch-size:50}") int batchSize) {
        this.installmentRepository = installmentRepository;
        this.installmentStateService = installmentStateService;
        this.outboxPublisherService = outboxPublisherService;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    @Scheduled(cron = "${bnpl.billing.cron:0 0 1 * * ?}")
    @SchedulerLock(name = "nightlyBillingLock", lockAtMostFor = "10m", lockAtLeastFor = "10s")
    public Integer executeBillingJob() {
        log.info("Starting nightly billing job using composite keyset pagination...");
        Instant now = Instant.now(clock);
        LocalDate today = LocalDate.now(clock);

        int recovered = recoverStuckProcessing(now.minus(STUCK_PROCESSING_THRESHOLD));
        int dueProcessed = processDuePendingInstallments(today);
        int graceProcessed = processDueGraceInstallments(now);
        int totalProcessed = dueProcessed + graceProcessed;

        // Dispatch queued commands via SKIP LOCKED outbox strictly outside any DB transaction
        if (totalProcessed > 0) {
            outboxPublisherService.publishPendingMessages();
        }

        log.info("Nightly billing job completed. pendingProcessed={}, graceRetried={}, stuckRecovered={}",
                dueProcessed, graceProcessed, recovered);
        return totalProcessed;
    }

    private int processDuePendingInstallments(LocalDate today) {
        LocalDate lastDueDate = null;
        UUID lastId = null;
        int processed = 0;

        while (true) {
            PageRequest page = PageRequest.of(0, batchSize);
            List<InstallmentEntity> batch = (lastDueDate == null || lastId == null)
                    ? installmentRepository.findFirstDueInstallments(today, page)
                    : installmentRepository.findNextDueInstallments(today, lastDueDate, lastId, page);

            if (batch.isEmpty()) {
                break;
            }

            for (InstallmentEntity installment : batch) {
                lastDueDate = installment.getDueDate();
                lastId = installment.getId();
                if (tryMarkProcessing(installment.getId())) {
                    processed++;
                }
            }
        }
        return processed;
    }

    private int processDueGraceInstallments(Instant now) {
        Instant lastRetryAt = null;
        UUID lastId = null;
        int processed = 0;

        while (true) {
            PageRequest page = PageRequest.of(0, batchSize);
            List<InstallmentEntity> batch = (lastRetryAt == null || lastId == null)
                    ? installmentRepository.findFirstGraceRetryInstallments(now, page)
                    : installmentRepository.findNextGraceRetryInstallments(now, lastRetryAt, lastId, page);

            if (batch.isEmpty()) {
                break;
            }

            for (InstallmentEntity installment : batch) {
                lastRetryAt = installment.getNextRetryAt();
                lastId = installment.getId();
                if (tryMarkProcessing(installment.getId())) {
                    processed++;
                }
            }
        }
        return processed;
    }

    private int recoverStuckProcessing(Instant staleBefore) {
        Instant lastStartedAt = null;
        UUID lastId = null;
        int recovered = 0;

        while (true) {
            PageRequest page = PageRequest.of(0, batchSize);
            List<InstallmentEntity> batch = (lastStartedAt == null || lastId == null)
                    ? installmentRepository.findFirstStuckProcessing(staleBefore, page)
                    : installmentRepository.findNextStuckProcessing(staleBefore, lastStartedAt, lastId, page);

            if (batch.isEmpty()) {
                break;
            }

            for (InstallmentEntity installment : batch) {
                lastStartedAt = installment.getProcessingStartedAt();
                lastId = installment.getId();
                try {
                    if (installmentStateService.recoverStuckProcessing(installment.getId())) {
                        recovered++;
                    }
                } catch (ObjectOptimisticLockingFailureException e) {
                    log.warn("Optimistic lock conflict recovering stuck installment {}", installment.getId());
                } catch (Exception e) {
                    log.error("Failed to recover stuck installment {}: {}", installment.getId(), e.getMessage(), e);
                }
            }
        }
        return recovered;
    }

    private boolean tryMarkProcessing(UUID installmentId) {
        try {
            Optional<InstallmentStateService.ProcessingInstallmentCommandData> claimed =
                    installmentStateService.markAsProcessing(installmentId);
            return claimed.isPresent();
        } catch (ObjectOptimisticLockingFailureException e) {
            log.warn("Optimistic lock conflict processing installment {}: concurrent update detected", installmentId);
            return false;
        } catch (Exception e) {
            log.error("Failed to process due installment {}: {}", installmentId, e.getMessage(), e);
            return false;
        }
    }
}
