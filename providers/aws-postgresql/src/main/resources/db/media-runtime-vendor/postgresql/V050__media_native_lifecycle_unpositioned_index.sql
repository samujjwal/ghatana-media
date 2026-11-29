CREATE INDEX IF NOT EXISTS idx_media_lifecycle_native_unpositioned
    ON media_processing_lifecycle_outbox (tenant_id, event_type)
    WHERE native_position IS NULL;
