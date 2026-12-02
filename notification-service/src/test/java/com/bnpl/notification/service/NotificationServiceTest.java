package com.bnpl.notification.service;

import com.bnpl.notification.config.NotificationProperties;
import com.bnpl.notification.domain.NotificationChannel;
import com.bnpl.notification.domain.NotificationEntity;
import com.bnpl.notification.domain.NotificationStatus;
import com.bnpl.notification.dto.NotificationResponse;
import com.bnpl.notification.repository.NotificationRepository;
import com.bnpl.notification.repository.ProcessedEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NotificationServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private ProcessedEventRepository processedEventRepository;

    @Mock
    private NotificationRepository notificationRepository;

    private MockNotificationGateway gateway;
    private NotificationService notificationService;

    @BeforeEach
    void setUp() {
        NotificationProperties properties = new NotificationProperties(
                "MOCK_SMS", "MOCK_PUSH", 2, 30L, 50);
        gateway = spy(new MockNotificationGateway(properties));
        NotificationTransactionService txService = new NotificationTransactionService(
                processedEventRepository, notificationRepository, properties, FIXED_CLOCK);
        notificationService = new NotificationService(txService, gateway);
    }

    @Test
    void shouldPersistPendingAtomicallyDispatchAndDeduplicateReplay() {
        UUID eventId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        AtomicReference<NotificationEntity> savedRef = new AtomicReference<>();

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1).thenReturn(0);
        when(notificationRepository.saveAndFlush(any(NotificationEntity.class))).thenAnswer(inv -> {
            NotificationEntity arg = inv.getArgument(0);
            savedRef.set(arg);
            return arg;
        });
        when(notificationRepository.findById(any())).thenAnswer(inv -> Optional.ofNullable(savedRef.get()));
        when(notificationRepository.findByEventId(eventId)).thenAnswer(inv -> Optional.ofNullable(savedRef.get()));

        Optional<NotificationResponse> first = notificationService.sendIdempotently(
                eventId, userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
        Optional<NotificationResponse> replay = notificationService.sendIdempotently(
                eventId, userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");

        assertThat(first).isPresent();
        assertThat(replay).isPresent();
        assertThat(first.get().status()).isEqualTo(NotificationStatus.SENT);
        verify(gateway, times(1)).dispatch(userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
    }

    @Test
    void shouldTransitionRetryingToFailedOnRepeatedGatewayFailures() {
        UUID eventId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        AtomicReference<NotificationEntity> savedRef = new AtomicReference<>();

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1);
        when(notificationRepository.saveAndFlush(any(NotificationEntity.class))).thenAnswer(inv -> {
            NotificationEntity arg = inv.getArgument(0);
            savedRef.set(arg);
            return arg;
        });
        when(notificationRepository.findById(any())).thenAnswer(inv -> Optional.ofNullable(savedRef.get()));
        doThrow(new IllegalStateException("SMS upstream 503")).when(gateway)
                .dispatch(userId, NotificationChannel.SMS, "OVERDUE_ALERT");

        Optional<NotificationResponse> firstAttempt = notificationService.sendIdempotently(
                eventId, userId, NotificationChannel.SMS, "OVERDUE_ALERT");

        assertThat(firstAttempt).isPresent();
        assertThat(firstAttempt.get().status()).isEqualTo(NotificationStatus.RETRYING);
        assertThat(firstAttempt.get().retryCount()).isEqualTo(1);
        assertThat(firstAttempt.get().nextAttemptAt()).isAfter(FIXED_CLOCK.instant());

        // Second failure reaches maxRetries=2 -> transitions to terminal FAILED
        NotificationEntity exhausted = notificationService.dispatchAndUpdateStatus(savedRef.get());
        assertThat(exhausted.getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(exhausted.getRetryCount()).isEqualTo(2);
    }
}
