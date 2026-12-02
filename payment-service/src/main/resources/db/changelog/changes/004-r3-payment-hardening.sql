--liquibase formatted sql

--changeset bnpl:005-r3-payment-hardening
ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS request_hash VARCHAR(64);
ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS failure_code VARCHAR(64);
ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS failure_reason VARCHAR(512);
ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS settled_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX IF NOT EXISTS idx_payment_intents_card_token
    ON payment_intents (card_token, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_payment_intents_settled_reconcile
    ON payment_intents (order_id) INCLUDE (amount)
    WHERE status = 'SUCCEEDED';

CREATE INDEX IF NOT EXISTS idx_payment_intents_settled_asof
    ON payment_intents (order_id, settled_at)
    WHERE status = 'SUCCEEDED';

CREATE TABLE IF NOT EXISTS payment_methods (
    card_token VARCHAR(128) PRIMARY KEY,
    user_id UUID NOT NULL,
    card_mask VARCHAR(32) NOT NULL,
    card_blind_hash VARCHAR(128) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_payment_methods_user_id
    ON payment_methods (user_id);

CREATE TABLE IF NOT EXISTS webhook_dedup (
    dedup_key VARCHAR(128) PRIMARY KEY,
    payment_intent_id UUID NOT NULL,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
