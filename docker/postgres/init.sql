-- Initialize isolated schemas and least-privilege roles for BNPL Microservices
-- Harden public schema against lateral privilege escalation
REVOKE ALL ON SCHEMA public FROM PUBLIC;

-- Helper procedure to provision isolated schema + separate migrator & runtime app roles
CREATE OR REPLACE PROCEDURE public.provision_service_schema(
    p_schema TEXT,
    p_migrator_role TEXT,
    p_migrator_pass TEXT,
    p_app_role TEXT,
    p_app_pass TEXT
)
LANGUAGE plpgsql
AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = p_migrator_role) THEN
        EXECUTE format('CREATE ROLE %I LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE', p_migrator_role, p_migrator_pass);
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = p_app_role) THEN
        EXECUTE format('CREATE ROLE %I LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE', p_app_role, p_app_pass);
    END IF;

    EXECUTE format('CREATE SCHEMA IF NOT EXISTS %I', p_schema);
    EXECUTE format('ALTER SCHEMA %I OWNER TO %I', p_schema, p_migrator_role);
    EXECUTE format('REVOKE ALL ON SCHEMA %I FROM PUBLIC', p_schema);
    EXECUTE format('GRANT ALL ON SCHEMA %I TO %I', p_schema, p_migrator_role);
    EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I', p_schema, p_app_role);

    EXECUTE format('ALTER ROLE %I SET search_path TO %I', p_migrator_role, p_schema);
    EXECUTE format('ALTER ROLE %I SET search_path TO %I', p_app_role, p_schema);

    EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA %I GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO %I',
                   p_migrator_role, p_schema, p_app_role);
    EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA %I GRANT USAGE, SELECT ON SEQUENCES TO %I',
                   p_migrator_role, p_schema, p_app_role);
END;
$$;

CALL public.provision_service_schema('checkout_schema', 'checkout_migrator', 'CheckoutMigratorPass2026!', 'checkout_app', 'CheckoutAppPass2026!');
CALL public.provision_service_schema('payment_schema', 'payment_migrator', 'PaymentMigratorPass2026!', 'payment_app', 'PaymentAppPass2026!');
CALL public.provision_service_schema('schedule_schema', 'schedule_migrator', 'ScheduleMigratorPass2026!', 'schedule_app', 'ScheduleAppPass2026!');
CALL public.provision_service_schema('ledger_schema', 'ledger_migrator', 'LedgerMigratorPass2026!', 'ledger_app', 'LedgerAppPass2026!');
CALL public.provision_service_schema('pii_schema', 'pii_migrator', 'PiiMigratorPass2026!', 'pii_app', 'PiiAppPass2026!');
CALL public.provision_service_schema('bki_schema', 'bki_migrator', 'BkiMigratorPass2026!', 'bki_app', 'BkiAppPass2026!');
CALL public.provision_service_schema('scoring_schema', 'scoring_migrator', 'ScoringMigratorPass2026!', 'scoring_app', 'ScoringAppPass2026!');
CALL public.provision_service_schema('notification_schema', 'notification_migrator', 'NotificationMigratorPass2026!', 'notification_app', 'NotificationAppPass2026!');

DROP PROCEDURE public.provision_service_schema(TEXT, TEXT, TEXT, TEXT, TEXT);
