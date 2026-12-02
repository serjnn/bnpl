package com.bnpl.common.web;

import org.slf4j.Logger;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Shared RFC 7807 ProblemDetail builder ensuring uniform API errors and zero stack/internal-detail leaks on 5xx.
 */
public final class BnplProblemDetailSupport {

    private BnplProblemDetailSupport() {}

    public static ProblemDetail validationError(MethodArgumentNotValidException ex, Clock clock) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            fieldErrors.put(error.getField(), error.getDefaultMessage());
        }
        ProblemDetail problem = create(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                "Request validation failed", "Validation failed", clock);
        problem.setProperty("fieldErrors", fieldErrors);
        return problem;
    }

    public static ProblemDetail create(HttpStatus status,
                                       String errorCode,
                                       String detail,
                                       String title,
                                       Clock clock) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setType(URI.create("urn:bnpl:error:" + errorCode.toLowerCase()));
        problem.setProperty("errorCode", errorCode);
        problem.setProperty("timestamp", Instant.now(clock));
        String correlationId = MDC.get(CorrelationConstants.CORRELATION_ID_MDC_KEY);
        if (correlationId != null && !correlationId.isBlank()) {
            problem.setProperty("correlationId", correlationId);
        }
        return problem;
    }

    public static ProblemDetail internalServerError(Exception ex, Logger log, Clock clock) {
        String errorId = UUID.randomUUID().toString();
        log.error("Unhandled exception [errorId={}]: {}", errorId, ex.getMessage(), ex);
        ProblemDetail problem = create(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_SERVER_ERROR",
                "An unexpected internal error occurred. Reference errorId=" + errorId,
                "Internal Server Error",
                clock
        );
        problem.setProperty("errorId", errorId);
        return problem;
    }
}
