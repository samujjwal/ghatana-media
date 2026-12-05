-- Enforce immutable performance approvals and revocation events at the database boundary.
CREATE FUNCTION media_recorder_file_narration_reject_mutation() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Media FILE narration approval records are append-only: % on % is refused', TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER media_recorder_file_narration_approvals_append_only
    BEFORE UPDATE OR DELETE ON media_recorder_file_narration_approvals
    FOR EACH ROW EXECUTE FUNCTION media_recorder_file_narration_reject_mutation();

CREATE TRIGGER media_recorder_file_narration_approval_events_append_only
    BEFORE UPDATE OR DELETE ON media_recorder_file_narration_approval_events
    FOR EACH ROW EXECUTE FUNCTION media_recorder_file_narration_reject_mutation();

CREATE TRIGGER media_recorder_file_narration_approvals_no_truncate
    BEFORE TRUNCATE ON media_recorder_file_narration_approvals
    FOR EACH STATEMENT EXECUTE FUNCTION media_recorder_file_narration_reject_mutation();

CREATE TRIGGER media_recorder_file_narration_approval_events_no_truncate
    BEFORE TRUNCATE ON media_recorder_file_narration_approval_events
    FOR EACH STATEMENT EXECUTE FUNCTION media_recorder_file_narration_reject_mutation();
