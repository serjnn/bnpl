package com.bnpl.pii.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "customer_profiles", schema = "pii_schema")
public class CustomerProfileEntity implements Persistable<UUID> {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "phone_masked", nullable = false, length = 32)
    private String phoneMasked;

    @Column(name = "passport_blind_hash", nullable = false, unique = true, length = 64)
    private String passportBlindHash;

    @Column(name = "snils_blind_hash", nullable = false, unique = true, length = 64)
    private String snilsBlindHash;

    @Column(name = "encrypted_pii_blob", nullable = false, columnDefinition = "BYTEA")
    private byte[] encryptedPiiBlob;

    @Column(name = "encrypted_dek", nullable = false, columnDefinition = "BYTEA")
    private byte[] encryptedDek;

    @Column(name = "iv", nullable = false, columnDefinition = "BYTEA")
    private byte[] iv;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean newEntity = true;

    protected CustomerProfileEntity() {
        this.newEntity = false;
    }

    public CustomerProfileEntity(UUID userId,
                                 String phoneMasked,
                                 String passportBlindHash,
                                 String snilsBlindHash,
                                 byte[] encryptedPiiBlob,
                                 byte[] encryptedDek,
                                 byte[] iv,
                                 Instant createdAt) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.phoneMasked = Objects.requireNonNull(phoneMasked, "phoneMasked must not be null");
        this.passportBlindHash = Objects.requireNonNull(passportBlindHash, "passportBlindHash must not be null");
        this.snilsBlindHash = Objects.requireNonNull(snilsBlindHash, "snilsBlindHash must not be null");
        this.encryptedPiiBlob = Objects.requireNonNull(encryptedPiiBlob, "encryptedPiiBlob must not be null");
        this.encryptedDek = Objects.requireNonNull(encryptedDek, "encryptedDek must not be null");
        this.iv = Objects.requireNonNull(iv, "iv must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.version = 0L;
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public UUID getId() {
        return userId;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getPhoneMasked() {
        return phoneMasked;
    }

    public String getPassportBlindHash() {
        return passportBlindHash;
    }

    public String getSnilsBlindHash() {
        return snilsBlindHash;
    }

    public byte[] getEncryptedPiiBlob() {
        return encryptedPiiBlob;
    }

    public byte[] getEncryptedDek() {
        return encryptedDek;
    }

    public byte[] getIv() {
        return iv;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
