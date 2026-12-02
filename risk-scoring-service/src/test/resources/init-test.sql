REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE ROLE scoring_migrator LOGIN PASSWORD 'ScoringMigratorPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE scoring_app LOGIN PASSWORD 'ScoringAppPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE SCHEMA IF NOT EXISTS scoring_schema;
ALTER SCHEMA scoring_schema OWNER TO scoring_migrator;
REVOKE ALL ON SCHEMA scoring_schema FROM PUBLIC;
GRANT ALL ON SCHEMA scoring_schema TO scoring_migrator;
GRANT USAGE ON SCHEMA scoring_schema TO scoring_app;

ALTER ROLE scoring_migrator SET search_path TO scoring_schema;
ALTER ROLE scoring_app SET search_path TO scoring_schema;

ALTER DEFAULT PRIVILEGES FOR ROLE scoring_migrator IN SCHEMA scoring_schema
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO scoring_app;
ALTER DEFAULT PRIVILEGES FOR ROLE scoring_migrator IN SCHEMA scoring_schema
    GRANT USAGE, SELECT ON SEQUENCES TO scoring_app;
