-- Keep H2 migration lineage aligned with PostgreSQL for workspace-scoped lifecycle projections.
-- Historical tenant-only rows are preserved in an unreachable legacy partition.
ALTER TABLE media_lifecycle_projection_heads
    ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';
ALTER TABLE media_lifecycle_projection_heads
    ADD COLUMN IF NOT EXISTS subscription_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';
ALTER TABLE media_lifecycle_projection_receipts
    ADD COLUMN IF NOT EXISTS workspace_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';
ALTER TABLE media_lifecycle_projection_receipts
    ADD COLUMN IF NOT EXISTS subscription_id VARCHAR(512) NOT NULL DEFAULT 'legacy-unscoped';

ALTER TABLE media_lifecycle_projection_heads DROP PRIMARY KEY;
ALTER TABLE media_lifecycle_projection_heads
    ADD CONSTRAINT media_lifecycle_projection_heads_workspace_pk
    PRIMARY KEY (tenant_id, workspace_id, subscription_id, aggregate_type, aggregate_ref);

ALTER TABLE media_lifecycle_projection_receipts DROP PRIMARY KEY;
ALTER TABLE media_lifecycle_projection_receipts
    ADD CONSTRAINT media_lifecycle_projection_receipts_workspace_pk
    PRIMARY KEY (tenant_id, workspace_id, subscription_id, event_ref);

DROP INDEX idx_media_lifecycle_projection_receipts_aggregate;
CREATE INDEX idx_media_lifecycle_projection_receipts_aggregate
    ON media_lifecycle_projection_receipts
        (tenant_id, workspace_id, subscription_id, aggregate_type, aggregate_ref, aggregate_version);
