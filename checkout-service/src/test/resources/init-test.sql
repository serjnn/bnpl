REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE ROLE checkout_migrator LOGIN PASSWORD 'CheckoutMigratorPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE checkout_app LOGIN PASSWORD 'CheckoutAppPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE SCHEMA IF NOT EXISTS checkout_schema;
ALTER SCHEMA checkout_schema OWNER TO checkout_migrator;
REVOKE ALL ON SCHEMA checkout_schema FROM PUBLIC;
GRANT ALL ON SCHEMA checkout_schema TO checkout_migrator;
GRANT USAGE ON SCHEMA checkout_schema TO checkout_app;

ALTER ROLE checkout_migrator SET search_path TO checkout_schema;
ALTER ROLE checkout_app SET search_path TO checkout_schema;

ALTER DEFAULT PRIVILEGES FOR ROLE checkout_migrator IN SCHEMA checkout_schema
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO checkout_app;
ALTER DEFAULT PRIVILEGES FOR ROLE checkout_migrator IN SCHEMA checkout_schema
    GRANT USAGE, SELECT ON SEQUENCES TO checkout_app;
