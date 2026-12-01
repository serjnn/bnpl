-- Initialize schemas for BNPL Microservices
CREATE SCHEMA IF NOT EXISTS checkout_schema;
CREATE SCHEMA IF NOT EXISTS payment_schema;
CREATE SCHEMA IF NOT EXISTS schedule_schema;
CREATE SCHEMA IF NOT EXISTS ledger_schema;
CREATE SCHEMA IF NOT EXISTS pii_schema;
CREATE SCHEMA IF NOT EXISTS bki_schema;
CREATE SCHEMA IF NOT EXISTS scoring_schema;
CREATE SCHEMA IF NOT EXISTS notification_schema;

-- Grant permissions to bnpl_admin
GRANT ALL ON SCHEMA checkout_schema TO bnpl_admin;
GRANT ALL ON SCHEMA payment_schema TO bnpl_admin;
GRANT ALL ON SCHEMA schedule_schema TO bnpl_admin;
GRANT ALL ON SCHEMA ledger_schema TO bnpl_admin;
GRANT ALL ON SCHEMA pii_schema TO bnpl_admin;
GRANT ALL ON SCHEMA bki_schema TO bnpl_admin;
GRANT ALL ON SCHEMA scoring_schema TO bnpl_admin;
GRANT ALL ON SCHEMA notification_schema TO bnpl_admin;

-- Set search path defaults if needed
ALTER USER bnpl_admin SET search_path TO public, checkout_schema, payment_schema, schedule_schema, ledger_schema, pii_schema, bki_schema, scoring_schema, notification_schema;
