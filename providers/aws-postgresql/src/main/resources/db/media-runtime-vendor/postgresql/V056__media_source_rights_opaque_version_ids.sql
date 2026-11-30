-- Preserve existing digest-keyed source records/decisions as legacy values. New rows store the
-- opaque owner-issued MediaArtifact.versionId in source_version; source_sha256 stays separate.
-- No legacy row is rewritten, backfilled, or aliased to an opaque ID.
ALTER TABLE media_source_records ALTER COLUMN source_version TYPE VARCHAR(128);
ALTER TABLE media_source_records DROP CONSTRAINT media_source_version_digest_binding;
ALTER TABLE media_source_records ADD CONSTRAINT media_source_version_identity_check CHECK (
    (source_version = 'sha256:' || source_sha256
        AND CHAR_LENGTH(source_version) = 71
        AND CHAR_LENGTH(source_sha256) = 64)
    OR
    (source_version = BTRIM(source_version)
        AND OCTET_LENGTH(source_version) BETWEEN 1 AND 128
        AND source_version !~ '[[:cntrl:]]'
        AND source_version !~ (
            '^[ ' || CHR(5760) || CHR(8192) || '-' || CHR(8198)
            || CHR(8200) || '-' || CHR(8202) || CHR(8232) || CHR(8233)
            || CHR(8287) || CHR(12288) || ']+$')
        AND source_version !~ '^[0-9a-f]{64}$'
        AND source_version !~ '^sha256:[0-9a-f]{64}$'
        AND source_sha256 ~ '^[0-9a-f]{64}$')
);

ALTER TABLE media_source_rights_decisions ALTER COLUMN source_version TYPE VARCHAR(128);
ALTER TABLE media_source_rights_decisions ADD CONSTRAINT media_source_decision_version_identity_check CHECK (
    source_version ~ '^sha256:[0-9a-f]{64}$'
    OR
    (source_version = BTRIM(source_version)
        AND OCTET_LENGTH(source_version) BETWEEN 1 AND 128
        AND source_version !~ '[[:cntrl:]]'
        AND source_version !~ (
            '^[ ' || CHR(5760) || CHR(8192) || '-' || CHR(8198)
            || CHR(8200) || '-' || CHR(8202) || CHR(8232) || CHR(8233)
            || CHR(8287) || CHR(12288) || ']+$')
        AND source_version !~ '^[0-9a-f]{64}$'
        AND source_version !~ '^sha256:[0-9a-f]{64}$')
);

COMMENT ON COLUMN media_source_records.source_version IS
    'Canonical rows use opaque MediaArtifact.versionId; historical sha256 tokens remain legacy and are never backfilled.';
COMMENT ON COLUMN media_source_rights_decisions.source_version IS
    'Canonical decisions bind opaque MediaArtifact.versionId; historical sha256 tokens remain unmapped.';
