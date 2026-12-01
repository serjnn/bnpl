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
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.function.Supplier;

@Service
public class EnvelopeEncryptionService {

    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int AES_256_KEY_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    public record EncryptedEnvelope(byte[] encryptedPiiBlob, byte[] encryptedDek, byte[] iv) {}

    private final PiiCryptoProperties properties;
    private final ObjectMapper objectMapper;
    private final SecureRandom secureRandom;

    public EnvelopeEncryptionService(PiiCryptoProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.secureRandom = new SecureRandom();
        validateMasterKek(properties.masterKekBase64());
    }

    /**
     * Encrypts PII using a fresh per-record 256-bit DEK (AES-256-GCM) and wraps the DEK with the Master KEK.
     * Must be executed strictly outside database transactions.
     */
    public EncryptedEnvelope encrypt(PiiPayload payload) {
        return encrypt(payload, this::generateRandomDek);
    }

    EncryptedEnvelope encrypt(PiiPayload payload, Supplier<byte[]> dekSupplier) {
        byte[] dekBytes = dekSupplier.get();
        byte[] plaintextBytes = null;
        byte[] kekBytes = null;

        try {
            if (dekBytes == null || dekBytes.length != AES_256_KEY_BYTES) {
                throw new IllegalArgumentException("DEK must be exactly 32 bytes (256-bit AES)");
            }

            // FINTECH-CRITICAL: Envelope encryption with fresh random 12-byte IV per record ensures
            // semantic security (identical PII encrypted twice yields distinct ciphertexts & IVs).
            byte[] dataIv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(dataIv);

            plaintextBytes = objectMapper.writeValueAsBytes(payload);
            byte[] encryptedPiiBlob = aesGcmEncrypt(dekBytes, dataIv, plaintextBytes);

            kekBytes = decodeMasterKek();
            byte[] wrapIv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(wrapIv);
            byte[] wrappedDekCiphertext = aesGcmEncrypt(kekBytes, wrapIv, dekBytes);

            byte[] encryptedDek = ByteBuffer.allocate(GCM_IV_BYTES + wrappedDekCiphertext.length)
                    .put(wrapIv)
                    .put(wrappedDekCiphertext)
                    .array();

            return new EncryptedEnvelope(encryptedPiiBlob, encryptedDek, dataIv);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to envelope-encrypt PII payload", e);
        } finally {
            // FINTECH-CRITICAL: Memory hygiene — overwrite raw DEK, KEK, and plaintext PII byte arrays
            // immediately after encryption to reduce exposure in heap dumps or swap memory.
            wipe(dekBytes);
            wipe(plaintextBytes);
            wipe(kekBytes);
        }
    }

    /**
     * Unwraps the per-record DEK using the Master KEK and decrypts the AES-256-GCM PII blob.
     * Must be executed strictly outside database transactions.
     */
    public PiiPayload decrypt(byte[] encryptedPiiBlob, byte[] encryptedDek, byte[] dataIv) {
        byte[] kekBytes = null;
        byte[] dekBytes = null;
        byte[] plaintextBytes = null;

        try {
            if (encryptedDek == null || encryptedDek.length <= GCM_IV_BYTES) {
                throw new IllegalArgumentException("Invalid encrypted DEK payload");
            }
            if (dataIv == null || dataIv.length != GCM_IV_BYTES) {
                throw new IllegalArgumentException("Invalid GCM IV length");
            }

            byte[] wrapIv = Arrays.copyOfRange(encryptedDek, 0, GCM_IV_BYTES);
            byte[] wrappedDekCiphertext = Arrays.copyOfRange(encryptedDek, GCM_IV_BYTES, encryptedDek.length);

            kekBytes = decodeMasterKek();
            dekBytes = aesGcmDecrypt(kekBytes, wrapIv, wrappedDekCiphertext);
            plaintextBytes = aesGcmDecrypt(dekBytes, dataIv, encryptedPiiBlob);

            return objectMapper.readValue(plaintextBytes, PiiPayload.class);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to decrypt PII envelope", e);
        } finally {
            // FINTECH-CRITICAL: Memory hygiene — zero out unwrapped DEK, KEK, and decrypted PII bytes
            // immediately after deserialization so raw keys and sensitive attributes do not linger in RAM.
            wipe(dekBytes);
            wipe(plaintextBytes);
            wipe(kekBytes);
        }
    }

    /**
     * Computes deterministic HMAC-SHA256 blind index for O(1) equality lookups without decrypting records.
     */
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

    private byte[] decodeMasterKek() {
        byte[] decoded = Base64.getDecoder().decode(properties.masterKekBase64());
        if (decoded.length != AES_256_KEY_BYTES) {
            wipe(decoded);
            throw new IllegalStateException("Master KEK must decode to 32 bytes (256-bit AES)");
        }
        return decoded;
    }

    private void validateMasterKek(String kekBase64) {
        byte[] decoded = null;
        try {
            decoded = Base64.getDecoder().decode(kekBase64);
            if (decoded.length != AES_256_KEY_BYTES) {
                throw new IllegalStateException("Master KEK must decode to 32 bytes (256-bit AES)");
            }
        } finally {
            wipe(decoded);
        }
    }

    private byte[] aesGcmEncrypt(byte[] keyBytes, byte[] iv, byte[] plaintext) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
        SecretKeySpec keySpec = new SecretKeySpec(keyBytes, "AES");
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
        return cipher.doFinal(plaintext);
    }

    private byte[] aesGcmDecrypt(byte[] keyBytes, byte[] iv, byte[] ciphertext) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
        SecretKeySpec keySpec = new SecretKeySpec(keyBytes, "AES");
        cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
        return cipher.doFinal(ciphertext);
    }

    private static void wipe(byte[] sensitive) {
        if (sensitive != null) {
            Arrays.fill(sensitive, (byte) 0);
        }
    }
}
