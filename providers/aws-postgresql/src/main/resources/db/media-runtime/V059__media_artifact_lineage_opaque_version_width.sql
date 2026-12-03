-- Preserve legacy lineage rows and widen both identity columns to the canonical opaque version bound.
ALTER TABLE media_dev_artifact_versions ALTER COLUMN artifact_version_id SET DATA TYPE VARCHAR(128);
ALTER TABLE media_dev_artifact_versions ALTER COLUMN parent_artifact_version_id SET DATA TYPE VARCHAR(128);
