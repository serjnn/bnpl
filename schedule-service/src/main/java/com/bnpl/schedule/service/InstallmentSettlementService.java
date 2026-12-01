package com.bnpl.schedule.service;

import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import com.bnpl.schedule.repository.PaymentScheduleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

@Service
public class InstallmentSettlementService {

    private static final Logger log = LoggerFactory.getLogger(InstallmentSettlementService.class);

    public record SettlementOutcome(
            UUID scheduleId,
            UUID orderId,
            UUID userId,
            UUID installmentId,
            int installmentNumber,
            BigDecimal paidAmount,
            BigDecimal totalAmount,
            boolean contractClosed
    ) {}

    public record FailureOutcome(
            UUID scheduleId,
            UUID orderId,
            UUID userId,
            UUID installmentId,
            int installmentNumber,
            BigDecimal overdueAmount,
            String reason
    ) {}

    private final InstallmentRepository installmentRepository;
    private final PaymentScheduleRepository scheduleRepository;

    public InstallmentSettlementService(InstallmentRepository installmentRepository,
                                       PaymentScheduleRepository scheduleRepository) {
        this.installmentRepository = installmentRepository;
        this.scheduleRepository = scheduleRepository;
    }

    /**
     * Atomically marks an installment as PAID and updates remaining debt on the schedule.
     */
    @Transactional
    public Optional<SettlementOutcome> handlePaymentSettled(PaymentSettledEvent event) {
        if (event.installmentId() == null) {
            log.info("Payment settled for initial checkout order {}, no installment to update", event.orderId());
            return Optional.empty();
        }

        InstallmentEntity installment = installmentRepository.findById(event.installmentId())
                .orElse(null);

        if (installment == null) {
            log.warn("Installment {} not found for settled event", event.installmentId());
            return Optional.empty();
        }

        if (installment.getStatus() == InstallmentStatus.PAID) {
            log.info("Installment {} already marked as PAID", installment.getId());
            return Optional.empty();
        }

        installment.markPaid();
        installmentRepository.save(installment);

        PaymentScheduleEntity schedule = installment.getSchedule();
        schedule.reduceDebt(event.amount());
        scheduleRepository.save(schedule);

        log.info("Installment {} marked PAID, remaining debt for order {} is {}",
                installment.getId(), schedule.getOrderId(), schedule.getRemainingDebt());

        return Optional.of(new SettlementOutcome(
                schedule.getId(),
                schedule.getOrderId(),
                schedule.getUserId(),
                installment.getId(),
                installment.getInstallmentNumber(),
                event.amount(),
                schedule.getTotalAmount(),
                schedule.getStatus() == ScheduleStatus.COMPLETED
        ));
    }

    /**
     * Atomically marks an installment and schedule as OVERDUE upon payment failure.
     */
    @Transactional
    public Optional<FailureOutcome> handlePaymentFailed(PaymentResultEvent event) {
        if (event.installmentId() == null) {
            return Optional.empty();
        }

        InstallmentEntity installment = installmentRepository.findById(event.installmentId())
                .orElse(null);

        if (installment != null) {
            installment.markOverdue();
            installmentRepository.save(installment);

            PaymentScheduleEntity schedule = installment.getSchedule();
            schedule.markOverdue();
            scheduleRepository.save(schedule);

            String reason = event.failureReason() != null ? event.failureReason() : "PAYMENT_FAILED";
            log.warn("Installment {} marked OVERDUE due to failure: {}", installment.getId(), reason);

            return Optional.of(new FailureOutcome(
                    schedule.getId(),
                    schedule.getOrderId(),
                    schedule.getUserId(),
                    installment.getId(),
                    installment.getInstallmentNumber(),
                    installment.getAmount(),
                    reason
            ));
        }
        return Optional.empty();
    }
}
