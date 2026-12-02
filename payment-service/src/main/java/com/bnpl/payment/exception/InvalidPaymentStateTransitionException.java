package com.bnpl.payment.exception;

public class InvalidPaymentStateTransitionException extends RuntimeException {
    public InvalidPaymentStateTransitionException(String message) {
        super(message);
    }
}
