package com.bnpl.schedule.listener;

import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import com.bnpl.schedule.repository.PaymentScheduleRepository;
import com.bnpl.schedule.service.InstallmentSettlementService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentSettledListenerTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private InstallmentRepository installmentRepository;

    @Mock
    private PaymentScheduleRepository scheduleRepository;

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    private InstallmentSettlementService settlementService;
    private PaymentSettledListener listener;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        settlementService = new InstallmentSettlementService(installmentRepository, scheduleRepository);
        lenient().when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        listener = new PaymentSettledListener(settlementService, kafkaTemplate, objectMapper, FIXED_CLOCK);
    }

    @Test
    void shouldMarkInstallmentPaidAndReduceDebt() throws Exception {
        UUID installmentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, userId, new BigDecimal("100.00"),
                new BigDecimal("25.00"), "tok_card", ScheduleStatus.ACTIVE, Instant.now(FIXED_CLOCK)
        );

        InstallmentEntity installment = new InstallmentEntity(
                installmentId, 4, new BigDecimal("25.00"), LocalDate.now(FIXED_CLOCK), InstallmentStatus.PROCESSING
        );
        installment.setSchedule(schedule);

        when(installmentRepository.findById(installmentId)).thenReturn(Optional.of(installment));

        PaymentSettledEvent event = new PaymentSettledEvent(
                UUID.randomUUID(), UUID.randomUUID(), orderId, userId, installmentId, 4,
                new BigDecimal("25.00"), "RUB", "tx_123", Instant.now(FIXED_CLOCK)
        );

        String jsonPayload = objectMapper.writeValueAsString(event);
        listener.onPaymentResult(jsonPayload);

        assertThat(installment.getStatus()).isEqualTo(InstallmentStatus.PAID);
        assertThat(schedule.getRemainingDebt()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.COMPLETED);

        verify(installmentRepository).save(installment);
        verify(scheduleRepository).save(schedule);
        verify(kafkaTemplate, times(2)).send(eq("bnpl.contracts.events"), eq(orderId.toString()), anyString());
    }

    @Test
    void shouldMarkInstallmentAndScheduleOverdueOnFailure() throws Exception {
        UUID installmentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, userId, new BigDecimal("100.00"),
                new BigDecimal("50.00"), "tok_card", ScheduleStatus.ACTIVE, Instant.now(FIXED_CLOCK)
        );

        InstallmentEntity installment = new InstallmentEntity(
                installmentId, 3, new BigDecimal("25.00"), LocalDate.now(FIXED_CLOCK), InstallmentStatus.PROCESSING
        );
        installment.setSchedule(schedule);

        when(installmentRepository.findById(installmentId)).thenReturn(Optional.of(installment));

        PaymentResultEvent event = new PaymentResultEvent(
                UUID.randomUUID(), UUID.randomUUID(), orderId, userId, installmentId, 3,
                PaymentStatus.FAILED, null, "INSUFFICIENT_FUNDS", Instant.now(FIXED_CLOCK)
        );

        String jsonPayload = objectMapper.writeValueAsString(event);
        listener.onPaymentResult(jsonPayload);

        assertThat(installment.getStatus()).isEqualTo(InstallmentStatus.OVERDUE);
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.OVERDUE);
        verify(installmentRepository).save(installment);
        verify(scheduleRepository).save(schedule);
        verify(kafkaTemplate).send(eq("bnpl.contracts.events"), eq(orderId.toString()), anyString());
    }
}
