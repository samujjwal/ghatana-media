ALTER TABLE media_dev_region_edit_versions
    ALTER COLUMN artifact_version_id TYPE VARCHAR(128);
ALTER TABLE media_dev_region_edit_versions
    ALTER COLUMN manifest_artifact_version_id TYPE VARCHAR(128);

UPDATE media_dev_region_edit_versions AS versions
SET artifact_version_id = (
    SELECT artifacts.version_id FROM media_artifacts AS artifacts
    WHERE artifacts.tenant_id = versions.tenant_id
      AND artifacts.artifact_id = versions.artifact_id
      AND artifacts.sha256 = versions.content_sha256
      AND versions.artifact_version_id = 'sha256:' || artifacts.sha256
)
WHERE EXISTS (
    SELECT 1 FROM media_artifacts AS artifacts
    WHERE artifacts.tenant_id = versions.tenant_id
      AND artifacts.artifact_id = versions.artifact_id
      AND artifacts.sha256 = versions.content_sha256
      AND versions.artifact_version_id = 'sha256:' || artifacts.sha256
);

UPDATE media_dev_region_edit_versions AS versions
SET manifest_artifact_version_id = (
    SELECT artifacts.version_id FROM media_artifacts AS artifacts
    WHERE artifacts.tenant_id = versions.tenant_id
      AND artifacts.artifact_id = versions.manifest_artifact_id
      AND versions.manifest_artifact_version_id = 'sha256:' || artifacts.sha256
)
WHERE versions.manifest_artifact_id IS NOT NULL
  AND EXISTS (
    SELECT 1 FROM media_artifacts AS artifacts
    WHERE artifacts.tenant_id = versions.tenant_id
      AND artifacts.artifact_id = versions.manifest_artifact_id
      AND versions.manifest_artifact_version_id = 'sha256:' || artifacts.sha256
  );
