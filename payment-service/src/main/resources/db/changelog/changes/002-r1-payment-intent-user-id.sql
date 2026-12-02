--liquibase formatted sql

--changeset bnpl:003-r1-payment-intent-user-currency
ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS user_id UUID;
UPDATE payment_intents SET user_id = '00000000-0000-0000-0000-000000000000' WHERE user_id IS NULL;
ALTER TABLE payment_intents ALTER COLUMN user_id SET NOT NULL;

ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS installment_number INT;
ALTER TABLE payment_intents ADD COLUMN IF NOT EXISTS currency VARCHAR(3) NOT NULL DEFAULT 'RUB';

CREATE INDEX IF NOT EXISTS idx_payment_intents_user_id ON payment_intents (user_id);
