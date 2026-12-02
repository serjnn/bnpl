package com.bnpl.pii.service;

import com.bnpl.common.crypto.HmacUtils;
import com.bnpl.pii.config.PiiCryptoProperties;
import com.bnpl.pii.dto.PiiPayload;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class EnvelopeEncryptionService {

    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int AES_256_KEY_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    public record EncryptedEnvelope(
            byte[] encryptedPiiBlob,
            byte[] encryptedDek,
            byte[] iv,
            String kekVersion
    ) {}

    private final PiiCryptoProperties properties;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom;

    public EnvelopeEncryptionService(PiiCryptoProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.secureRandom = new SecureRandom();
        validateAllKeks(properties);
    }

    /**
     * Encrypts PII using a fresh per-record 256-bit DEK (AES-256-GCM) with {@code userId} bound as AAD
     * on both data encryption and DEK wrapping to prevent cross-row ciphertext swapping.
     */
    public EncryptedEnvelope encrypt(UUID userId, PiiPayload payload) {
        return encrypt(userId, payload, this::generateRandomDek);
    }

    EncryptedEnvelope encrypt(UUID userId, PiiPayload payload, Supplier<byte[]> dekSupplier) {
        byte[] dekBytes = dekSupplier.get();
        byte[] plaintextBytes = null;
        byte[] kekBytes = null;
        String activeVersion = properties.activeKekVersion();

        try {
            if (userId == null) {
                throw new IllegalArgumentException("userId must not be null for AAD binding");
            }
            if (dekBytes == null || dekBytes.length != AES_256_KEY_BYTES) {
                throw new IllegalArgumentException("DEK must be exactly 32 bytes (256-bit AES)");
            }

            byte[] aad = userId.toString().getBytes(StandardCharsets.UTF_8);
            byte[] dataIv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(dataIv);

            plaintextBytes = objectMapper.writeValueAsBytes(payload);
            byte[] encryptedPiiBlob = aesGcmEncrypt(dekBytes, dataIv, plaintextBytes, aad);

            kekBytes = decodeKek(activeVersion);
            byte[] wrapIv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(wrapIv);
            byte[] wrappedDekCiphertext = aesGcmEncrypt(kekBytes, wrapIv, dekBytes, aad);

            byte[] encryptedDek = ByteBuffer.allocate(GCM_IV_BYTES + wrappedDekCiphertext.length)
                    .put(wrapIv)
                    .put(wrappedDekCiphertext)
                    .array();

            return new EncryptedEnvelope(encryptedPiiBlob, encryptedDek, dataIv, activeVersion);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to envelope-encrypt PII payload", e);
        } finally {
            wipe(dekBytes);
            wipe(plaintextBytes);
            wipe(kekBytes);
        }
    }

    /**
     * Unwraps the per-record DEK using the record's {@code kekVersion} and verifies {@code userId} AAD.
     * Must be executed strictly outside database transactions.
     */
    public PiiPayload decrypt(UUID userId,
                              String kekVersion,
                              byte[] encryptedPiiBlob,
                              byte[] encryptedDek,
                              byte[] dataIv) {
        byte[] kekBytes = null;
        byte[] dekBytes = null;
        byte[] plaintextBytes = null;

        try {
            if (userId == null) {
                throw new IllegalArgumentException("userId must not be null for AAD verification");
            }
            if (encryptedDek == null || encryptedDek.length <= GCM_IV_BYTES) {
                throw new IllegalArgumentException("Invalid encrypted DEK payload");
            }
            if (dataIv == null || dataIv.length != GCM_IV_BYTES) {
                throw new IllegalArgumentException("Invalid GCM IV length");
            }

            byte[] aad = userId.toString().getBytes(StandardCharsets.UTF_8);
            byte[] wrapIv = Arrays.copyOfRange(encryptedDek, 0, GCM_IV_BYTES);
            byte[] wrappedDekCiphertext = Arrays.copyOfRange(encryptedDek, GCM_IV_BYTES, encryptedDek.length);

            String effectiveVersion = (kekVersion == null || kekVersion.isBlank()) ? "v1" : kekVersion;
            kekBytes = decodeKek(effectiveVersion);
            dekBytes = aesGcmDecrypt(kekBytes, wrapIv, wrappedDekCiphertext, aad);
            plaintextBytes = aesGcmDecrypt(dekBytes, dataIv, encryptedPiiBlob, aad);

            return objectMapper.readValue(plaintextBytes, PiiPayload.class);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to decrypt PII envelope", e);
        } finally {
            wipe(dekBytes);
            wipe(plaintextBytes);
            wipe(kekBytes);
        }
    }

    public String computePassportBlindHash(String rawPassport) {
        String normalized = rawPassport.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        return HmacUtils.computeHmacHex(normalized, properties.blindIndexPepper());
    }

    public String computeSnilsBlindHash(String rawSnils) {
        String normalized = rawSnils.replaceAll("[\\s-]", "");
        return HmacUtils.computeHmacHex(normalized, properties.blindIndexPepper());
    }

    public String maskPhone(String rawPhone) {
        String clean = rawPhone.replaceAll("[\\s()-]", "");
        if (clean.length() <= 4) {
            return "*".repeat(clean.length());
        }
        int visiblePrefix = Math.min(5, Math.max(0, clean.length() - 4));
        int maskedLen = clean.length() - visiblePrefix - 4;
        if (maskedLen <= 0) {
            return "*".repeat(clean.length() - 4) + clean.substring(clean.length() - 4);
        }
        return clean.substring(0, visiblePrefix) + "*".repeat(maskedLen) + clean.substring(clean.length() - 4);
    }

    private byte[] generateRandomDek() {
        byte[] dek = new byte[AES_256_KEY_BYTES];
        secureRandom.nextBytes(dek);
        return dek;
    }

    private byte[] decodeKek(String kekVersion) {
        String base64 = properties.kekRing().get(kekVersion);
        if (base64 == null && (kekVersion.equals(properties.activeKekVersion()) || "v1".equals(kekVersion))) {
            base64 = properties.masterKekBase64();
        }
        if (base64 == null || base64.isBlank()) {
            throw new IllegalStateException("Unknown KEK version: " + kekVersion);
        }
        byte[] decoded = Base64.getDecoder().decode(base64);
        if (decoded.length != AES_256_KEY_BYTES) {
            wipe(decoded);
            throw new IllegalStateException("Master KEK must decode to 32 bytes (256-bit AES)");
        }
        return decoded;
    }

    private void validateAllKeks(PiiCryptoProperties props) {
        byte[] primary = null;
        try {
            primary = decodeKek(props.activeKekVersion());
        } finally {
            wipe(primary);
        }
        for (String version : props.kekRing().keySet()) {
            byte[] ringKey = null;
            try {
                ringKey = decodeKek(version);
            } finally {
                wipe(ringKey);
            }
        }
    }

    private byte[] aesGcmEncrypt(byte[] keyBytes, byte[] iv, byte[] plaintext, byte[] aad)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
        SecretKeySpec keySpec = new SecretKeySpec(keyBytes, "AES");
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(aad);
        return cipher.doFinal(plaintext);
    }

    private byte[] aesGcmDecrypt(byte[] keyBytes, byte[] iv, byte[] ciphertext, byte[] aad)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
        SecretKeySpec keySpec = new SecretKeySpec(keyBytes, "AES");
        cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(aad);
        return cipher.doFinal(ciphertext);
    }

    private static void wipe(byte[] sensitive) {
        if (sensitive != null) {
            Arrays.fill(sensitive, (byte) 0);
        }
    }
}
