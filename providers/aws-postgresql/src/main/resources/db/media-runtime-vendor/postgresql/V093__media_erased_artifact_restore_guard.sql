-- Reject a partial restore into a target that still holds the erasure journal.
-- A full snapshot rollback requires an independently retained journal.
CREATE FUNCTION media_reject_erased_artifact_restore() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM media_erasure_tombstones
               WHERE tenant_id = NEW.tenant_id AND artifact_id = NEW.artifact_id) THEN
        RAISE EXCEPTION 'Cannot restore an erased Media artifact identity' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER media_erased_artifact_restore_guard
AFTER INSERT OR UPDATE OF tenant_id, artifact_id ON media_artifacts
FOR EACH ROW EXECUTE FUNCTION media_reject_erased_artifact_restore();
