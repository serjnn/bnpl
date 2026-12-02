package com.bnpl.pii.controller;

import com.bnpl.pii.dto.BatchPiiRequest;
import com.bnpl.pii.dto.CreateProfileRequest;
import com.bnpl.pii.dto.DecryptedPiiResponse;
import com.bnpl.pii.dto.PiiAuditLogResponse;
import com.bnpl.pii.dto.ProfileLookupRequest;
import com.bnpl.pii.dto.ProfileLookupResponse;
import com.bnpl.pii.service.CustomerProfileService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Validated
@RestController
@RequestMapping("/internal/v1/profiles")
public class CustomerProfileController {

    private final CustomerProfileService profileService;

    public CustomerProfileController(CustomerProfileService profileService) {
        this.profileService = profileService;
    }

    @PostMapping
    public ResponseEntity<ProfileLookupResponse> createProfile(@Valid @RequestBody CreateProfileRequest request) {
        ProfileLookupResponse created = profileService.createProfile(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/{userId}")
    public ResponseEntity<ProfileLookupResponse> updateProfile(
            @PathVariable UUID userId,
            @Valid @RequestBody CreateProfileRequest request) {
        return ResponseEntity.ok(profileService.updateProfile(userId, request));
    }

    @DeleteMapping("/{userId}")
    public ResponseEntity<Void> eraseProfile(
            @PathVariable UUID userId,
            Authentication authentication,
            @RequestHeader(value = "X-Access-Reason", required = false) String reason,
            HttpServletRequest servletRequest) {
        profileService.eraseProfile(
                userId, resolveVerifiedCaller(authentication), reason, servletRequest.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{userId}/pii")
    public ResponseEntity<DecryptedPiiResponse> getDecryptedPii(
            @PathVariable UUID userId,
            Authentication authentication,
            @RequestHeader(value = "X-Access-Reason", required = false) String reason,
            HttpServletRequest servletRequest) {
        return ResponseEntity.ok(profileService.getDecryptedPii(
                userId, resolveVerifiedCaller(authentication), reason, servletRequest.getRemoteAddr()));
    }

    @PostMapping("/batch-pii")
    public ResponseEntity<List<DecryptedPiiResponse>> getBatchDecryptedPii(
            @Valid @RequestBody BatchPiiRequest request,
            Authentication authentication,
            @RequestHeader(value = "X-Access-Reason", required = false) String reason,
            HttpServletRequest servletRequest) {
        return ResponseEntity.ok(profileService.getDecryptedPiiBatch(
                request.userIds(), resolveVerifiedCaller(authentication), reason, servletRequest.getRemoteAddr()));
    }

    /**
     * Blind-index lookup via POST JSON body so raw passport/SNILS never appear in URL query logs.
     */
    @PostMapping("/lookup")
    public ResponseEntity<ProfileLookupResponse> lookupProfile(@Valid @RequestBody ProfileLookupRequest request) {
        return ResponseEntity.ok(profileService.lookup(request));
    }

    @GetMapping("/{userId}/audit-logs")
    public ResponseEntity<List<PiiAuditLogResponse>> getAuditLogs(
            @PathVariable UUID userId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant lastAccessedAt,
            @RequestParam(required = false) UUID lastId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return ResponseEntity.ok(profileService.getAuditLogs(userId, lastAccessedAt, lastId, limit));
    }

    private static String resolveVerifiedCaller(Authentication authentication) {
        if (authentication == null || authentication.getName() == null || authentication.getName().isBlank()) {
            throw new IllegalArgumentException("Authenticated service principal is required");
        }
        return authentication.getName();
    }
}
