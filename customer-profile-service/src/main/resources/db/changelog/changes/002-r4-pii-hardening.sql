--liquibase formatted sql

--changeset bnpl:003-r4-pii-hardening
DROP INDEX IF EXISTS idx_customer_profiles_passport_hash;
DROP INDEX IF EXISTS idx_customer_profiles_snils_hash;

ALTER TABLE customer_profiles ADD COLUMN IF NOT EXISTS kek_version VARCHAR(32) NOT NULL DEFAULT 'v1';
ALTER TABLE customer_profiles ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE pii_audit_logs ADD COLUMN IF NOT EXISTS outcome VARCHAR(32) NOT NULL DEFAULT 'GRANTED';
ALTER TABLE pii_audit_logs ADD COLUMN IF NOT EXISTS trace_id VARCHAR(128);
ALTER TABLE pii_audit_logs ADD COLUMN IF NOT EXISTS client_ip VARCHAR(64);

DROP INDEX IF EXISTS idx_pii_audit_logs_user_id;
CREATE INDEX IF NOT EXISTS idx_pii_audit_logs_user_cursor
    ON pii_audit_logs (user_id, accessed_at DESC, id DESC);
