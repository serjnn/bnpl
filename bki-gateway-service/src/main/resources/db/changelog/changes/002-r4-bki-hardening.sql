--liquibase formatted sql

--changeset bnpl:003-r4-bki-queue-hardening
ALTER TABLE bki_export_queue
    ADD COLUMN IF NOT EXISTS retry_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN IF NOT EXISTS last_error VARCHAR(512),
    ADD COLUMN IF NOT EXISTS export_batch_id UUID,
    ADD COLUMN IF NOT EXISTS gost_digest VARCHAR(128),
    ADD COLUMN IF NOT EXISTS exported_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX IF NOT EXISTS idx_bki_export_due_cursor
    ON bki_export_queue (next_attempt_at, id)
    WHERE status = 'PENDING';

CREATE INDEX IF NOT EXISTS idx_bki_export_status_cursor
    ON bki_export_queue (status, created_at DESC, id DESC);
