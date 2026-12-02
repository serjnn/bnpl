--liquibase formatted sql

--changeset bnpl:006-r4-ledger-hardening splitStatements:false
ALTER TABLE journal_entries ADD COLUMN IF NOT EXISTS reversed_entry_id UUID UNIQUE REFERENCES journal_entries(id);
ALTER TABLE journal_entries ADD COLUMN IF NOT EXISTS currency VARCHAR(3) NOT NULL DEFAULT 'RUB';
ALTER TABLE journal_entries ADD CONSTRAINT chk_journal_entries_currency_len CHECK (char_length(currency) = 3);

ALTER TABLE ledger_lines ADD CONSTRAINT chk_ledger_lines_positive_amount CHECK (amount > 0);
ALTER TABLE ledger_lines ADD CONSTRAINT chk_ledger_lines_direction CHECK (direction IN ('DEBIT', 'CREDIT'));

CREATE INDEX IF NOT EXISTS idx_ledger_lines_account_entry
    ON ledger_lines (account_id, journal_entry_id) INCLUDE (direction, amount);
CREATE INDEX IF NOT EXISTS idx_journal_entries_ref_created
    ON journal_entries (reference_id, created_at);

ALTER TABLE reconciliation_quarantine ADD COLUMN IF NOT EXISTS resolved_by VARCHAR(128);
ALTER TABLE reconciliation_quarantine ADD COLUMN IF NOT EXISTS resolution_notes VARCHAR(512);
ALTER TABLE reconciliation_quarantine ADD COLUMN IF NOT EXISTS resolved_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX IF NOT EXISTS idx_quarantine_cursor
    ON reconciliation_quarantine (status, created_at DESC, id DESC);

CREATE OR REPLACE FUNCTION ledger_schema.forbid_ledger_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'IMMUTABLE_LEDGER_VIOLATION: % on % is forbidden', TG_OP, TG_TABLE_NAME;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_journal_entries_immutable ON ledger_schema.journal_entries;
CREATE TRIGGER trg_journal_entries_immutable
    BEFORE UPDATE OR DELETE ON ledger_schema.journal_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_schema.forbid_ledger_mutation();

DROP TRIGGER IF EXISTS trg_ledger_lines_immutable ON ledger_schema.ledger_lines;
CREATE TRIGGER trg_ledger_lines_immutable
    BEFORE UPDATE OR DELETE ON ledger_schema.ledger_lines
    FOR EACH ROW EXECUTE FUNCTION ledger_schema.forbid_ledger_mutation();

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ledger_app') THEN
        REVOKE UPDATE, DELETE ON ledger_schema.journal_entries, ledger_schema.ledger_lines FROM ledger_app;
    END IF;
END $$;
