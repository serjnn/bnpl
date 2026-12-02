package com.bnpl.pii.controller;

import com.bnpl.common.web.BnplProblemDetailSupport;
import com.bnpl.pii.service.ProfileNotFoundException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Clock;
import java.util.Locale;

@RestControllerAdvice
public class CustomerProfileExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(CustomerProfileExceptionHandler.class);

    private final Clock clock;

    public CustomerProfileExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidationExceptions(MethodArgumentNotValidException ex) {
        return BnplProblemDetailSupport.validationError(ex, clock);
    }

    @ExceptionHandler(ProfileNotFoundException.class)
    public ProblemDetail handleNotFound(ProfileNotFoundException ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.NOT_FOUND, "NOT_FOUND", ex.getMessage(), "Not Found", clock);
    }

    @ExceptionHandler({IllegalArgumentException.class, MissingRequestHeaderException.class,
            ConstraintViolationException.class})
    public ProblemDetail handleBadRequest(Exception ex) {
        return BnplProblemDetailSupport.create(
                HttpStatus.BAD_REQUEST, "BAD_REQUEST", ex.getMessage(), "Bad Request", clock);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleConflict(DataIntegrityViolationException ex) {
        String msg = ex.getMostSpecificCause() != null ? ex.getMostSpecificCause().getMessage() : ex.getMessage();
        String lower = msg != null ? msg.toLowerCase(Locale.ROOT) : "";
        if (lower.contains("customer_profiles_pkey") || lower.contains("(user_id)")) {
            return BnplProblemDetailSupport.create(
                    HttpStatus.CONFLICT, "PROFILE_ALREADY_EXISTS",
                    "Customer profile already exists for userId", "Conflict", clock);
        }
        return BnplProblemDetailSupport.create(
                HttpStatus.CONFLICT, "DUPLICATE_IDENTITY_DOCUMENT",
                "Duplicate passport or SNILS blind index", "Conflict", clock);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneralError(Exception ex) {
        return BnplProblemDetailSupport.internalServerError(ex, log, clock);
    }
}
