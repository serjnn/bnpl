package com.bnpl.pii.controller;

import com.bnpl.pii.dto.CreateProfileRequest;
import com.bnpl.pii.dto.DecryptedPiiResponse;
import com.bnpl.pii.dto.PiiAuditLogResponse;
import com.bnpl.pii.dto.ProfileLookupResponse;
import com.bnpl.pii.service.CustomerProfileService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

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

    @GetMapping("/{userId}/pii")
    public ResponseEntity<DecryptedPiiResponse> getDecryptedPii(
            @PathVariable UUID userId,
            @RequestHeader(value = "X-Caller-Service", required = false) String callerService,
            @RequestHeader(value = "X-Access-Reason", required = false) String reason) {
        return ResponseEntity.ok(profileService.getDecryptedPii(userId, callerService, reason));
    }

    @GetMapping("/lookup")
    public ResponseEntity<ProfileLookupResponse> lookupProfile(
            @RequestParam(required = false) String passport,
            @RequestParam(required = false) String snils) {
        return ResponseEntity.ok(profileService.lookup(passport, snils));
    }

    @GetMapping("/{userId}/audit-logs")
    public ResponseEntity<List<PiiAuditLogResponse>> getAuditLogs(@PathVariable UUID userId) {
        return ResponseEntity.ok(profileService.getAuditLogs(userId));
    }
}
