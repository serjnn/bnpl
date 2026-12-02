--liquibase formatted sql

--changeset bnpl:004-r2-outbox-skip-locked
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS event_type VARCHAR(64) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS event_key VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS headers JSONB NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS retry_count INT NOT NULL DEFAULT 0;
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS claimed_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS last_error TEXT;
ALTER TABLE outbox_messages ADD COLUMN IF NOT EXISTS published_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE outbox_messages ALTER COLUMN payload TYPE JSONB USING payload::jsonb;

DROP INDEX IF EXISTS idx_checkout_outbox_status_created_at;
CREATE INDEX IF NOT EXISTS idx_checkout_outbox_pending_ready
    ON outbox_messages (next_attempt_at, created_at, id)
    WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS idx_checkout_outbox_inflight_claimed
    ON outbox_messages (claimed_at)
    WHERE status = 'IN_FLIGHT';
