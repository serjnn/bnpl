--liquibase formatted sql

--changeset bnpl:003-r5-scoring-hardening
ALTER TABLE scoring_decisions
    ALTER COLUMN pdn_ratio TYPE NUMERIC(9, 4);

ALTER TABLE card_stop_list
    ADD COLUMN IF NOT EXISTS active BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_card_stop_list_active_cursor
    ON card_stop_list (created_at DESC, card_blind_hash DESC)
    WHERE active = TRUE;

CREATE TABLE IF NOT EXISTS customer_exposure (
    user_id UUID PRIMARY KEY,
    active_exposure NUMERIC(19, 2) NOT NULL DEFAULT 0.00,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS processed_events (
    event_id UUID PRIMARY KEY,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
