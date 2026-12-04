-- DEV_ONLY latest confirmed workspace preference; this stores no identity or membership authority evidence.
-- Loaded only by PostgresqlDevProjectTimelinePersistenceState.
CREATE TABLE media_dev_workspace_context (
    tenant_id TEXT NOT NULL CHECK (tenant_id ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$'),
    principal_id TEXT NOT NULL CHECK (principal_id ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$'),
    workspace_id TEXT NOT NULL CHECK (workspace_id ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$'),
    PRIMARY KEY (tenant_id, principal_id)
);
