package com.bnpl.payment.exception;

public class IdempotencyLockUnavailableException extends RuntimeException {
    public IdempotencyLockUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
