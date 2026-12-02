package com.bnpl.schedule.service;

import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.events.ProcessPaymentCommand;
import com.bnpl.common.money.InstallmentPlanCalculator;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class NightlyBillingScheduler {

    private static final Logger log = LoggerFactory.getLogger(NightlyBillingScheduler.class);

    private final InstallmentRepository installmentRepository;
    private final InstallmentStateService installmentStateService;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int batchSize;

    public NightlyBillingScheduler(InstallmentRepository installmentRepository,
                                   InstallmentStateService installmentStateService,
                                   KafkaTemplate<String, String> kafkaTemplate,
                                   ObjectMapper objectMapper,
                                   Clock clock,
                                   @Value("${bnpl.billing.batch-size:50}") int batchSize) {
        this.installmentRepository = installmentRepository;
        this.installmentStateService = installmentStateService;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    @Scheduled(cron = "${bnpl.billing.cron:0 0 1 * * ?}")
    @SchedulerLock(name = "nightlyBillingLock", lockAtMostFor = "10m", lockAtLeastFor = "10s")
    public int executeBillingJob() {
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
                    InstallmentEntity updated = installmentStateService.markAsProcessing(installment.getId());
                    if (updated == null) {
                        continue;
                    }

                    dispatchPaymentCommand(updated);
                    totalProcessed++;
                } catch (ObjectOptimisticLockingFailureException e) {
                    log.warn("Optimistic lock conflict processing installment {}: concurrent update detected", installment.getId());
                } catch (Exception e) {
                    log.error("Failed to process due installment {}: {}", installment.getId(), e.getMessage(), e);
                }
            }
        }

        log.info("Nightly billing job completed. Total installments processed: {}", totalProcessed);
        return totalProcessed;
    }

    public void dispatchPaymentCommand(InstallmentEntity installment) {
        UUID paymentIntentId = UUID.randomUUID();
        String idempotencyKey = "billing-" + installment.getId() + "-v" + installment.getVersion();

        ProcessPaymentCommand command = new ProcessPaymentCommand(
                UUID.randomUUID(),
                paymentIntentId,
                installment.getSchedule().getOrderId(),
                installment.getSchedule().getUserId(),
                installment.getId(),
                installment.getInstallmentNumber(),
                installment.getAmount(),
                InstallmentPlanCalculator.DEFAULT_CURRENCY,
                installment.getSchedule().getCardToken(),
                idempotencyKey
        );

        try {
            String payload = objectMapper.writeValueAsString(command);
            kafkaTemplate.send(KafkaTopics.PAYMENTS_COMMANDS, installment.getSchedule().getOrderId().toString(), payload)
                    .get(5, TimeUnit.SECONDS);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize ProcessPaymentCommand", e);
        } catch (Exception e) {
            log.error("Failed to publish payment command for installment {}: {}", installment.getId(), e.getMessage());
        }
    }
}
