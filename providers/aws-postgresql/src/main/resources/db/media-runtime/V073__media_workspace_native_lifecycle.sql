-- Workspace attribution is new source evidence. Existing rows intentionally remain NULL.
-- The tenant-only native position and checkpoint tables are retained as historical evidence.
ALTER TABLE media_processing_jobs ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(255);
ALTER TABLE media_upload_sessions ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(255);
ALTER TABLE media_artifacts ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(255);
ALTER TABLE media_stream_sessions ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(255);
ALTER TABLE media_processing_lifecycle_outbox ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(255);
ALTER TABLE media_processing_lifecycle_outbox ADD COLUMN IF NOT EXISTS workspace_family_key VARCHAR(64);
ALTER TABLE media_processing_lifecycle_outbox ADD COLUMN IF NOT EXISTS workspace_native_position BIGINT;

CREATE UNIQUE INDEX IF NOT EXISTS uk_media_lifecycle_workspace_position
    ON media_processing_lifecycle_outbox (tenant_id, workspace_id, workspace_family_key, workspace_native_position);

CREATE TABLE IF NOT EXISTS media_lifecycle_workspace_heads (
    tenant_id VARCHAR(512) NOT NULL,
    workspace_id VARCHAR(255) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    last_position BIGINT NOT NULL CHECK (last_position >= 0),
    retained_from_position BIGINT NOT NULL CHECK (retained_from_position >= 1),
    PRIMARY KEY (tenant_id, workspace_id, family_key)
);

CREATE TABLE IF NOT EXISTS media_lifecycle_workspace_checkpoints (
    tenant_id VARCHAR(512) NOT NULL,
    principal_id VARCHAR(512) NOT NULL,
    workspace_id VARCHAR(255) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    checkpoint_version BIGINT NOT NULL CHECK (checkpoint_version >= 0),
    native_position BIGINT NOT NULL CHECK (native_position >= 0),
    membership_revision VARCHAR(255) NOT NULL DEFAULT '',
    last_receipt_hash VARCHAR(64) NOT NULL DEFAULT '',
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, principal_id, workspace_id, family_key)
);

CREATE TABLE IF NOT EXISTS media_lifecycle_workspace_ack_receipts (
    tenant_id VARCHAR(512) NOT NULL,
    principal_id VARCHAR(512) NOT NULL,
    workspace_id VARCHAR(255) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    receipt_hash VARCHAR(64) NOT NULL,
    membership_revision VARCHAR(255) NOT NULL,
    operation_scope VARCHAR(255) NOT NULL,
    from_position BIGINT NOT NULL CHECK (from_position >= 1),
    to_position BIGINT NOT NULL CHECK (to_position >= from_position),
    applied_checkpoint_version BIGINT NOT NULL CHECK (applied_checkpoint_version > 0),
    PRIMARY KEY (tenant_id, principal_id, workspace_id, family_key, receipt_hash)
);

CREATE TABLE IF NOT EXISTS media_lifecycle_workspace_alias_index_state (
    tenant_id VARCHAR(512) NOT NULL,
    workspace_id VARCHAR(255) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    indexed_through_position BIGINT NOT NULL CHECK (indexed_through_position >= 0),
    PRIMARY KEY (tenant_id, workspace_id, family_key)
);
