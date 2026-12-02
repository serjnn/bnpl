package com.bnpl.scoring.controller;

import com.bnpl.common.web.BnplProblemDetailSupport;
import com.bnpl.scoring.service.StopListEntryNotFoundException;
import com.bnpl.scoring.service.VelocityUnavailableException;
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
public class RiskScoringExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(RiskScoringExceptionHandler.class);

    private final Clock clock;

    public RiskScoringExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidationExceptions(MethodArgumentNotValidException ex) {
        return BnplProblemDetailSupport.validationError(ex, clock);
    }

    @ExceptionHandler(StopListEntryNotFoundException.class)
    public ProblemDetail handleNotFound(StopListEntryNotFoundException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), "Not Found", clock);
    }

    @ExceptionHandler(VelocityUnavailableException.class)
    public ProblemDetail handleVelocityUnavailable(VelocityUnavailableException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.SERVICE_UNAVAILABLE, "VELOCITY_CHECK_UNAVAILABLE", ex.getMessage(),
                "Service Unavailable", clock);
    }

    @ExceptionHandler({IllegalArgumentException.class, ConstraintViolationException.class})
    public ProblemDetail handleBadRequest(Exception ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.BAD_REQUEST, "BAD_REQUEST", ex.getMessage(), "Bad Request", clock);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneralError(Exception ex) {
        return BnplProblemDetailSupport.internalServerError(ex, log, clock);
    }
}
