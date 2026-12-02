package com.bnpl.ledger.domain;

public class DuplicateReversalException extends RuntimeException {
    public DuplicateReversalException(String message) {
        super(message);
    }
}
