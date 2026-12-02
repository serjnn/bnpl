REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE ROLE schedule_migrator LOGIN PASSWORD 'ScheduleMigratorPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE schedule_app LOGIN PASSWORD 'ScheduleAppPass2026!' NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE SCHEMA IF NOT EXISTS schedule_schema;
ALTER SCHEMA schedule_schema OWNER TO schedule_migrator;
REVOKE ALL ON SCHEMA schedule_schema FROM PUBLIC;
GRANT ALL ON SCHEMA schedule_schema TO schedule_migrator;
GRANT USAGE ON SCHEMA schedule_schema TO schedule_app;

ALTER ROLE schedule_migrator SET search_path TO schedule_schema;
ALTER ROLE schedule_app SET search_path TO schedule_schema;

ALTER DEFAULT PRIVILEGES FOR ROLE schedule_migrator IN SCHEMA schedule_schema
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO schedule_app;
ALTER DEFAULT PRIVILEGES FOR ROLE schedule_migrator IN SCHEMA schedule_schema
    GRANT USAGE, SELECT ON SEQUENCES TO schedule_app;
