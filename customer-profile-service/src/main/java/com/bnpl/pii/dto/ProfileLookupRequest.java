package com.bnpl.pii.dto;

public record ProfileLookupRequest(
        String passportNumber,
        String snils
) {
    public ProfileLookupRequest {
        boolean hasPassport = passportNumber != null && !passportNumber.isBlank();
        boolean hasSnils = snils != null && !snils.isBlank();
        if (!hasPassport && !hasSnils) {
            throw new IllegalArgumentException("Either passportNumber or snils must be provided");
        }
    }
}
