package com.bnpl.common.crypto;

import java.util.UUID;

public final class CardUtils {

    private static final int MIN_PAN_LENGTH = 13;
    private static final int MAX_PAN_LENGTH = 19;

    private CardUtils() {}

    /**
     * Strips formatting spaces/hyphens and validates that the PAN contains 13 to 19 ASCII digits.
     */
    public static String normalizeAndValidatePan(String pan) {
        if (pan == null || pan.isBlank()) {
            throw new IllegalArgumentException("PAN must not be null or blank");
        }
        StringBuilder digits = new StringBuilder(MAX_PAN_LENGTH);
        for (int i = 0; i < pan.length(); i++) {
            char ch = pan.charAt(i);
            if (ch == ' ' || ch == '-') {
                continue;
            }
            if (ch < '0' || ch > '9') {
                throw new IllegalArgumentException("PAN must contain only digits, spaces, or hyphens");
            }
            digits.append(ch);
        }
        int length = digits.length();
        if (length < MIN_PAN_LENGTH || length > MAX_PAN_LENGTH) {
            throw new IllegalArgumentException("PAN must contain between 13 and 19 digits");
        }
        return digits.toString();
    }

    /**
     * Verifies standard Luhn check digit on a PAN.
     */
    public static boolean isValidLuhn(String pan) {
        String cleanPan;
        try {
            cleanPan = normalizeAndValidatePan(pan);
        } catch (IllegalArgumentException e) {
            return false;
        }
        int sum = 0;
        boolean doubleDigit = false;
        for (int i = cleanPan.length() - 1; i >= 0; i--) {
            int digit = cleanPan.charAt(i) - '0';
            if (doubleDigit) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            doubleDigit = !doubleDigit;
        }
        return sum % 10 == 0;
    }

    /**
     * Masks PAN keeping first 6 and last 4 digits (e.g. 411111******1111).
     */
    public static String maskCard(String pan) {
        if (pan == null) {
            return null;
        }
        String cleanPan = normalizeAndValidatePan(pan);
        int length = cleanPan.length();
        String prefix = cleanPan.substring(0, 6);
        String suffix = cleanPan.substring(length - 4);
        String masked = "*".repeat(length - 10);
        return prefix + masked + suffix;
    }

    /**
     * Generates an HMAC-SHA256 blind hash of the clean PAN using the provided pepper.
     */
    public static String calculateBlindHash(String pan, String pepper) {
        if (pepper == null || pepper.isBlank()) {
            throw new IllegalArgumentException("PAN and pepper must not be null or blank");
        }
        String cleanPan = normalizeAndValidatePan(pan);
        return HmacUtils.computeHmacHex(cleanPan, pepper);
    }

    /**
     * Generates a unique opaque card token for safe persistence.
     */
    public static String generateCardToken() {
        return "tok_" + UUID.randomUUID().toString().replace("-", "");
    }
}
