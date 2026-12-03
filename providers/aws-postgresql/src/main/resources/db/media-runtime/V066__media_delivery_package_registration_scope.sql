ALTER TABLE media_upload_sessions
    ADD COLUMN delivery_package_registration BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE media_artifacts
    ADD COLUMN registration_scope VARCHAR(36) NOT NULL DEFAULT '';

ALTER TABLE media_artifacts DROP CONSTRAINT uk_media_artifact_principal_hash;

ALTER TABLE media_artifacts
    ADD CONSTRAINT uk_media_artifact_principal_hash
        UNIQUE (tenant_id, principal_id, sha256, size_bytes, registration_scope);
