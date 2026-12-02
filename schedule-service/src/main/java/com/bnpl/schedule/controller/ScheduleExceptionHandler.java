package com.bnpl.schedule.controller;

import com.bnpl.common.web.BnplProblemDetailSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Clock;

@RestControllerAdvice
public class ScheduleExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ScheduleExceptionHandler.class);

    private final Clock clock;

    public ScheduleExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidationExceptions(MethodArgumentNotValidException ex) {
        return BnplProblemDetailSupport.validationError(ex, clock);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleBadRequest(IllegalArgumentException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.BAD_REQUEST, "BAD_REQUEST", ex.getMessage(), "Bad Request", clock);
    }

    @ExceptionHandler({IllegalStateException.class, ObjectOptimisticLockingFailureException.class})
    public ProblemDetail handleConflict(Exception ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "CONFLICT", "Concurrent state conflict", "Conflict", clock);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneralError(Exception ex) {
        return BnplProblemDetailSupport.internalServerError(ex, log, clock);
    }
}
