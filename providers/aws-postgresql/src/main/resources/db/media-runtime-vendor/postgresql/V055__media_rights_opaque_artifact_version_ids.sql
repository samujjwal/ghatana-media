-- Preserve V036 digest-only rows as legacy, fail-closed records. New rights statements bind the
-- opaque MediaArtifact.versionId in artifact_version_id and keep content_sha256 separate.
ALTER TABLE media_rights_attestations ADD COLUMN artifact_version_id VARCHAR(128);
ALTER TABLE media_rights_attestations ALTER COLUMN artifact_version DROP NOT NULL;
ALTER TABLE media_rights_attestations DROP CONSTRAINT media_rights_attestation_version_digest_check;

ALTER TABLE media_rights_attestations ADD CONSTRAINT media_rights_attestation_version_identity_check CHECK (
    (artifact_version_id IS NULL
        AND artifact_version IS NOT NULL
        AND CHAR_LENGTH(artifact_version) = 71
        AND artifact_version = 'sha256:' || content_sha256)
    OR
    (artifact_version_id IS NOT NULL
        AND artifact_version IS NULL
        AND artifact_version_id = BTRIM(artifact_version_id)
        AND OCTET_LENGTH(artifact_version_id) BETWEEN 1 AND 128
        AND artifact_version_id !~ '[[:cntrl:]]'
        AND artifact_version_id !~ (
            '^[ ' || CHR(5760) || CHR(8192) || '-' || CHR(8198)
            || CHR(8200) || '-' || CHR(8202) || CHR(8232) || CHR(8233)
            || CHR(8287) || CHR(12288) || ']+$')
        AND artifact_version_id !~ '^[0-9a-f]{64}$'
        AND artifact_version_id !~ '^sha256:[0-9a-f]{64}$')
);

CREATE INDEX idx_media_rights_attestations_artifact_version_id
    ON media_rights_attestations (tenant_id, artifact_id, artifact_version_id, attested_at);

COMMENT ON COLUMN media_rights_attestations.artifact_version IS
    'Legacy V036 digest-token identity retained only for pre-V055 rows; NULL for canonical opaque-ID rows.';
COMMENT ON COLUMN media_rights_attestations.artifact_version_id IS
    'Opaque owner-issued MediaArtifact.versionId. NULL on legacy V036 digest-only rows; no backfill is performed.';
