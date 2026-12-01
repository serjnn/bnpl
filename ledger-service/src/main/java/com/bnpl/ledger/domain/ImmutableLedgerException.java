package com.bnpl.ledger.domain;

public class ImmutableLedgerException extends RuntimeException {
    public ImmutableLedgerException(String message) {
        super(message);
    }
}
