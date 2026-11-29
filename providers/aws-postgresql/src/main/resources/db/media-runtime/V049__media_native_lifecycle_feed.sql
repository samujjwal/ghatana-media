-- Standalone Media pull feed positions and principal-scoped delivery checkpoints.
-- V043 Event Plane offsets and V048 consumer projection remain independent.
ALTER TABLE media_processing_lifecycle_outbox
    ADD COLUMN IF NOT EXISTS native_position BIGINT;

CREATE UNIQUE INDEX IF NOT EXISTS uk_media_lifecycle_native_position
    ON media_processing_lifecycle_outbox (tenant_id, native_position);

CREATE TABLE IF NOT EXISTS media_lifecycle_native_heads (
    tenant_id VARCHAR(512) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    last_position BIGINT NOT NULL CHECK (last_position >= 0),
    retained_from_position BIGINT NOT NULL CHECK (retained_from_position >= 1),
    PRIMARY KEY (tenant_id, family_key)
);

CREATE TABLE IF NOT EXISTS media_lifecycle_native_checkpoints (
    tenant_id VARCHAR(512) NOT NULL,
    principal_id VARCHAR(512) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    checkpoint_version BIGINT NOT NULL CHECK (checkpoint_version >= 0),
    native_position BIGINT NOT NULL CHECK (native_position >= 0),
    last_receipt_hash VARCHAR(64) NOT NULL DEFAULT '',
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, principal_id, family_key)
);

CREATE TABLE IF NOT EXISTS media_lifecycle_native_ack_receipts (
    tenant_id VARCHAR(512) NOT NULL,
    principal_id VARCHAR(512) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    receipt_hash VARCHAR(64) NOT NULL,
    from_position BIGINT NOT NULL CHECK (from_position >= 1),
    to_position BIGINT NOT NULL CHECK (to_position >= from_position),
    applied_checkpoint_version BIGINT NOT NULL CHECK (applied_checkpoint_version > 0),
    PRIMARY KEY (tenant_id, principal_id, family_key, receipt_hash)
);

CREATE TABLE IF NOT EXISTS media_lifecycle_native_aliases (
    tenant_id VARCHAR(512) NOT NULL,
    aggregate_type VARCHAR(32) NOT NULL,
    aggregate_alias VARCHAR(67) NOT NULL,
    aggregate_id VARCHAR(512) NOT NULL,
    PRIMARY KEY (tenant_id, aggregate_type, aggregate_alias)
);

CREATE TABLE IF NOT EXISTS media_lifecycle_native_alias_index_state (
    tenant_id VARCHAR(512) NOT NULL,
    family_key VARCHAR(64) NOT NULL,
    indexed_through_position BIGINT NOT NULL CHECK (indexed_through_position >= 0),
    PRIMARY KEY (tenant_id, family_key)
);
