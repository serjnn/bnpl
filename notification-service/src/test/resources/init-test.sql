REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE ROLE notification_migrator LOGIN PASSWORD 'NotificationMigratorPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE notification_app LOGIN PASSWORD 'NotificationAppPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE SCHEMA IF NOT EXISTS notification_schema;
ALTER SCHEMA notification_schema OWNER TO notification_migrator;
REVOKE ALL ON SCHEMA notification_schema FROM PUBLIC;
GRANT ALL ON SCHEMA notification_schema TO notification_migrator;
GRANT USAGE ON SCHEMA notification_schema TO notification_app;

ALTER ROLE notification_migrator SET search_path TO notification_schema;
ALTER ROLE notification_app SET search_path TO notification_schema;

ALTER DEFAULT PRIVILEGES FOR ROLE notification_migrator IN SCHEMA notification_schema
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO notification_app;
ALTER DEFAULT PRIVILEGES FOR ROLE notification_migrator IN SCHEMA notification_schema
    GRANT USAGE, SELECT ON SEQUENCES TO notification_app;
