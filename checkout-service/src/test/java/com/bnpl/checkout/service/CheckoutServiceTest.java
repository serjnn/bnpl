package com.bnpl.checkout.service;

import com.bnpl.checkout.client.PaymentServiceClient;
import com.bnpl.checkout.client.RiskScoringClient;
import com.bnpl.checkout.config.CheckoutProperties;
import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.checkout.domain.OutboxMessageEntity;
import com.bnpl.checkout.dto.CheckoutRequest;
import com.bnpl.checkout.dto.CheckoutResponse;
import com.bnpl.checkout.exception.CheckoutInProgressException;
import com.bnpl.checkout.exception.IdempotencyMismatchException;
import com.bnpl.checkout.repository.BnplOrderRepository;
import com.bnpl.checkout.repository.OutboxMessageRepository;
import com.bnpl.common.enums.OrderStatus;
import com.bnpl.common.enums.PaymentStatus;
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
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CheckoutServiceTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);

    @Mock
    private BnplOrderRepository orderRepository;

    @Mock
    private OutboxMessageRepository outboxMessageRepository;

    @Mock
    private PaymentServiceClient paymentServiceClient;

    @Mock
    private RiskScoringClient riskScoringClient;

    private CheckoutTransactionService transactionService;
    private CheckoutService checkoutService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        CheckoutProperties properties = new CheckoutProperties(
                "http://localhost:8082/v1/payments/charge",
                "http://localhost:8087/v1/scoring/evaluate",
                "pep_1a2b3c4d5e6f7g8h9i0j1k2l3m4n5o6p",
                5000,
                2500
        );
        transactionService = new CheckoutTransactionService(orderRepository, outboxMessageRepository, objectMapper, FIXED_CLOCK);
        checkoutService = new CheckoutService(transactionService, paymentServiceClient, riskScoringClient, properties);

        lenient().when(riskScoringClient.evaluate(any(UUID.class), any(UUID.class), any(BigDecimal.class), anyString()))
                .thenAnswer(inv -> new RiskScoringClient.ScoringResult(
                        UUID.randomUUID(), inv.getArgument(0), "FAST_TRACK", null, 800, "APPROVED", null));
    }

    @Test
    void shouldAuthorizeOrderAndSaveOutboxWhenPaymentSucceeds() {
        UUID userId = UUID.randomUUID();
        String merchantOrderId = "merchant-order-001";
        BigDecimal totalAmount = new BigDecimal("100.00");
        CheckoutRequest request = new CheckoutRequest(userId, merchantOrderId, totalAmount, "4111222233334444");

        stubClaimSuccess(userId, merchantOrderId, totalAmount, request);

        PaymentServiceClient.PaymentResult paymentResult = new PaymentServiceClient.PaymentResult(
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentStatus.SUCCEEDED,
                "tx_bank_123",
                "tok_card_test",
                "411122******4444",
                Instant.now(FIXED_CLOCK)
        );

        when(paymentServiceClient.chargeFirstShare(
                any(UUID.class), eq(userId), eq(new BigDecimal("25.00")), eq("4111222233334444"), any(String.class)))
                .thenReturn(paymentResult);

        CheckoutResponse response = checkoutService.checkout(request);

        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(OrderStatus.AUTHORIZED);
        assertThat(response.firstShareAmount()).isEqualByComparingTo("25.00");
        assertThat(response.cardToken()).isEqualTo("tok_card_test");
        assertThat(response.paymentExternalTxId()).isEqualTo("tx_bank_123");

        ArgumentCaptor<OutboxMessageEntity> outboxCaptor = ArgumentCaptor.forClass(OutboxMessageEntity.class);
        verify(outboxMessageRepository).save(outboxCaptor.capture());
        OutboxMessageEntity outbox = outboxCaptor.getValue();
        assertThat(outbox.getTopic()).isEqualTo("bnpl.orders.events");
        assertThat(outbox.getPayload()).contains(merchantOrderId);
    }

    @Test
    void shouldMarkOrderPaymentUnknownWhenPaymentTimeoutAmbiguous() {
        UUID userId = UUID.randomUUID();
        String merchantOrderId = "merchant-order-timeout";
        BigDecimal totalAmount = new BigDecimal("100.00");
        CheckoutRequest request = new CheckoutRequest(userId, merchantOrderId, totalAmount, "4111222233339999");

        stubClaimSuccess(userId, merchantOrderId, totalAmount, request);

        PaymentServiceClient.PaymentResult unknownResult = new PaymentServiceClient.PaymentResult(
                null, UUID.randomUUID(), PaymentStatus.UNKNOWN, null,
                "PAYMENT_TRANSPORT_AMBIGUOUS", "Read timed out", null, null, null);
        when(paymentServiceClient.chargeFirstShare(
                any(UUID.class), eq(userId), eq(new BigDecimal("25.00")), eq("4111222233339999"), any(String.class)))
                .thenReturn(unknownResult);

        CheckoutResponse response = checkoutService.checkout(request);

        assertThat(response.status()).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
        assertThat(response.rejectionReason()).isEqualTo("PAYMENT_TRANSPORT_AMBIGUOUS");
        verify(outboxMessageRepository, never()).save(any());
    }

    @Test
    void shouldRejectOrderWhenPaymentExplicitlyDeclined() {
        UUID userId = UUID.randomUUID();
        String merchantOrderId = "merchant-order-declined";
        BigDecimal totalAmount = new BigDecimal("100.00");
        CheckoutRequest request = new CheckoutRequest(userId, merchantOrderId, totalAmount, "4111222233330000");

        stubClaimSuccess(userId, merchantOrderId, totalAmount, request);

        PaymentServiceClient.PaymentResult paymentResult = new PaymentServiceClient.PaymentResult(
                UUID.randomUUID(), UUID.randomUUID(), PaymentStatus.FAILED, null,
                "INSUFFICIENT_FUNDS", "Declined", null, null, null);

        when(paymentServiceClient.chargeFirstShare(
                any(UUID.class), eq(userId), eq(new BigDecimal("25.00")), eq("4111222233330000"), any(String.class)))
                .thenReturn(paymentResult);

        CheckoutResponse response = checkoutService.checkout(request);

        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(response.rejectionReason()).isEqualTo("INSUFFICIENT_FUNDS");
        verify(outboxMessageRepository, never()).save(any());
    }

    @Test
    void shouldReturnExistingOrderOrRejectMismatchAndInProgressOnDuplicateMerchantOrderId() {
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String merchantOrderId = "merchant-order-duplicate";
        BigDecimal totalAmount = new BigDecimal("200.00");
        CheckoutRequest request = new CheckoutRequest(userId, merchantOrderId, totalAmount, "4111222233334444");
        String hash = CheckoutService.computeRequestHash(request);

        BnplOrderEntity existingEntity = new BnplOrderEntity(
                orderId, merchantOrderId, userId, totalAmount, "RUB", hash,
                OrderStatus.AUTHORIZED, Instant.now(FIXED_CLOCK)
        );

        when(orderRepository.claimOrderIfAbsent(any(), eq(merchantOrderId), eq(userId), any(), eq("RUB"), eq(hash), any()))
                .thenReturn(0);
        when(orderRepository.findByMerchantOrderId(merchantOrderId)).thenReturn(Optional.of(existingEntity));

        CheckoutResponse response = checkoutService.checkout(request);

        assertThat(response.orderId()).isEqualTo(orderId);
        assertThat(response.status()).isEqualTo(OrderStatus.AUTHORIZED);
        verify(paymentServiceClient, never()).chargeFirstShare(any(), any(), any(), any(), any());

        // Different amount for same merchantOrderId -> IdempotencyMismatchException
        CheckoutRequest mismatched = new CheckoutRequest(userId, merchantOrderId, new BigDecimal("300.00"), "4111222233334444");
        assertThatThrownBy(() -> checkoutService.checkout(mismatched))
                .isInstanceOf(IdempotencyMismatchException.class);

        // Existing order in PAYMENT_PROCESSING -> CheckoutInProgressException
        BnplOrderEntity inProgress = new BnplOrderEntity(
                orderId, merchantOrderId, userId, totalAmount, "RUB", hash,
                OrderStatus.PAYMENT_PROCESSING, Instant.now(FIXED_CLOCK)
        );
        when(orderRepository.findByMerchantOrderId(merchantOrderId)).thenReturn(Optional.of(inProgress));
        assertThatThrownBy(() -> checkoutService.checkout(request))
                .isInstanceOf(CheckoutInProgressException.class);
    }

    @Test
    void shouldUseSharedInstallmentCalculatorRoundingDownForFirstShare() {
        UUID userId = UUID.randomUUID();
        String merchantOrderId = "merchant-order-rounding";
        BigDecimal totalAmount = new BigDecimal("100.03");
        CheckoutRequest request = new CheckoutRequest(userId, merchantOrderId, totalAmount, "4111222233334444");

        stubClaimSuccess(userId, merchantOrderId, totalAmount, request);

        PaymentServiceClient.PaymentResult paymentResult = new PaymentServiceClient.PaymentResult(
                UUID.randomUUID(),
                UUID.randomUUID(),
                PaymentStatus.SUCCEEDED,
                "tx_bank_123",
                "tok_card_test",
                "411122******4444",
                Instant.now(FIXED_CLOCK)
        );

        when(paymentServiceClient.chargeFirstShare(any(UUID.class), eq(userId), eq(new BigDecimal("25.00")), any(), any()))
                .thenReturn(paymentResult);

        CheckoutResponse response = checkoutService.checkout(request);

        assertThat(response.firstShareAmount()).isEqualByComparingTo("25.00");
    }

    @Test
    void shouldRejectOrderAndSkipPaymentWhenRiskScoringRejects() {
        UUID userId = UUID.randomUUID();
        String merchantOrderId = "merchant-order-high-pdn";
        BigDecimal totalAmount = new BigDecimal("75000.00");
        CheckoutRequest request = new CheckoutRequest(userId, merchantOrderId, totalAmount, "4111222233334444");

        stubClaimSuccess(userId, merchantOrderId, totalAmount, request);
        when(riskScoringClient.evaluate(any(UUID.class), eq(userId), eq(totalAmount), anyString()))
                .thenReturn(new RiskScoringClient.ScoringResult(
                        UUID.randomUUID(), UUID.randomUUID(), "HEAVY_TRACK",
                        new BigDecimal("0.90"), 450, "REJECTED", "PDN_EXCEEDS_50_PERCENT"));

        CheckoutResponse response = checkoutService.checkout(request);

        assertThat(response.status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(response.rejectionReason()).isEqualTo("PDN_EXCEEDS_50_PERCENT");
        verify(paymentServiceClient, never()).chargeFirstShare(any(), any(), any(), any(), any());
        verify(outboxMessageRepository, never()).save(any());
    }

    private void stubClaimSuccess(UUID userId, String merchantOrderId, BigDecimal totalAmount, CheckoutRequest request) {
        String hash = CheckoutService.computeRequestHash(request);
        when(orderRepository.claimOrderIfAbsent(
                any(UUID.class), eq(merchantOrderId), eq(userId), any(), eq("RUB"), eq(hash), any()))
                .thenReturn(1);
        when(orderRepository.findByMerchantOrderId(merchantOrderId)).thenAnswer(inv -> Optional.of(
                new BnplOrderEntity(UUID.randomUUID(), merchantOrderId, userId, totalAmount, "RUB", hash,
                        OrderStatus.PAYMENT_PROCESSING, Instant.now(FIXED_CLOCK))));
        when(orderRepository.findById(any(UUID.class))).thenAnswer(inv -> Optional.of(
                new BnplOrderEntity(inv.getArgument(0), merchantOrderId, userId, totalAmount, "RUB", hash,
                        OrderStatus.PAYMENT_PROCESSING, Instant.now(FIXED_CLOCK))));
        when(orderRepository.save(any(BnplOrderEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }
}
