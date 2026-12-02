package com.bnpl.ledger.controller;

import com.bnpl.common.web.BnplProblemDetailSupport;
import com.bnpl.ledger.domain.DuplicateReversalException;
import com.bnpl.ledger.domain.ImmutableLedgerException;
import com.bnpl.ledger.domain.QuarantineNotFoundException;
import com.bnpl.ledger.domain.UnbalancedJournalEntryException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Clock;

@RestControllerAdvice
public class LedgerExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(LedgerExceptionHandler.class);

    private final Clock clock;

    public LedgerExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidationExceptions(MethodArgumentNotValidException ex) {
        return BnplProblemDetailSupport.validationError(ex, clock);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ProblemDetail handleConstraintViolation(ConstraintViolationException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.BAD_REQUEST, "CONSTRAINT_VIOLATION", ex.getMessage(), "Bad Request", clock);
    }

    @ExceptionHandler(UnbalancedJournalEntryException.class)
    public ProblemDetail handleUnbalancedEntry(UnbalancedJournalEntryException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.UNPROCESSABLE_ENTITY, "UNBALANCED_JOURNAL_ENTRY", ex.getMessage(), "Unprocessable Entity", clock);
    }

    @ExceptionHandler(DuplicateReversalException.class)
    public ProblemDetail handleDuplicateReversal(DuplicateReversalException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "DUPLICATE_REVERSAL", ex.getMessage(), "Conflict", clock);
    }

    @ExceptionHandler(QuarantineNotFoundException.class)
    public ProblemDetail handleQuarantineNotFound(QuarantineNotFoundException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.NOT_FOUND, "QUARANTINE_NOT_FOUND", ex.getMessage(), "Not Found", clock);
    }

    @ExceptionHandler(ImmutableLedgerException.class)
    public ProblemDetail handleImmutableLedger(ImmutableLedgerException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "IMMUTABLE_LEDGER", ex.getMessage(), "Conflict", clock);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleBadRequest(IllegalArgumentException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.BAD_REQUEST, "BAD_REQUEST", ex.getMessage(), "Bad Request", clock);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneralError(Exception ex) {
        return BnplProblemDetailSupport.internalServerError(ex, log, clock);
    }
}
