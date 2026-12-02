package com.bnpl.schedule.service;

import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.common.events.OrderAuthorizedEvent;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.PaymentScheduleRepository;
import com.bnpl.schedule.repository.ProcessedEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScheduleCreationServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private PaymentScheduleRepository scheduleRepository;

    @Mock
    private ProcessedEventRepository processedEventRepository;

    private ScheduleCreationService creationService;

    @BeforeEach
    void setUp() {
        creationService = new ScheduleCreationService(scheduleRepository, processedEventRepository, FIXED_CLOCK);
    }

    @Test
    void shouldCreateScheduleWithPennyBalancingInvariantFor100_03() {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        BigDecimal total = new BigDecimal("100.03");
        OrderAuthorizedEvent event = new OrderAuthorizedEvent(
                UUID.randomUUID(), orderId, userId, "merchant_123", total, "RUB", "tok_card_xyz", Instant.now(FIXED_CLOCK)
        );

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1);
        when(scheduleRepository.findByOrderId(orderId)).thenReturn(Optional.empty());
        when(scheduleRepository.save(any(PaymentScheduleEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentScheduleEntity schedule = creationService.createSchedule(event);

        assertThat(schedule).isNotNull();
        assertThat(schedule.getTotalAmount()).isEqualByComparingTo("100.03");
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.ACTIVE);

        List<InstallmentEntity> installments = schedule.getInstallments();
        assertThat(installments).hasSize(4);

        LocalDate today = LocalDate.now(FIXED_CLOCK);
        InstallmentEntity inst1 = installments.get(0);
        InstallmentEntity inst2 = installments.get(1);
        InstallmentEntity inst3 = installments.get(2);
        InstallmentEntity inst4 = installments.get(3);

        // floor(100.03 / 4) = 25.00 for shares 1..3; remainder on share 4 = 25.03
        assertThat(inst1.getAmount()).isEqualByComparingTo("25.00");
        assertThat(inst1.getStatus()).isEqualTo(InstallmentStatus.PAID);
        assertThat(inst1.getDueDate()).isEqualTo(today);

        assertThat(inst2.getAmount()).isEqualByComparingTo("25.00");
        assertThat(inst2.getStatus()).isEqualTo(InstallmentStatus.PENDING);
        assertThat(inst2.getDueDate()).isEqualTo(today.plusDays(14));

        assertThat(inst3.getAmount()).isEqualByComparingTo("25.00");
        assertThat(inst3.getStatus()).isEqualTo(InstallmentStatus.PENDING);
        assertThat(inst3.getDueDate()).isEqualTo(today.plusDays(28));

        assertThat(inst4.getAmount()).isEqualByComparingTo("25.03");
        assertThat(inst4.getStatus()).isEqualTo(InstallmentStatus.PENDING);
        assertThat(inst4.getDueDate()).isEqualTo(today.plusDays(42));

        BigDecimal sum = inst1.getAmount().add(inst2.getAmount()).add(inst3.getAmount()).add(inst4.getAmount());
        assertThat(sum).isEqualByComparingTo(total);

        assertThat(schedule.getRemainingDebt()).isEqualByComparingTo("75.03");
    }

    @Test
    void shouldCreateScheduleWithPennyBalancingInvariantFor100_01() {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        BigDecimal total = new BigDecimal("100.01");
        OrderAuthorizedEvent event = new OrderAuthorizedEvent(
                UUID.randomUUID(), orderId, userId, "merchant_123", total, "RUB", "tok_card_xyz", Instant.now(FIXED_CLOCK)
        );

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1);
        when(scheduleRepository.findByOrderId(orderId)).thenReturn(Optional.empty());
        when(scheduleRepository.save(any(PaymentScheduleEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentScheduleEntity schedule = creationService.createSchedule(event);

        List<InstallmentEntity> installments = schedule.getInstallments();
        assertThat(installments.get(0).getAmount()).isEqualByComparingTo("25.00");
        assertThat(installments.get(1).getAmount()).isEqualByComparingTo("25.00");
        assertThat(installments.get(2).getAmount()).isEqualByComparingTo("25.00");
        assertThat(installments.get(3).getAmount()).isEqualByComparingTo("25.01");

        BigDecimal sum = installments.stream().map(InstallmentEntity::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(sum).isEqualByComparingTo(total);
    }
}
