--liquibase formatted sql

--changeset bnpl:005-r3-checkout-hardening
ALTER TABLE bnpl_orders ADD COLUMN IF NOT EXISTS currency VARCHAR(3) NOT NULL DEFAULT 'RUB';
ALTER TABLE bnpl_orders ADD COLUMN IF NOT EXISTS request_hash VARCHAR(64);
ALTER TABLE bnpl_orders ADD COLUMN IF NOT EXISTS payment_intent_id UUID;
ALTER TABLE bnpl_orders ADD COLUMN IF NOT EXISTS payment_external_tx_id VARCHAR(128);
ALTER TABLE bnpl_orders ADD COLUMN IF NOT EXISTS card_token VARCHAR(128);
ALTER TABLE bnpl_orders ADD COLUMN IF NOT EXISTS rejection_reason VARCHAR(256);
ALTER TABLE bnpl_orders ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX IF NOT EXISTS idx_bnpl_orders_payment_unknown
    ON bnpl_orders (created_at, id)
    WHERE status = 'PAYMENT_UNKNOWN';
