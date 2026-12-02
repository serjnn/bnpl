package com.bnpl.payment.controller;

import com.bnpl.common.web.BnplProblemDetailSupport;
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
