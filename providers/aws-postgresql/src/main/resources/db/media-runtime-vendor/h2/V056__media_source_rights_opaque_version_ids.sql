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
    (source_version = TRIM(source_version)
        AND OCTET_LENGTH(source_version) BETWEEN 1 AND 128
        AND NOT REGEXP_LIKE(source_version, '[\p{Cc}]')
        AND NOT REGEXP_LIKE(source_version,
            '^[ ' || CHAR(5760) || CHAR(8192) || '-' || CHAR(8198)
            || CHAR(8200) || '-' || CHAR(8202) || CHAR(8232) || CHAR(8233)
            || CHAR(8287) || CHAR(12288) || ']+$')
        AND NOT REGEXP_LIKE(source_version, '^[0-9a-f]{64}$')
        AND NOT REGEXP_LIKE(source_version, '^sha256:[0-9a-f]{64}$')
        AND REGEXP_LIKE(source_sha256, '^[0-9a-f]{64}$'))
);

ALTER TABLE media_source_rights_decisions ALTER COLUMN source_version TYPE VARCHAR(128);
ALTER TABLE media_source_rights_decisions ADD CONSTRAINT media_source_decision_version_identity_check CHECK (
    REGEXP_LIKE(source_version, '^sha256:[0-9a-f]{64}$')
    OR
    (source_version = TRIM(source_version)
        AND OCTET_LENGTH(source_version) BETWEEN 1 AND 128
        AND NOT REGEXP_LIKE(source_version, '[\p{Cc}]')
        AND NOT REGEXP_LIKE(source_version,
            '^[ ' || CHAR(5760) || CHAR(8192) || '-' || CHAR(8198)
            || CHAR(8200) || '-' || CHAR(8202) || CHAR(8232) || CHAR(8233)
            || CHAR(8287) || CHAR(12288) || ']+$')
        AND NOT REGEXP_LIKE(source_version, '^[0-9a-f]{64}$')
        AND NOT REGEXP_LIKE(source_version, '^sha256:[0-9a-f]{64}$'))
);

COMMENT ON COLUMN media_source_records.source_version IS
    'Canonical rows use opaque MediaArtifact.versionId; historical sha256 tokens remain legacy and are never backfilled.';
COMMENT ON COLUMN media_source_rights_decisions.source_version IS
    'Canonical decisions bind opaque MediaArtifact.versionId; historical sha256 tokens remain unmapped.';
