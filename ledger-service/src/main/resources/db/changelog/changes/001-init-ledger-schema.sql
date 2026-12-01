--liquibase formatted sql

--changeset bnpl:001-create-ledger-accounts
CREATE TABLE IF NOT EXISTS ledger_accounts (
    id UUID PRIMARY KEY,
    code VARCHAR(64) NOT NULL UNIQUE,
    type VARCHAR(32) NOT NULL
);

INSERT INTO ledger_accounts (id, code, type) VALUES
    ('10000000-0000-0000-0000-000000000001', 'ASSET_RECEIVABLES', 'ASSET'),
    ('10000000-0000-0000-0000-000000000002', 'LIABILITY_MERCHANT_PAYABLE', 'LIABILITY'),
    ('10000000-0000-0000-0000-000000000003', 'REVENUE_MDR_FEE', 'REVENUE'),
    ('10000000-0000-0000-0000-000000000004', 'ASSET_ACQUIRING_CLEARING', 'ASSET')
ON CONFLICT (code) DO NOTHING;

--changeset bnpl:002-create-journal-entries
CREATE TABLE IF NOT EXISTS journal_entries (
    id UUID PRIMARY KEY,
    reference_id UUID NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Partial index on active POSTED journal entries as required by spec
CREATE INDEX IF NOT EXISTS idx_journal_entries_posted
    ON journal_entries (reference_id, created_at)
    WHERE status = 'POSTED';

CREATE INDEX IF NOT EXISTS idx_journal_entries_reference_id
    ON journal_entries (reference_id);

--changeset bnpl:003-create-ledger-lines
CREATE TABLE IF NOT EXISTS ledger_lines (
    id UUID PRIMARY KEY,
    journal_entry_id UUID NOT NULL REFERENCES journal_entries(id),
    account_id UUID NOT NULL REFERENCES ledger_accounts(id),
    direction VARCHAR(16) NOT NULL,
    amount NUMERIC(19, 2) NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_ledger_lines_journal_entry ON ledger_lines (journal_entry_id);
CREATE INDEX IF NOT EXISTS idx_ledger_lines_account ON ledger_lines (account_id);

--changeset bnpl:004-create-reconciliation-quarantine
CREATE TABLE IF NOT EXISTS reconciliation_quarantine (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    expected_amount NUMERIC(19, 2) NOT NULL,
    actual_amount NUMERIC(19, 2) NOT NULL,
    reason VARCHAR(255) NOT NULL,
    status VARCHAR(32) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_quarantine_status_order ON reconciliation_quarantine (status, order_id);

--changeset bnpl:005-create-processed-events
CREATE TABLE IF NOT EXISTS processed_events (
    event_id UUID PRIMARY KEY,
    processed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
