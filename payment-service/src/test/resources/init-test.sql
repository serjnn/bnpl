REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE ROLE payment_migrator LOGIN PASSWORD 'PaymentMigratorPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE payment_app LOGIN PASSWORD 'PaymentAppPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE SCHEMA IF NOT EXISTS payment_schema;
ALTER SCHEMA payment_schema OWNER TO payment_migrator;
REVOKE ALL ON SCHEMA payment_schema FROM PUBLIC;
GRANT ALL ON SCHEMA payment_schema TO payment_migrator;
GRANT USAGE ON SCHEMA payment_schema TO payment_app;

ALTER ROLE payment_migrator SET search_path TO payment_schema;
ALTER ROLE payment_app SET search_path TO payment_schema;

ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator IN SCHEMA payment_schema
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO payment_app;
ALTER DEFAULT PRIVILEGES FOR ROLE payment_migrator IN SCHEMA payment_schema
    GRANT USAGE, SELECT ON SEQUENCES TO payment_app;
