package com.bnpl.ledger.domain;

public class QuarantineNotFoundException extends RuntimeException {
    public QuarantineNotFoundException(String message) {
        super(message);
    }
}
