--liquibase formatted sql

--changeset bnpl:001-create-customer-profiles
CREATE TABLE IF NOT EXISTS customer_profiles (
    user_id UUID PRIMARY KEY,
    phone_masked VARCHAR(32) NOT NULL,
    passport_blind_hash VARCHAR(64) NOT NULL UNIQUE,
    snils_blind_hash VARCHAR(64) NOT NULL UNIQUE,
    encrypted_pii_blob BYTEA NOT NULL,
    encrypted_dek BYTEA NOT NULL,
    iv BYTEA NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_customer_profiles_passport_hash ON customer_profiles (passport_blind_hash);
CREATE UNIQUE INDEX IF NOT EXISTS idx_customer_profiles_snils_hash ON customer_profiles (snils_blind_hash);

--changeset bnpl:002-create-pii-audit-logs
CREATE TABLE IF NOT EXISTS pii_audit_logs (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    accessor_service VARCHAR(128) NOT NULL,
    reason VARCHAR(255) NOT NULL,
    accessed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_pii_audit_logs_user_id ON pii_audit_logs (user_id, accessed_at);
