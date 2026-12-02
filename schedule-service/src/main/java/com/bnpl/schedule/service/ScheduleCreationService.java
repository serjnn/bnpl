package com.bnpl.schedule.service;

import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.common.money.InstallmentPlanCalculator;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.PaymentScheduleRepository;
import com.bnpl.schedule.repository.ProcessedEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

@Service
public class ScheduleCreationService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleCreationService.class);

    private final PaymentScheduleRepository scheduleRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final Clock clock;

    public ScheduleCreationService(PaymentScheduleRepository scheduleRepository,
                                   ProcessedEventRepository processedEventRepository,
                                   Clock clock) {
        this.scheduleRepository = scheduleRepository;
        this.processedEventRepository = processedEventRepository;
        this.clock = clock;
    }

    @Transactional
    public PaymentScheduleEntity createSchedule(OrderAuthorizedEvent event) {
        return createSchedule(event.eventId(), event);
    }

    @Transactional
    public PaymentScheduleEntity createSchedule(UUID eventId, OrderAuthorizedEvent event) {
        Instant now = Instant.now(clock);
        if (processedEventRepository.claimEvent(eventId, now) == 0) {
            log.info("Skipping duplicate ORDER_AUTHORIZED event {} for order {}", eventId, event.orderId());
            return scheduleRepository.findByOrderId(event.orderId()).orElse(null);
        }

        Optional<PaymentScheduleEntity> existing = scheduleRepository.findByOrderId(event.orderId());
        if (existing.isPresent()) {
            log.info("Payment schedule for order {} already exists", event.orderId());
            return existing.get();
        }

        InstallmentPlanCalculator.InstallmentPlan plan =
                InstallmentPlanCalculator.calculate(event.totalAmount());
        LocalDate today = LocalDate.now(clock);

        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(),
                event.orderId(),
                event.userId(),
                plan.totalAmount(),
                plan.remainingDebtAfterFirstShare(),
                event.cardToken(),
                ScheduleStatus.ACTIVE,
                now
        );

        schedule.addInstallment(new InstallmentEntity(
                UUID.randomUUID(), 1, plan.share1(), today, InstallmentStatus.PAID));
        schedule.addInstallment(new InstallmentEntity(
                UUID.randomUUID(), 2, plan.share2(), today.plusDays(14), InstallmentStatus.PENDING));
        schedule.addInstallment(new InstallmentEntity(
                UUID.randomUUID(), 3, plan.share3(), today.plusDays(28), InstallmentStatus.PENDING));
        schedule.addInstallment(new InstallmentEntity(
                UUID.randomUUID(), 4, plan.share4(), today.plusDays(42), InstallmentStatus.PENDING));

        PaymentScheduleEntity saved = scheduleRepository.save(schedule);
        log.info("Created 4-share schedule {} for order {}: [{}, {}, {}, {}]",
                saved.getId(), event.orderId(), plan.share1(), plan.share2(), plan.share3(), plan.share4());

        return saved;
    }
}
