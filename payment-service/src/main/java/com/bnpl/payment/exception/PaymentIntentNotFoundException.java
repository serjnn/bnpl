package com.bnpl.payment.exception;

public class PaymentIntentNotFoundException extends RuntimeException {
    public PaymentIntentNotFoundException(String message) {
        super(message);
    }
}
