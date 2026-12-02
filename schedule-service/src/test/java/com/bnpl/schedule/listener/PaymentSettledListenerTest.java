package com.bnpl.schedule.listener;

import com.bnpl.common.constants.EventTypes;
import com.bnpl.common.constants.KafkaTopics;
import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.common.enums.ScheduleStatus;
import com.bnpl.common.events.PaymentResultEvent;
import com.bnpl.common.events.PaymentSettledEvent;
import com.bnpl.common.kafka.BnplKafkaEventSupport;
import com.bnpl.schedule.domain.InstallmentEntity;
import com.bnpl.schedule.domain.OutboxMessageEntity;
import com.bnpl.schedule.domain.PaymentScheduleEntity;
import com.bnpl.schedule.repository.InstallmentRepository;
import com.bnpl.schedule.repository.OutboxMessageRepository;
import com.bnpl.schedule.repository.PaymentScheduleRepository;
import com.bnpl.schedule.repository.ProcessedEventRepository;
import com.bnpl.schedule.service.InstallmentSettlementService;
import com.bnpl.schedule.service.ScheduleOutboxWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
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
    private ProcessedEventRepository processedEventRepository;

    @Mock
    private OutboxMessageRepository outboxMessageRepository;

    private InstallmentSettlementService settlementService;
    private PaymentSettledListener listener;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        ScheduleOutboxWriter outboxWriter = new ScheduleOutboxWriter(outboxMessageRepository, objectMapper);
        settlementService = new InstallmentSettlementService(
                installmentRepository, scheduleRepository, processedEventRepository, outboxWriter, FIXED_CLOCK);
        listener = new PaymentSettledListener(settlementService, objectMapper);
    }

    @Test
    void shouldMarkInstallmentPaidRestoreOverdueScheduleToActiveAndWriteOutbox() {
        UUID installmentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, userId, new BigDecimal("100.00"),
                new BigDecimal("50.00"), "tok_card", ScheduleStatus.OVERDUE, Instant.now(FIXED_CLOCK)
        );

        InstallmentEntity installment = new InstallmentEntity(
                installmentId, 3, new BigDecimal("25.00"), LocalDate.now(FIXED_CLOCK), InstallmentStatus.OVERDUE
        );
        installment.setSchedule(schedule);

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1);
        when(installmentRepository.findByIdWithSchedule(installmentId)).thenReturn(Optional.of(installment));
        when(installmentRepository.existsByScheduleIdAndStatusAndIdNot(
                schedule.getId(), InstallmentStatus.OVERDUE, installmentId)).thenReturn(false);
        when(outboxMessageRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        PaymentSettledEvent event = new PaymentSettledEvent(
                eventId, UUID.randomUUID(), orderId, userId, installmentId, 3,
                new BigDecimal("25.00"), "RUB", "tx_123", Instant.now(FIXED_CLOCK)
        );

        String jsonPayload = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, eventId, EventTypes.PAYMENT_SETTLED, Instant.now(FIXED_CLOCK), "corr-1", event);
        listener.onPaymentResult(jsonPayload, EventTypes.PAYMENT_SETTLED, "corr-1");

        assertThat(installment.getStatus()).isEqualTo(InstallmentStatus.PAID);
        assertThat(schedule.getRemainingDebt()).isEqualByComparingTo("25.00");
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.ACTIVE);

        verify(installmentRepository).save(installment);
        verify(scheduleRepository).save(schedule);
        verify(outboxMessageRepository, times(1)).save(any(OutboxMessageEntity.class));
    }

    @Test
    void shouldMoveInstallmentToGracePeriodOnFirstFailureThenOverdueWhenExhausted() {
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

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1);
        when(installmentRepository.findByIdWithSchedule(installmentId)).thenReturn(Optional.of(installment));
        when(outboxMessageRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // 1st failure -> GRACE_PERIOD (+1 day), schedule remains ACTIVE, no OVERDUE event yet
        UUID eventId1 = UUID.randomUUID();
        PaymentResultEvent failure1 = new PaymentResultEvent(
                eventId1, UUID.randomUUID(), orderId, userId, installmentId, 3,
                PaymentStatus.FAILED, null, "INSUFFICIENT_FUNDS", Instant.now(FIXED_CLOCK)
        );
        listener.onPaymentResult(
                BnplKafkaEventSupport.serializeEnvelope(
                        objectMapper, eventId1, EventTypes.PAYMENT_FAILED, Instant.now(FIXED_CLOCK), "corr-f1", failure1),
                EventTypes.PAYMENT_FAILED, "corr-f1");

        assertThat(installment.getStatus()).isEqualTo(InstallmentStatus.GRACE_PERIOD);
        assertThat(installment.getRetryCount()).isEqualTo(1);
        assertThat(installment.getNextRetryAt()).isEqualTo(Instant.parse("2026-12-02T10:00:00Z"));
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.ACTIVE);
        verify(outboxMessageRepository, never()).save(any());

        // Exhaust retries (retry 2 -> +3d, retry 3 -> OVERDUE)
        installment.setRetryCountForTest(2);
        installment.markProcessing(Instant.now(FIXED_CLOCK));
        UUID eventId3 = UUID.randomUUID();
        PaymentResultEvent failure3 = new PaymentResultEvent(
                eventId3, UUID.randomUUID(), orderId, userId, installmentId, 3,
                PaymentStatus.FAILED, null, "INSUFFICIENT_FUNDS", Instant.now(FIXED_CLOCK)
        );
        listener.onPaymentResult(
                BnplKafkaEventSupport.serializeEnvelope(
                        objectMapper, eventId3, EventTypes.PAYMENT_FAILED, Instant.now(FIXED_CLOCK), "corr-f3", failure3),
                EventTypes.PAYMENT_FAILED, "corr-f3");

        assertThat(installment.getStatus()).isEqualTo(InstallmentStatus.OVERDUE);
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.OVERDUE);

        ArgumentCaptor<OutboxMessageEntity> outboxCaptor = ArgumentCaptor.forClass(OutboxMessageEntity.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().getEventType()).isEqualTo(EventTypes.INSTALLMENT_OVERDUE);
        assertThat(outboxCaptor.getValue().getTopic()).isEqualTo(KafkaTopics.CONTRACTS_EVENTS);
    }

    @Test
    void shouldNeverCorruptPaidInstallmentOnDelayedFailureEvent() {
        UUID installmentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, userId, new BigDecimal("100.00"),
                new BigDecimal("25.00"), "tok_card", ScheduleStatus.ACTIVE, Instant.now(FIXED_CLOCK)
        );
        InstallmentEntity paid = new InstallmentEntity(
                installmentId, 3, new BigDecimal("25.00"), LocalDate.now(FIXED_CLOCK), InstallmentStatus.PAID
        );
        paid.setSchedule(schedule);

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1);
        when(installmentRepository.findByIdWithSchedule(installmentId)).thenReturn(Optional.of(paid));

        PaymentResultEvent delayedFailure = new PaymentResultEvent(
                eventId, UUID.randomUUID(), orderId, userId, installmentId, 3,
                PaymentStatus.FAILED, null, "LATE_FAILURE", Instant.now(FIXED_CLOCK)
        );
        listener.onPaymentResult(
                BnplKafkaEventSupport.serializeEnvelope(
                        objectMapper, eventId, EventTypes.PAYMENT_FAILED, Instant.now(FIXED_CLOCK), "corr-late", delayedFailure),
                EventTypes.PAYMENT_FAILED, "corr-late");

        assertThat(paid.getStatus()).isEqualTo(InstallmentStatus.PAID);
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.ACTIVE);
        verify(installmentRepository, never()).save(any());
        verify(outboxMessageRepository, never()).save(any());
    }

    @Test
    void shouldPropagateExceptionForInvalidPayloadSoErrorHandlerRoutesToDlq() {
        assertThatThrownBy(() -> listener.onPaymentResult("{\"bad\":true}", null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
