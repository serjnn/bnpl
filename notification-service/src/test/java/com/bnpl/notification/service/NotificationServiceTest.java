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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
        gateway = spy(new MockNotificationGateway(new NotificationProperties("MOCK_SMS", "MOCK_PUSH")));
        NotificationTransactionService txService = new NotificationTransactionService(
                processedEventRepository, notificationRepository, FIXED_CLOCK);
        notificationService = new NotificationService(txService, gateway);
    }

    @Test
    void shouldDispatchOnceAndDeduplicateReplay() {
        UUID eventId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        NotificationEntity stored = new NotificationEntity(
                UUID.randomUUID(), eventId, userId, NotificationChannel.SMS,
                "INSTALLMENT_OVERDUE_ALERT", NotificationStatus.SENT, Instant.now()
        );

        when(processedEventRepository.claimEvent(any(), any())).thenReturn(1).thenReturn(0);
        when(notificationRepository.save(any(NotificationEntity.class))).thenReturn(stored);
        when(notificationRepository.findByEventId(eventId)).thenReturn(Optional.of(stored));

        Optional<NotificationResponse> first = notificationService.sendIdempotently(
                eventId, userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
        Optional<NotificationResponse> replay = notificationService.sendIdempotently(
                eventId, userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");

        assertThat(first).isPresent();
        assertThat(replay).isPresent();
        assertThat(first.get().status()).isEqualTo(NotificationStatus.SENT);
        verify(gateway, times(1)).dispatch(userId, NotificationChannel.SMS, "INSTALLMENT_OVERDUE_ALERT");
        verify(notificationRepository, times(1)).save(any(NotificationEntity.class));
    }
}
