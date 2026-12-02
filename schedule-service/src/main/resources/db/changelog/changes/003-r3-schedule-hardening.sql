--liquibase formatted sql

--changeset bnpl:005-r3-schedule-hardening
ALTER TABLE installments ADD COLUMN IF NOT EXISTS processing_started_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE installments ADD COLUMN IF NOT EXISTS retry_count INT NOT NULL DEFAULT 0;
ALTER TABLE installments ADD COLUMN IF NOT EXISTS next_retry_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE installments ADD COLUMN IF NOT EXISTS max_retries INT NOT NULL DEFAULT 3;
ALTER TABLE installments ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP WITH TIME ZONE;

DROP INDEX IF EXISTS idx_installments_due_cursor;
CREATE INDEX IF NOT EXISTS idx_installments_pending_due_id
    ON installments (due_date, id)
    WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS idx_installments_grace_retry
    ON installments (next_retry_at, id)
    WHERE status = 'GRACE_PERIOD';
CREATE INDEX IF NOT EXISTS idx_installments_processing_stuck
    ON installments (processing_started_at, id)
    WHERE status = 'PROCESSING';

DROP TABLE IF EXISTS shedlock;
