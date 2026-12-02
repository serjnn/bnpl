package com.bnpl.payment.controller;

import com.bnpl.common.web.BnplProblemDetailSupport;
import com.bnpl.payment.exception.IdempotencyLockUnavailableException;
import com.bnpl.payment.exception.IdempotencyMismatchException;
import com.bnpl.payment.exception.InvalidPaymentStateTransitionException;
import com.bnpl.payment.exception.PaymentInProgressException;
import com.bnpl.payment.exception.PaymentIntentNotFoundException;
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
public class PaymentExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(PaymentExceptionHandler.class);

    private final Clock clock;

    public PaymentExceptionHandler(Clock clock) {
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

    @ExceptionHandler(PaymentIntentNotFoundException.class)
    public ProblemDetail handleNotFound(PaymentIntentNotFoundException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.NOT_FOUND, "PAYMENT_INTENT_NOT_FOUND", ex.getMessage(), "Not Found", clock);
    }

    @ExceptionHandler(IdempotencyMismatchException.class)
    public ProblemDetail handleIdempotencyMismatch(IdempotencyMismatchException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_PARAMETER_MISMATCH",
                ex.getMessage(), "Unprocessable Entity", clock);
    }

    @ExceptionHandler(PaymentInProgressException.class)
    public ProblemDetail handlePaymentInProgress(PaymentInProgressException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "PAYMENT_IN_PROGRESS", ex.getMessage(), "Conflict", clock);
    }

    @ExceptionHandler(InvalidPaymentStateTransitionException.class)
    public ProblemDetail handleInvalidTransition(InvalidPaymentStateTransitionException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "INVALID_PAYMENT_STATE_TRANSITION", ex.getMessage(), "Conflict", clock);
    }

    @ExceptionHandler(IdempotencyLockUnavailableException.class)
    public ProblemDetail handleLockUnavailable(IdempotencyLockUnavailableException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.SERVICE_UNAVAILABLE, "IDEMPOTENCY_UNAVAILABLE",
                "Idempotency store unavailable; retry shortly", "Service Unavailable", clock);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ProblemDetail handleConflict(IllegalStateException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "CONFLICT", ex.getMessage(), "Conflict", clock);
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
