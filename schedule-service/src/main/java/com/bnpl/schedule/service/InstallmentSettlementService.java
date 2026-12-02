package com.bnpl.schedule.service;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.common.events.ContractClosedEvent;
import com.bnpl.common.events.InstallmentOverdueEvent;
import com.bnpl.common.events.InstallmentPaidEvent;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import com.bnpl.schedule.repository.PaymentScheduleRepository;
import com.bnpl.schedule.repository.ProcessedEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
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
    private final ProcessedEventRepository processedEventRepository;
    private final ScheduleOutboxWriter outboxWriter;
    private final Clock clock;

    public InstallmentSettlementService(InstallmentRepository installmentRepository,
                                        PaymentScheduleRepository scheduleRepository,
                                        ProcessedEventRepository processedEventRepository,
                                        ScheduleOutboxWriter outboxWriter,
                                        Clock clock) {
        this.installmentRepository = installmentRepository;
        this.scheduleRepository = scheduleRepository;
        this.processedEventRepository = processedEventRepository;
        this.outboxWriter = outboxWriter;
        this.clock = clock;
    }

    @Transactional
    public Optional<SettlementOutcome> handlePaymentSettled(PaymentSettledEvent event) {
        return handlePaymentSettled(event.eventId(), event);
    }

    @Transactional
    public Optional<SettlementOutcome> handlePaymentSettled(UUID eventId, PaymentSettledEvent event) {
        Instant now = Instant.now(clock);
        if (processedEventRepository.claimEvent(eventId, now) == 0) {
            log.info("Skipping duplicate PAYMENT_SETTLED event {} for paymentIntent {}", eventId, event.paymentIntentId());
            return Optional.empty();
        }

        if (event.installmentId() == null) {
            log.info("Payment settled for initial checkout order {}, no installment to update", event.orderId());
            return Optional.empty();
        }

        InstallmentEntity installment = installmentRepository.findByIdWithSchedule(event.installmentId())
                .orElse(null);

        if (installment == null) {
            log.warn("Installment {} not found for settled event", event.installmentId());
            return Optional.empty();
        }

        if (installment.getStatus() == InstallmentStatus.PAID) {
            log.info("Installment {} already marked as PAID", installment.getId());
            return Optional.empty();
        }

        installment.markPaid(now);
        installmentRepository.save(installment);

        PaymentScheduleEntity schedule = installment.getSchedule();
        boolean hasOtherOverdue = installmentRepository.existsByScheduleIdAndStatusAndIdNot(
                schedule.getId(), InstallmentStatus.OVERDUE, installment.getId());
        schedule.reduceDebt(event.amount(), hasOtherOverdue);
        scheduleRepository.save(schedule);

        SettlementOutcome outcome = new SettlementOutcome(
                schedule.getId(),
                schedule.getOrderId(),
                schedule.getUserId(),
                installment.getId(),
                installment.getInstallmentNumber(),
                event.amount(),
                schedule.getTotalAmount(),
                schedule.getStatus() == ScheduleStatus.COMPLETED
        );

        UUID paidEventId = UUID.nameUUIDFromBytes(
                ("INSTALLMENT_PAID:" + outcome.installmentId()).getBytes(StandardCharsets.UTF_8));
        outboxWriter.enqueue(
                "PaymentSchedule",
                outcome.scheduleId(),
                KafkaTopics.CONTRACTS_EVENTS,
                paidEventId,
                EventTypes.INSTALLMENT_PAID,
                outcome.orderId().toString(),
                new InstallmentPaidEvent(
                        paidEventId,
                        outcome.scheduleId(),
                        outcome.orderId(),
                        outcome.userId(),
                        outcome.installmentId(),
                        outcome.installmentNumber(),
                        outcome.paidAmount(),
                        event.settledAt()
                ),
                now
        );

        if (outcome.contractClosed()) {
            UUID closedEventId = UUID.nameUUIDFromBytes(
                    ("CONTRACT_CLOSED:" + outcome.scheduleId()).getBytes(StandardCharsets.UTF_8));
            outboxWriter.enqueue(
                    "PaymentSchedule",
                    outcome.scheduleId(),
                    KafkaTopics.CONTRACTS_EVENTS,
                    closedEventId,
                    EventTypes.CONTRACT_CLOSED,
                    outcome.orderId().toString(),
                    new ContractClosedEvent(
                            closedEventId,
                            outcome.scheduleId(),
                            outcome.orderId(),
                            outcome.userId(),
                            outcome.totalAmount(),
                            now
                    ),
                    now
            );
        }

        log.info("Installment {} marked PAID, schedule status={}, remaining debt for order {} is {}",
                installment.getId(), schedule.getStatus(), schedule.getOrderId(), schedule.getRemainingDebt());

        return Optional.of(outcome);
    }

    @Transactional
    public Optional<FailureOutcome> handlePaymentFailed(PaymentResultEvent event) {
        return handlePaymentFailed(event.eventId(), event);
    }

    @Transactional
    public Optional<FailureOutcome> handlePaymentFailed(UUID eventId, PaymentResultEvent event) {
        Instant now = Instant.now(clock);
        if (processedEventRepository.claimEvent(eventId, now) == 0) {
            log.info("Skipping duplicate PAYMENT_FAILED event {} for paymentIntent {}", eventId, event.paymentIntentId());
            return Optional.empty();
        }

        if (event.installmentId() == null) {
            return Optional.empty();
        }

        InstallmentEntity installment = installmentRepository.findByIdWithSchedule(event.installmentId())
                .orElse(null);

        if (installment == null) {
            return Optional.empty();
        }

        if (installment.getStatus() == InstallmentStatus.PAID) {
            log.warn("Ignoring delayed PAYMENT_FAILED event {} for already PAID installment {}",
                    eventId, installment.getId());
            return Optional.empty();
        }

        boolean transitionedToOverdue = installment.recordPaymentFailure(now);
        installmentRepository.save(installment);

        if (!transitionedToOverdue) {
            log.info("Installment {} moved to GRACE_PERIOD (retry {}/{}, nextRetryAt={})",
                    installment.getId(), installment.getRetryCount(),
                    installment.getMaxRetries(), installment.getNextRetryAt());
            return Optional.empty();
        }

        PaymentScheduleEntity schedule = installment.getSchedule();
        schedule.markOverdue();
        scheduleRepository.save(schedule);

        String reason = event.failureReason() != null ? event.failureReason() : "PAYMENT_FAILED";
        FailureOutcome outcome = new FailureOutcome(
                schedule.getId(),
                schedule.getOrderId(),
                schedule.getUserId(),
                installment.getId(),
                installment.getInstallmentNumber(),
                installment.getAmount(),
                reason
        );

        UUID overdueEventId = UUID.nameUUIDFromBytes(
                ("INSTALLMENT_OVERDUE:" + event.paymentIntentId()).getBytes(StandardCharsets.UTF_8));
        outboxWriter.enqueue(
                "PaymentSchedule",
                outcome.scheduleId(),
                KafkaTopics.CONTRACTS_EVENTS,
                overdueEventId,
                EventTypes.INSTALLMENT_OVERDUE,
                outcome.orderId().toString(),
                new InstallmentOverdueEvent(
                        overdueEventId,
                        outcome.scheduleId(),
                        outcome.orderId(),
                        outcome.userId(),
                        outcome.installmentId(),
                        outcome.installmentNumber(),
                        outcome.overdueAmount(),
                        outcome.reason(),
                        event.timestamp()
                ),
                now
        );

        log.warn("Installment {} exhausted {} retries and marked OVERDUE due to failure: {}",
                installment.getId(), installment.getMaxRetries(), reason);
        return Optional.of(outcome);
    }
}
