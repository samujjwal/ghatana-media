-- Scope durable lifecycle effects by the authorized workspace and subscriber identity.
-- Rows created by the former tenant-only projection remain preserved but are not reused by scoped subscribers.
ALTER TABLE media_lifecycle_projection_heads
    ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';
ALTER TABLE media_lifecycle_projection_heads
    ADD COLUMN IF NOT EXISTS subscription_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';
ALTER TABLE media_lifecycle_projection_receipts
    ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';
ALTER TABLE media_lifecycle_projection_receipts
    ADD COLUMN IF NOT EXISTS subscription_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';

ALTER TABLE media_lifecycle_projection_heads
    DROP CONSTRAINT IF EXISTS media_lifecycle_projection_heads_pkey;
ALTER TABLE media_lifecycle_projection_heads
    ADD CONSTRAINT media_lifecycle_projection_heads_workspace_pk
    PRIMARY KEY (tenant_id, workspace_id, subscription_id, aggregate_type, aggregate_ref);

ALTER TABLE media_lifecycle_projection_receipts
    DROP CONSTRAINT IF EXISTS media_lifecycle_projection_receipts_pkey;
ALTER TABLE media_lifecycle_projection_receipts
    ADD CONSTRAINT media_lifecycle_projection_receipts_workspace_pk
    PRIMARY KEY (tenant_id, workspace_id, subscription_id, event_ref);

DROP INDEX IF EXISTS idx_media_lifecycle_projection_receipts_aggregate;
CREATE INDEX idx_media_lifecycle_projection_receipts_aggregate
    ON media_lifecycle_projection_receipts
        (tenant_id, workspace_id, subscription_id, aggregate_type, aggregate_ref, aggregate_version);
