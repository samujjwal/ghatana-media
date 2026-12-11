-- Preserve the existing independent-set authorization semantics for historical rows while allowing
-- new source records to persist exact operation/purpose pairs. The legacy marker is interpreted
-- by the provider as the former set-membership cross product, which does not widen old rights.
ALTER TABLE media_source_records
    ADD COLUMN allowed_operation_purpose_pairs_csv TEXT NOT NULL DEFAULT 'LEGACY_CARTESIAN_V1';
