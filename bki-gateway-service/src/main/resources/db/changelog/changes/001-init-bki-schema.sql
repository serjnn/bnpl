--liquibase formatted sql

--changeset bnpl:001-create-bki-export-queue
CREATE TABLE IF NOT EXISTS bki_export_queue (
    id UUID PRIMARY KEY,
    contract_id UUID NOT NULL,
    user_id UUID NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Cursor pagination index as required by spec
CREATE INDEX IF NOT EXISTS idx_bki_export_queue_cursor ON bki_export_queue (status, id);

--changeset bnpl:002-create-processed-events
CREATE TABLE IF NOT EXISTS processed_events (
    event_id UUID PRIMARY KEY,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
