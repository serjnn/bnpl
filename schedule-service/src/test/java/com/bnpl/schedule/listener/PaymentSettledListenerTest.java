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
    void shouldMarkInstallmentPaidReduceDebtAndWriteOutboxEvents() {
        UUID installmentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        PaymentScheduleEntity schedule = new PaymentScheduleEntity(
                UUID.randomUUID(), orderId, userId, new BigDecimal("100.00"),
                new BigDecimal("25.00"), "tok_card", ScheduleStatus.ACTIVE, Instant.now(FIXED_CLOCK)
        );

        InstallmentEntity installment = new InstallmentEntity(
                installmentId, 4, new BigDecimal("25.00"), LocalDate.now(FIXED_CLOCK), InstallmentStatus.PROCESSING
        );
        installment.setSchedule(schedule);

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1);
        when(installmentRepository.findByIdWithSchedule(installmentId)).thenReturn(Optional.of(installment));
        when(outboxMessageRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        PaymentSettledEvent event = new PaymentSettledEvent(
                eventId, UUID.randomUUID(), orderId, userId, installmentId, 4,
                new BigDecimal("25.00"), "RUB", "tx_123", Instant.now(FIXED_CLOCK)
        );

        String jsonPayload = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, eventId, EventTypes.PAYMENT_SETTLED, Instant.now(FIXED_CLOCK), "corr-1", event);
        listener.onPaymentResult(jsonPayload, EventTypes.PAYMENT_SETTLED, "corr-1");

        assertThat(installment.getStatus()).isEqualTo(InstallmentStatus.PAID);
        assertThat(schedule.getRemainingDebt()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.COMPLETED);

        verify(installmentRepository).save(installment);
        verify(scheduleRepository).save(schedule);

        ArgumentCaptor<OutboxMessageEntity> outboxCaptor = ArgumentCaptor.forClass(OutboxMessageEntity.class);
        verify(outboxMessageRepository, times(2)).save(outboxCaptor.capture());
        List<OutboxMessageEntity> savedOutbox = outboxCaptor.getAllValues();
        assertThat(savedOutbox).extracting(OutboxMessageEntity::getTopic)
                .containsOnly(KafkaTopics.CONTRACTS_EVENTS);
        assertThat(savedOutbox).extracting(OutboxMessageEntity::getEventType)
                .containsExactlyInAnyOrder(EventTypes.INSTALLMENT_PAID, EventTypes.CONTRACT_CLOSED);
    }

    @Test
    void shouldMarkInstallmentAndScheduleOverdueOnFailure() {
        UUID installmentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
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

        PaymentResultEvent event = new PaymentResultEvent(
                eventId, UUID.randomUUID(), orderId, userId, installmentId, 3,
                PaymentStatus.FAILED, null, "INSUFFICIENT_FUNDS", Instant.now(FIXED_CLOCK)
        );

        String jsonPayload = BnplKafkaEventSupport.serializeEnvelope(
                objectMapper, eventId, EventTypes.PAYMENT_FAILED, Instant.now(FIXED_CLOCK), "corr-2", event);
        listener.onPaymentResult(jsonPayload, EventTypes.PAYMENT_FAILED, "corr-2");

        assertThat(installment.getStatus()).isEqualTo(InstallmentStatus.OVERDUE);
        assertThat(schedule.getStatus()).isEqualTo(ScheduleStatus.OVERDUE);
        verify(installmentRepository).save(installment);
        verify(scheduleRepository).save(schedule);

        ArgumentCaptor<OutboxMessageEntity> outboxCaptor = ArgumentCaptor.forClass(OutboxMessageEntity.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().getEventType()).isEqualTo(EventTypes.INSTALLMENT_OVERDUE);
        assertThat(outboxCaptor.getValue().getTopic()).isEqualTo(KafkaTopics.CONTRACTS_EVENTS);
    }

    @Test
    void shouldPropagateExceptionForInvalidPayloadSoErrorHandlerRoutesToDlq() {
        assertThatThrownBy(() -> listener.onPaymentResult("{\"bad\":true}", null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
