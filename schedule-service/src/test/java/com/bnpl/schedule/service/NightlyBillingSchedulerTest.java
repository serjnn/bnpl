package com.bnpl.schedule.service;

import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import com.bnpl.schedule.repository.OutboxMessageRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NightlyBillingSchedulerTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private InstallmentRepository installmentRepository;

    @Mock
    private OutboxMessageRepository outboxMessageRepository;

    @Mock
    private OutboxPublisherService outboxPublisherService;

    private InstallmentStateService installmentStateService;
    private NightlyBillingScheduler scheduler;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        ScheduleOutboxWriter outboxWriter = new ScheduleOutboxWriter(outboxMessageRepository, objectMapper);
        installmentStateService = new InstallmentStateService(installmentRepository, outboxWriter, FIXED_CLOCK);
        scheduler = new NightlyBillingScheduler(
                installmentRepository, installmentStateService, outboxPublisherService, FIXED_CLOCK, 2);
    }

    @Test
    void shouldIterateUsingCompositeDueDateIdKeysetCursorAndDispatchCommands() {
        UUID orderId = UUID.randomUUID();
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, UUID.randomUUID(), new BigDecimal("100.00"),
                new BigDecimal("75.00"), "tok_card", ScheduleStatus.ACTIVE, Instant.now(FIXED_CLOCK)
        );

        LocalDate today = LocalDate.now(FIXED_CLOCK);
        InstallmentEntity inst1 = new InstallmentEntity(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                2, new BigDecimal("25.00"), today.minusDays(1), InstallmentStatus.PENDING
        );
        inst1.setSchedule(schedule);

        InstallmentEntity inst2 = new InstallmentEntity(
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                2, new BigDecimal("25.00"), today, InstallmentStatus.PENDING
        );
        inst2.setSchedule(schedule);

        when(installmentRepository.findFirstStuckProcessing(any(), any(Pageable.class)))
                .thenReturn(Collections.emptyList());
        when(installmentRepository.findFirstDueInstallments(eq(today), any(Pageable.class)))
                .thenReturn(List.of(inst1, inst2));
        when(installmentRepository.findNextDueInstallments(
                eq(today), eq(inst2.getDueDate()), eq(inst2.getId()), any(Pageable.class)))
                .thenReturn(Collections.emptyList());
        when(installmentRepository.findFirstGraceRetryInstallments(any(), any(Pageable.class)))
                .thenReturn(Collections.emptyList());

        when(installmentRepository.findByIdWithSchedule(inst1.getId())).thenReturn(Optional.of(inst1));
        when(installmentRepository.findByIdWithSchedule(inst2.getId())).thenReturn(Optional.of(inst2));
        when(installmentRepository.saveAndFlush(any(InstallmentEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(outboxMessageRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(outboxPublisherService.publishPendingMessages()).thenReturn(2);

        int processed = scheduler.executeBillingJob();

        assertThat(processed).isEqualTo(2);
        assertThat(inst1.getStatus()).isEqualTo(InstallmentStatus.PROCESSING);
        assertThat(inst2.getStatus()).isEqualTo(InstallmentStatus.PROCESSING);
        verify(installmentRepository).saveAndFlush(inst1);
        verify(installmentRepository).saveAndFlush(inst2);
        verify(outboxPublisherService).publishPendingMessages();
    }
}
