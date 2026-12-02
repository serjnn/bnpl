package com.bnpl.scoring.service;

public class StopListEntryNotFoundException extends RuntimeException {
    public StopListEntryNotFoundException(String message) {
        super(message);
    }
}
