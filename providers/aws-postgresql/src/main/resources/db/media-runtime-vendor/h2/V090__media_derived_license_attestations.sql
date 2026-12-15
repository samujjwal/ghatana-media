-- The H2 lineage fixture cannot verify the PostgreSQL JSONB provenance predicates.
-- Keep V089's origin constraint and refuse derived licenses entirely.
ALTER TABLE media_rights_attestations
    ADD COLUMN derived_license_provenance_json JSONB CHECK (derived_license_provenance_json IS NULL);
