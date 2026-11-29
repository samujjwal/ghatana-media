ALTER TABLE media_artifacts ADD COLUMN version_id VARCHAR(128);

UPDATE media_artifacts
SET version_id = 'av1_' || REPLACE(CAST(RANDOM_UUID() AS VARCHAR), '-', '')
WHERE version_id IS NULL;

ALTER TABLE media_artifacts ALTER COLUMN version_id
    SET DEFAULT ('av1_' || REPLACE(CAST(RANDOM_UUID() AS VARCHAR), '-', ''));
ALTER TABLE media_artifacts ALTER COLUMN version_id SET NOT NULL;
ALTER TABLE media_artifacts ADD CONSTRAINT media_artifact_version_id_check
    CHECK (LENGTH(version_id) BETWEEN 1 AND 128 AND version_id NOT LIKE 'sha256:%');
ALTER TABLE media_artifacts ADD CONSTRAINT media_artifact_identity_version_unique
    UNIQUE (tenant_id, artifact_id, version_id);

ALTER TABLE media_processing_attempt_outputs ADD COLUMN artifact_version_id VARCHAR(128);
UPDATE media_processing_attempt_outputs AS outputs
SET artifact_version_id = (
    SELECT artifacts.version_id FROM media_artifacts AS artifacts
    WHERE outputs.tenant_id = artifacts.tenant_id
      AND outputs.artifact_id = artifacts.artifact_id
      AND outputs.artifact_sha256 = artifacts.sha256
)
WHERE EXISTS (
    SELECT 1 FROM media_artifacts AS artifacts
    WHERE outputs.tenant_id = artifacts.tenant_id
      AND outputs.artifact_id = artifacts.artifact_id
      AND outputs.artifact_sha256 = artifacts.sha256
);
ALTER TABLE media_processing_attempt_outputs ALTER COLUMN artifact_version_id SET NOT NULL;
ALTER TABLE media_processing_attempt_outputs ADD CONSTRAINT media_attempt_output_version_id_check
    CHECK (LENGTH(artifact_version_id) BETWEEN 1 AND 128 AND artifact_version_id NOT LIKE 'sha256:%');

ALTER TABLE media_processing_attempt_outputs
    ADD CONSTRAINT fk_media_attempt_output_artifact_version
    FOREIGN KEY (tenant_id, artifact_id, artifact_version_id)
    REFERENCES media_artifacts (tenant_id, artifact_id, version_id) ON DELETE CASCADE;
