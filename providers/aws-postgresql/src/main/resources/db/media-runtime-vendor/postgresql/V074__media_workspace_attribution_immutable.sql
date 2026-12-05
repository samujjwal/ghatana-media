CREATE OR REPLACE FUNCTION media_reject_workspace_attribution_change() RETURNS trigger AS $$
BEGIN
    IF NEW.workspace_id IS DISTINCT FROM OLD.workspace_id
            OR (TG_TABLE_NAME = 'media_processing_lifecycle_outbox'
                AND (to_jsonb(NEW)->'workspace_family_key' IS DISTINCT FROM to_jsonb(OLD)->'workspace_family_key'
                    OR to_jsonb(NEW)->'workspace_native_position' IS DISTINCT FROM to_jsonb(OLD)->'workspace_native_position')) THEN
        RAISE EXCEPTION 'workspace attribution is immutable for %', TG_TABLE_NAME;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS media_processing_jobs_workspace_immutable ON media_processing_jobs;
CREATE TRIGGER media_processing_jobs_workspace_immutable
    BEFORE UPDATE OF workspace_id ON media_processing_jobs
    FOR EACH ROW EXECUTE FUNCTION media_reject_workspace_attribution_change();

DROP TRIGGER IF EXISTS media_upload_sessions_workspace_immutable ON media_upload_sessions;
CREATE TRIGGER media_upload_sessions_workspace_immutable
    BEFORE UPDATE OF workspace_id ON media_upload_sessions
    FOR EACH ROW EXECUTE FUNCTION media_reject_workspace_attribution_change();

DROP TRIGGER IF EXISTS media_artifacts_workspace_immutable ON media_artifacts;
CREATE TRIGGER media_artifacts_workspace_immutable
    BEFORE UPDATE OF workspace_id ON media_artifacts
    FOR EACH ROW EXECUTE FUNCTION media_reject_workspace_attribution_change();

DROP TRIGGER IF EXISTS media_stream_sessions_workspace_immutable ON media_stream_sessions;
CREATE TRIGGER media_stream_sessions_workspace_immutable
    BEFORE UPDATE OF workspace_id ON media_stream_sessions
    FOR EACH ROW EXECUTE FUNCTION media_reject_workspace_attribution_change();

DROP TRIGGER IF EXISTS media_processing_lifecycle_outbox_workspace_immutable ON media_processing_lifecycle_outbox;
CREATE TRIGGER media_processing_lifecycle_outbox_workspace_immutable
    BEFORE UPDATE OF workspace_id, workspace_family_key, workspace_native_position
    ON media_processing_lifecycle_outbox
    FOR EACH ROW EXECUTE FUNCTION media_reject_workspace_attribution_change();

CREATE INDEX IF NOT EXISTS idx_media_lifecycle_workspace_unmapped
    ON media_processing_lifecycle_outbox (tenant_id, event_type)
    WHERE event_type IN (
        'media.upload.started', 'media.artifact.completed', 'media.job.accepted',
        'media.job.cancelled', 'media.job.cancel_requested', 'media.stream.opened',
        'media.stream.closed', 'media.job.completed', 'media.job.failed')
      AND (native_position IS NULL OR workspace_id IS NULL OR workspace_family_key IS NULL
           OR workspace_native_position IS NULL);
