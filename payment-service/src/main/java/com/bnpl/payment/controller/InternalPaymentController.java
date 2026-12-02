package com.bnpl.payment.controller;

import com.bnpl.payment.dto.SettledOrderSummary;
import com.bnpl.payment.repository.PaymentIntentRepository;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.data.domain.PageRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Validated
@RestController
@RequestMapping("/internal/v1/payments")
public class InternalPaymentController {

    private final PaymentIntentRepository paymentIntentRepository;
    private final Clock clock;

    public InternalPaymentController(PaymentIntentRepository paymentIntentRepository, Clock clock) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.clock = clock;
    }

    /**
     * Keyset-paginated export of settled payment totals per order for nightly ledger reconciliation.
     */
    @GetMapping("/settled-orders")
    public ResponseEntity<List<SettledOrderSummary>> getSettledOrders(
            @RequestParam(required = false) UUID lastSeenOrderId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant asOf) {
        PageRequest pageRequest = PageRequest.of(0, limit);
        List<SettledOrderSummary> batch;
        if (asOf != null) {
            batch = (lastSeenOrderId == null)
                    ? paymentIntentRepository.findFirstSettledOrderBatchAsOf(asOf, pageRequest)
                    : paymentIntentRepository.findNextSettledOrderBatchAsOf(asOf, lastSeenOrderId, pageRequest);
        } else {
            batch = (lastSeenOrderId == null)
                    ? paymentIntentRepository.findFirstSettledOrderBatch(pageRequest)
                    : paymentIntentRepository.findNextSettledOrderBatch(lastSeenOrderId, pageRequest);
        }
        return ResponseEntity.ok(batch);
    }

    @PostMapping("/settled-orders/lookup")
    public ResponseEntity<List<SettledOrderSummary>> lookupSettledOrders(
            @RequestBody List<UUID> orderIds,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant asOf) {
        if (orderIds == null || orderIds.isEmpty()) {
            return ResponseEntity.ok(List.of());
        }
        Instant cutoff = asOf != null ? asOf : Instant.now(clock);
        return ResponseEntity.ok(paymentIntentRepository.findSettledOrderSummariesByOrderIdsAsOf(orderIds, cutoff));
    }
}
