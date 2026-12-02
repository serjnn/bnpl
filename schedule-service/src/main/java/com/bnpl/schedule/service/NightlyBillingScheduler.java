package com.bnpl.schedule.service;

import com.bnpl.common.enums.InstallmentStatus;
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
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class NightlyBillingScheduler {

    private static final Logger log = LoggerFactory.getLogger(NightlyBillingScheduler.class);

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
        log.info("Starting nightly billing job using keyset/cursor pagination...");
        LocalDate today = LocalDate.now(clock);
        UUID lastSeenId = null;
        int totalProcessed = 0;

        while (true) {
            List<InstallmentEntity> batch = installmentRepository.findDueInstallmentsWithSchedule(
                    InstallmentStatus.PENDING,
                    today,
                    lastSeenId,
                    PageRequest.of(0, batchSize)
            );

            if (batch.isEmpty()) {
                break;
            }

            for (InstallmentEntity installment : batch) {
                lastSeenId = installment.getId();
                try {
                    // Short atomic Tx: mark PROCESSING + enqueue ProcessPaymentCommand to outbox
                    Optional<InstallmentStateService.ProcessingInstallmentCommandData> claimed =
                            installmentStateService.markAsProcessing(installment.getId());
                    if (claimed.isPresent()) {
                        totalProcessed++;
                    }
                } catch (ObjectOptimisticLockingFailureException e) {
                    log.warn("Optimistic lock conflict processing installment {}: concurrent update detected", installment.getId());
                } catch (Exception e) {
                    log.error("Failed to process due installment {}: {}", installment.getId(), e.getMessage(), e);
                }
            }
        }

        // Dispatch queued commands via SKIP LOCKED outbox strictly outside any DB transaction
        if (totalProcessed > 0) {
            outboxPublisherService.publishPendingMessages();
        }

        log.info("Nightly billing job completed. Total installments processed: {}", totalProcessed);
        return totalProcessed;
    }
}
