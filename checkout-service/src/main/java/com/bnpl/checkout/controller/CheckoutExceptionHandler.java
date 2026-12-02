package com.bnpl.checkout.controller;

import com.bnpl.checkout.exception.CheckoutInProgressException;
import com.bnpl.checkout.exception.IdempotencyMismatchException;
import com.bnpl.common.web.BnplProblemDetailSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Clock;

@RestControllerAdvice
public class CheckoutExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(CheckoutExceptionHandler.class);

    private final Clock clock;

    public CheckoutExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidationExceptions(MethodArgumentNotValidException ex) {
        return BnplProblemDetailSupport.validationError(ex, clock);
    }

    @ExceptionHandler(CheckoutInProgressException.class)
    public ProblemDetail handleCheckoutInProgress(CheckoutInProgressException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "CHECKOUT_IN_PROGRESS", ex.getMessage(), "Conflict", clock);
    }

    @ExceptionHandler(IdempotencyMismatchException.class)
    public ProblemDetail handleIdempotencyMismatch(IdempotencyMismatchException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_PARAMETER_MISMATCH",
                ex.getMessage(), "Unprocessable Entity", clock);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleBadRequest(IllegalArgumentException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.BAD_REQUEST, "BAD_REQUEST", ex.getMessage(), "Bad Request", clock);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ProblemDetail handleConflict(IllegalStateException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "CONFLICT", ex.getMessage(), "Conflict", clock);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneralError(Exception ex) {
        return BnplProblemDetailSupport.internalServerError(ex, log, clock);
    }
}
