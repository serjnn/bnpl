package com.bnpl.ledger.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ResolveQuarantineRequest(
        @NotBlank @Size(max = 128) String resolvedBy,
        @NotBlank @Size(max = 512) String notes
) {}
