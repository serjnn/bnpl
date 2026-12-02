package com.bnpl.payment.controller;

import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.payment.dto.ChargeRequest;
import com.bnpl.payment.dto.ChargeResponse;
import com.bnpl.payment.dto.TokenizeCardRequest;
import com.bnpl.payment.dto.TokenizeCardResponse;
import com.bnpl.payment.repository.PaymentIntentRepository;
import com.bnpl.payment.service.PaymentService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    private final PaymentService paymentService;
    private final PaymentIntentRepository paymentIntentRepository;

    public PaymentController(PaymentService paymentService, PaymentIntentRepository paymentIntentRepository) {
        this.paymentService = paymentService;
        this.paymentIntentRepository = paymentIntentRepository;
    }

    @PostMapping("/tokenize")
    public ResponseEntity<TokenizeCardResponse> tokenize(@Valid @RequestBody TokenizeCardRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(paymentService.tokenizeCard(request));
    }

    @GetMapping("/tokens/{cardToken}")
    public ResponseEntity<TokenizeCardResponse> getTokenMetadata(@PathVariable String cardToken) {
        return paymentService.resolveCardToken(cardToken)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/charge")
    public ResponseEntity<ChargeResponse> charge(@Valid @RequestBody ChargeRequest request) {
        ChargeResponse response = paymentService.processCharge(request);
        HttpStatus status = response.status() == PaymentStatus.UNKNOWN
                ? HttpStatus.ACCEPTED
                : HttpStatus.OK;
        return ResponseEntity.status(status).body(response);
    }

    @GetMapping("/{id}")
    public ResponseEntity<ChargeResponse> getPaymentIntent(@PathVariable UUID id) {
        return paymentIntentRepository.findById(id)
                .map(ChargeResponse::fromEntity)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/by-idempotency-key/{idempotencyKey}")
    public ResponseEntity<ChargeResponse> getByIdempotencyKey(@PathVariable String idempotencyKey) {
        return paymentIntentRepository.findByIdempotencyKey(idempotencyKey)
                .map(ChargeResponse::fromEntity)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{id}/void")
    public ResponseEntity<ChargeResponse> voidPayment(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "CHECKOUT_TIMEOUT_RECOVERY") String reason) {
        return ResponseEntity.ok(paymentService.voidPayment(id, reason));
    }
}
