package com.bnpl.schedule.service;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.events.ProcessPaymentCommand;
import com.bnpl.common.money.InstallmentPlanCalculator;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class InstallmentStateService {

    public record ProcessingInstallmentCommandData(
            UUID installmentId,
            UUID orderId,
            UUID userId,
            int installmentNumber,
            BigDecimal amount,
            String cardToken,
            long version
    ) {}

    private final InstallmentRepository installmentRepository;
    private final ScheduleOutboxWriter outboxWriter;
    private final Clock clock;

    public InstallmentStateService(InstallmentRepository installmentRepository,
                                   ScheduleOutboxWriter outboxWriter,
                                   Clock clock) {
        this.installmentRepository = installmentRepository;
        this.outboxWriter = outboxWriter;
        this.clock = clock;
    }

    /**
     * Atomically marks a PENDING or GRACE_PERIOD installment as PROCESSING (enforcing @Version),
     * enqueues ProcessPaymentCommand into schedule_schema.outbox_messages, and returns an immutable
     * record so no lazy Hibernate proxy ever crosses outside @Transactional.
     */
    @Transactional
    public Optional<ProcessingInstallmentCommandData> markAsProcessing(UUID installmentId) {
        InstallmentEntity installment = installmentRepository.findByIdWithSchedule(installmentId)
                .orElseThrow(() -> new IllegalStateException("Installment not found: " + installmentId));

        if (installment.getStatus() != InstallmentStatus.PENDING
                && installment.getStatus() != InstallmentStatus.GRACE_PERIOD) {
            return Optional.empty();
        }

        Instant now = Instant.now(clock);
        installment.markProcessing(now);
        InstallmentEntity saved = installmentRepository.saveAndFlush(installment);
        PaymentScheduleEntity schedule = saved.getSchedule();

        ProcessingInstallmentCommandData data = new ProcessingInstallmentCommandData(
                saved.getId(),
                schedule.getOrderId(),
                schedule.getUserId(),
                saved.getInstallmentNumber(),
                saved.getAmount(),
                schedule.getCardToken(),
                saved.getVersion()
        );

        UUID eventId = UUID.randomUUID();
        UUID paymentIntentId = UUID.randomUUID();
        String idempotencyKey = "billing-" + data.installmentId() + "-v" + data.version();
        ProcessPaymentCommand command = new ProcessPaymentCommand(
                eventId,
                paymentIntentId,
                data.orderId(),
                data.userId(),
                data.installmentId(),
                data.installmentNumber(),
                data.amount(),
                InstallmentPlanCalculator.DEFAULT_CURRENCY,
                data.cardToken(),
                idempotencyKey
        );

        outboxWriter.enqueue(
                "Installment",
                data.installmentId(),
                KafkaTopics.PAYMENTS_COMMANDS,
                eventId,
                EventTypes.PROCESS_PAYMENT,
                data.orderId().toString(),
                command,
                now
        );

        return Optional.of(data);
    }

    @Transactional
    public boolean recoverStuckProcessing(UUID installmentId) {
        InstallmentEntity installment = installmentRepository.findById(installmentId)
                .orElse(null);
        if (installment == null || installment.getStatus() != InstallmentStatus.PROCESSING) {
            return false;
        }
        installment.recoverStuckProcessing(Instant.now(clock));
        installmentRepository.saveAndFlush(installment);
        return true;
    }
}
