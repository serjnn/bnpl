package com.bnpl.payment.service;

import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.payment.client.AcquiringBankClient;
import com.bnpl.payment.client.AcquiringBankClient.AcquiringOutcome;
import com.bnpl.payment.client.AcquiringBankClient.AcquiringOutcomeType;
import com.bnpl.payment.config.PaymentProperties;
import com.bnpl.payment.domain.OutboxMessageEntity;
import com.bnpl.payment.domain.PaymentIntentEntity;
import com.bnpl.payment.domain.PaymentMethodEntity;
import com.bnpl.payment.dto.ChargeRequest;
import com.bnpl.payment.dto.ChargeResponse;
import com.bnpl.payment.dto.MockBankChargeRequest;
import com.bnpl.payment.exception.IdempotencyLockUnavailableException;
import com.bnpl.payment.exception.IdempotencyMismatchException;
import com.bnpl.payment.exception.PaymentInProgressException;
import com.bnpl.payment.repository.OutboxMessageRepository;
import com.bnpl.payment.repository.PaymentIntentRepository;
import com.bnpl.payment.repository.PaymentMethodRepository;
import com.bnpl.payment.repository.WebhookDedupRepository;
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
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);

    @Mock
    private PaymentIntentRepository paymentIntentRepository;

    @Mock
    private PaymentMethodRepository paymentMethodRepository;

    @Mock
    private WebhookDedupRepository webhookDedupRepository;

    @Mock
    private OutboxMessageRepository outboxMessageRepository;

    @Mock
    private AcquiringBankClient acquiringBankClient;

    @Mock
    private IdempotencyService idempotencyService;

    private PaymentTransactionService transactionService;
    private PaymentService paymentService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        PaymentProperties properties = new PaymentProperties("whsec_test", "pep_test_pepper");

        transactionService = new PaymentTransactionService(
                paymentIntentRepository,
                paymentMethodRepository,
                webhookDedupRepository,
                outboxMessageRepository,
                objectMapper,
                FIXED_CLOCK
        );

        paymentService = new PaymentService(
                paymentIntentRepository,
                paymentMethodRepository,
                transactionService,
                acquiringBankClient,
                idempotencyService,
                properties
        );
    }

    @Test
    void shouldProcessChargeSuccessfullyAndWriteOutbox() {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String idempotencyKey = "idemp_order_1";
        ChargeRequest request = new ChargeRequest(
                orderId,
                userId,
                null,
                1,
                new BigDecimal("25.00"),
                "RUB",
                "4111 2222 3333 4444",
                null,
                idempotencyKey
        );

        when(idempotencyService.getCachedEntry(idempotencyKey)).thenReturn(Optional.empty());
        when(paymentIntentRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.empty());
        when(idempotencyService.acquireLock(idempotencyKey)).thenReturn(Optional.of("lock-tok-1"));
        when(paymentIntentRepository.saveAndFlush(any(PaymentIntentEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(paymentIntentRepository.save(any(PaymentIntentEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(acquiringBankClient.charge(any(MockBankChargeRequest.class)))
                .thenReturn(new AcquiringOutcome(AcquiringOutcomeType.SUCCEEDED, "tx_12345", null, null));
        when(paymentIntentRepository.findById(any(UUID.class)))
                .thenAnswer(invocation -> Optional.of(new PaymentIntentEntity(
                        invocation.getArgument(0),
                        idempotencyKey,
                        orderId,
                        userId,
                        null,
                        1,
                        new BigDecimal("25.00"),
                        "RUB",
                        "411122******4444",
                        "tok_test",
                        "blind_hash_test",
                        PaymentStatus.PROCESSING,
                        Instant.now(FIXED_CLOCK)
                )));

        ChargeResponse response = paymentService.processCharge(request);

        assertThat(response).isNotNull();
        assertThat(response.userId()).isEqualTo(userId);
        assertThat(response.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(response.externalTxId()).isEqualTo("tx_12345");
        assertThat(response.cardMask()).isEqualTo("411122******4444");

        ArgumentCaptor<OutboxMessageEntity> outboxCaptor = ArgumentCaptor.forClass(OutboxMessageEntity.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());
        OutboxMessageEntity savedOutbox = outboxCaptor.getValue();
        assertThat(savedOutbox.getTopic()).isEqualTo("bnpl.payments.results");
        assertThat(savedOutbox.getPayload()).contains("tx_12345");
        assertThat(savedOutbox.getPayload()).contains(userId.toString());

        verify(idempotencyService).saveTerminalResponse(
                eq(idempotencyKey), anyString(), any(ChargeResponse.class), eq("lock-tok-1"));
        verify(idempotencyService).releaseLock(idempotencyKey, "lock-tok-1");
    }

    @Test
    void shouldReturnCachedResponseAndRejectMismatchedPayloadHash() {
        String idempotencyKey = "idemp_cached";
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        ChargeRequest request = new ChargeRequest(
                orderId, userId, null, 1, new BigDecimal("25.00"), "RUB", "4111 2222 3333 4444", null, idempotencyKey);
        String expectedHash = PaymentService.computeRequestHash(
                request, com.bnpl.common.crypto.CardUtils.calculateBlindHash("4111222233334444", "pep_test_pepper"));

        ChargeResponse cached = new ChargeResponse(
                UUID.randomUUID(), orderId, userId, null, 1,
                new BigDecimal("25.00"), "RUB", PaymentStatus.SUCCEEDED,
                "tx_cached_123", "411122******4444", "tok_123", Instant.now(FIXED_CLOCK)
        );
        when(idempotencyService.getCachedEntry(idempotencyKey))
                .thenReturn(Optional.of(new IdempotencyService.CachedPaymentEntry(expectedHash, cached)));

        ChargeResponse result = paymentService.processCharge(request);

        assertThat(result).isEqualTo(cached);
        verify(acquiringBankClient, never()).charge(any());
        verify(paymentIntentRepository, never()).save(any());

        ChargeRequest mismatched = new ChargeRequest(
                orderId, userId, null, 1, new BigDecimal("99.00"), "RUB", "4111 2222 3333 4444", null, idempotencyKey);
        assertThatThrownBy(() -> paymentService.processCharge(mismatched))
                .isInstanceOf(IdempotencyMismatchException.class);
    }

    @Test
    void shouldHandleBankDeclineGracefullyAndStoreFailureCodeSeparately() {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String idempotencyKey = "idemp_declined";
        ChargeRequest request = new ChargeRequest(
                orderId, userId, null, 1, new BigDecimal("25.00"), "RUB",
                "4111 2222 3333 0000", null, idempotencyKey
        );

        when(idempotencyService.getCachedEntry(idempotencyKey)).thenReturn(Optional.empty());
        when(paymentIntentRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.empty());
        when(idempotencyService.acquireLock(idempotencyKey)).thenReturn(Optional.of("lock-tok-2"));
        when(paymentIntentRepository.saveAndFlush(any(PaymentIntentEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(paymentIntentRepository.save(any(PaymentIntentEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(acquiringBankClient.charge(any(MockBankChargeRequest.class)))
                .thenReturn(new AcquiringOutcome(AcquiringOutcomeType.DECLINED, null, "INSUFFICIENT_FUNDS", "Declined"));
        when(paymentIntentRepository.findById(any(UUID.class)))
                .thenAnswer(invocation -> Optional.of(new PaymentIntentEntity(
                        invocation.getArgument(0),
                        idempotencyKey,
                        orderId,
                        userId,
                        null,
                        1,
                        new BigDecimal("25.00"),
                        "RUB",
                        "411122******0000",
                        "tok_test",
                        "blind_hash_test",
                        PaymentStatus.PROCESSING,
                        Instant.now(FIXED_CLOCK)
                )));

        ChargeResponse response = paymentService.processCharge(request);

        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(response.externalTxId()).isNull();
        assertThat(response.failureCode()).isEqualTo("INSUFFICIENT_FUNDS");

        verify(outboxMessageRepository).save(any(OutboxMessageEntity.class));
    }

    @Test
    void shouldNeverCacheProcessingIntentAndThrowInProgress() {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String idempotencyKey = "idemp_in_flight";
        ChargeRequest request = new ChargeRequest(
                orderId, userId, null, 1, new BigDecimal("25.00"), "RUB",
                "4111 2222 3333 4444", null, idempotencyKey
        );

        PaymentIntentEntity inFlight = new PaymentIntentEntity(
                UUID.randomUUID(), idempotencyKey, orderId, userId, null, 1,
                new BigDecimal("25.00"), "RUB", "411122******4444", "tok_test", "blind",
                PaymentStatus.PROCESSING, Instant.now(FIXED_CLOCK)
        );
        when(idempotencyService.getCachedEntry(idempotencyKey)).thenReturn(Optional.empty());
        when(paymentIntentRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.of(inFlight));

        assertThatThrownBy(() -> paymentService.processCharge(request))
                .isInstanceOf(PaymentInProgressException.class);
        verify(idempotencyService, never()).saveTerminalResponse(any(), any(), any(), any());
    }

    @Test
    void shouldResolveRealCardMaskAndBlindHashWhenChargingByToken() {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String cardToken = "tok_9999_real_token";
        String idempotencyKey = "idemp_tok_1";
        ChargeRequest request = new ChargeRequest(
                orderId, userId, UUID.randomUUID(), 2, new BigDecimal("25.00"), "RUB",
                null, cardToken, idempotencyKey
        );

        PaymentMethodEntity pm = new PaymentMethodEntity(
                cardToken, userId, "411122******4444", "real_blind_hash", Instant.now(FIXED_CLOCK));
        when(paymentMethodRepository.findById(cardToken)).thenReturn(Optional.of(pm));
        when(idempotencyService.getCachedEntry(idempotencyKey)).thenReturn(Optional.empty());
        when(paymentIntentRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.empty());
        when(idempotencyService.acquireLock(idempotencyKey)).thenReturn(Optional.of("lock-tok-3"));
        when(paymentIntentRepository.saveAndFlush(any(PaymentIntentEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(paymentIntentRepository.save(any(PaymentIntentEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(acquiringBankClient.charge(any(MockBankChargeRequest.class)))
                .thenReturn(new AcquiringOutcome(AcquiringOutcomeType.SUCCEEDED, "tx_tok_1", null, null));
        when(paymentIntentRepository.findById(any(UUID.class)))
                .thenAnswer(invocation -> Optional.of(new PaymentIntentEntity(
                        invocation.getArgument(0), idempotencyKey, orderId, userId, null, 2,
                        new BigDecimal("25.00"), "RUB", "411122******4444", cardToken, "real_blind_hash",
                        PaymentStatus.PROCESSING, Instant.now(FIXED_CLOCK)
                )));

        ChargeResponse response = paymentService.processCharge(request);

        assertThat(response.cardMask()).isEqualTo("411122******4444");
        ArgumentCaptor<MockBankChargeRequest> bankCaptor = ArgumentCaptor.forClass(MockBankChargeRequest.class);
        verify(acquiringBankClient).charge(bankCaptor.capture());
        assertThat(bankCaptor.getValue().cardMask()).isEqualTo("411122******4444");
    }

    @Test
    void shouldFailClosedWhenRedisLockUnavailable() {
        ChargeRequest request = new ChargeRequest(
                UUID.randomUUID(), UUID.randomUUID(), null, 1, new BigDecimal("25.00"), "RUB",
                "4111 2222 3333 4444", null, "idemp_redis_down"
        );
        when(idempotencyService.getCachedEntry("idemp_redis_down")).thenReturn(Optional.empty());
        when(paymentIntentRepository.findByIdempotencyKey("idemp_redis_down")).thenReturn(Optional.empty());
        when(idempotencyService.acquireLock("idemp_redis_down"))
                .thenThrow(new IdempotencyLockUnavailableException("Redis down", new RuntimeException("conn refused")));

        assertThatThrownBy(() -> paymentService.processCharge(request))
                .isInstanceOf(IdempotencyLockUnavailableException.class);
        verify(acquiringBankClient, never()).charge(any());
    }
}
