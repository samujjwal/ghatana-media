-- Preserve historical events and allow exact opaque artifact versions up to the canonical bound.
ALTER TABLE media_dev_head_events ALTER COLUMN artifact_version_id SET DATA TYPE VARCHAR(128);
