-- Workspace cursors own the current feed sequence. Preserve historical tenant positions
-- without maintaining or locking a tenant-wide head for newly written native events.
DROP INDEX IF EXISTS uk_media_lifecycle_native_position;
CREATE UNIQUE INDEX uk_media_lifecycle_native_position_nonnull
    ON media_processing_lifecycle_outbox (tenant_id, native_position)
    WHERE native_position IS NOT NULL;

-- The native_position NULL index would otherwise include every newly written event.
DROP INDEX IF EXISTS idx_media_lifecycle_native_unpositioned;
DROP INDEX IF EXISTS idx_media_lifecycle_workspace_unmapped;
CREATE INDEX idx_media_lifecycle_workspace_unmapped
    ON media_processing_lifecycle_outbox (tenant_id, event_type)
    WHERE event_type IN (
        'media.upload.started', 'media.artifact.completed', 'media.job.accepted',
        'media.job.cancelled', 'media.job.cancel_requested', 'media.stream.opened',
        'media.stream.closed', 'media.job.completed', 'media.job.failed')
      AND (workspace_id IS NULL OR workspace_family_key IS NULL OR workspace_native_position IS NULL);
