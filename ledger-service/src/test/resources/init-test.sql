REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE ROLE ledger_migrator LOGIN PASSWORD 'LedgerMigratorPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE ledger_app LOGIN PASSWORD 'LedgerAppPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE SCHEMA IF NOT EXISTS ledger_schema;
ALTER SCHEMA ledger_schema OWNER TO ledger_migrator;
REVOKE ALL ON SCHEMA ledger_schema FROM PUBLIC;
GRANT ALL ON SCHEMA ledger_schema TO ledger_migrator;
GRANT USAGE ON SCHEMA ledger_schema TO ledger_app;

ALTER ROLE ledger_migrator SET search_path TO ledger_schema;
ALTER ROLE ledger_app SET search_path TO ledger_schema;

ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator IN SCHEMA ledger_schema
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ledger_app;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger_migrator IN SCHEMA ledger_schema
    GRANT USAGE, SELECT ON SEQUENCES TO ledger_app;
