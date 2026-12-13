-- Verified source-library rights are recorded in the same append-only, exact-version ledger as user declarations.
-- The dedicated origin and structured catalog provenance prevent a workload registration from masquerading as a
-- human MEDIA_RIGHTS statement. VERIFIED_LICENSE is PROCESSING-only and never implies delivery or likeness consent.
ALTER TABLE media_rights_attestations
    ADD COLUMN attestation_origin VARCHAR(32) NOT NULL DEFAULT 'HUMAN_DECLARATION';
ALTER TABLE media_rights_attestations ADD COLUMN license_catalog_entry_id VARCHAR(128);
ALTER TABLE media_rights_attestations ADD COLUMN license_catalog_version VARCHAR(64);
ALTER TABLE media_rights_attestations ADD COLUMN license_artifact_owner_principal_id VARCHAR(255);
ALTER TABLE media_rights_attestations ADD COLUMN license_workspace_id VARCHAR(128);
ALTER TABLE media_rights_attestations ADD COLUMN license_source_owner VARCHAR(255);
ALTER TABLE media_rights_attestations ADD COLUMN license_publisher VARCHAR(255);
ALTER TABLE media_rights_attestations ADD COLUMN license_id VARCHAR(255);
ALTER TABLE media_rights_attestations ADD COLUMN license_version VARCHAR(128);
ALTER TABLE media_rights_attestations ADD COLUMN license_source_url VARCHAR(2048);
ALTER TABLE media_rights_attestations ADD COLUMN license_upstream_asset_sha256 CHAR(64);
ALTER TABLE media_rights_attestations ADD COLUMN license_upstream_file_sha256s TEXT;
ALTER TABLE media_rights_attestations ADD COLUMN license_upstream_archive_sha256 CHAR(64);
ALTER TABLE media_rights_attestations ADD COLUMN license_prepared_artifact_sha256 CHAR(64);
ALTER TABLE media_rights_attestations ADD COLUMN license_verification_evidence_ref VARCHAR(512);
ALTER TABLE media_rights_attestations ADD COLUMN license_verification_evidence_sha256 CHAR(64);
ALTER TABLE media_rights_attestations ADD COLUMN license_required_attribution TEXT;
ALTER TABLE media_rights_attestations ADD COLUMN license_allowed_processing_purposes TEXT;

ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_origin_check CHECK (
        (attestation_origin = 'HUMAN_DECLARATION'
            AND license_catalog_entry_id IS NULL
            AND license_catalog_version IS NULL
            AND license_artifact_owner_principal_id IS NULL
            AND license_workspace_id IS NULL
            AND license_source_owner IS NULL
            AND license_publisher IS NULL
            AND license_id IS NULL
            AND license_version IS NULL
            AND license_source_url IS NULL
            AND license_upstream_asset_sha256 IS NULL
            AND license_upstream_file_sha256s IS NULL
            AND license_upstream_archive_sha256 IS NULL
            AND license_prepared_artifact_sha256 IS NULL
            AND license_verification_evidence_ref IS NULL
            AND license_verification_evidence_sha256 IS NULL
            AND license_required_attribution IS NULL
            AND license_allowed_processing_purposes IS NULL)
        OR
        (attestation_origin = 'VERIFIED_LICENSE'
            AND statement_kind = 'MEDIA_RIGHTS'
            AND scopes_csv = 'PROCESSING'
            AND attesting_principal_id LIKE 'oidc:%'
            AND requested_confirmer_principal_id = ''
            AND expires_at IS NOT NULL
            AND license_catalog_entry_id IS NOT NULL AND license_catalog_entry_id <> ''
            AND license_catalog_version IS NOT NULL AND license_catalog_version <> ''
            AND license_artifact_owner_principal_id IS NOT NULL AND license_artifact_owner_principal_id <> ''
            AND license_workspace_id IS NOT NULL AND license_workspace_id <> ''
            AND license_source_owner IS NOT NULL AND license_source_owner <> ''
            AND license_publisher IS NOT NULL AND license_publisher <> ''
            AND license_id IS NOT NULL AND license_id <> ''
            AND license_version IS NOT NULL AND license_version <> ''
            AND license_source_url IS NOT NULL AND license_source_url LIKE 'https://%'
            AND license_upstream_asset_sha256 IS NOT NULL AND CHAR_LENGTH(license_upstream_asset_sha256) = 64
            AND license_upstream_file_sha256s IS NOT NULL AND license_upstream_file_sha256s <> ''
            AND license_prepared_artifact_sha256 IS NOT NULL
            AND license_prepared_artifact_sha256 = content_sha256
            AND license_verification_evidence_ref IS NOT NULL AND license_verification_evidence_ref <> ''
            AND license_verification_evidence_sha256 IS NOT NULL
            AND CHAR_LENGTH(license_verification_evidence_sha256) = 64
            AND license_required_attribution IS NOT NULL
            AND license_allowed_processing_purposes IS NOT NULL AND license_allowed_processing_purposes <> '')
    );

ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_license_digest_check CHECK (
        license_upstream_asset_sha256 IS NULL OR CHAR_LENGTH(license_upstream_asset_sha256) = 64);
ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_license_archive_digest_check CHECK (
        license_upstream_archive_sha256 IS NULL OR CHAR_LENGTH(license_upstream_archive_sha256) = 64);
ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_license_origin_check CHECK (
        attestation_origin IN ('HUMAN_DECLARATION', 'VERIFIED_LICENSE'));
ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_license_key_check CHECK (
        (attestation_origin = 'HUMAN_DECLARATION'
            AND license_catalog_entry_id IS NULL AND license_catalog_version IS NULL)
        OR
        (attestation_origin = 'VERIFIED_LICENSE'
            AND license_catalog_entry_id IS NOT NULL AND license_catalog_version IS NOT NULL));

CREATE UNIQUE INDEX idx_media_rights_attestation_verified_license_binding
    ON media_rights_attestations
       (tenant_id, artifact_id, artifact_version_id, attestation_origin,
        license_catalog_entry_id, license_catalog_version);

COMMENT ON COLUMN media_rights_attestations.attestation_origin IS
    'HUMAN_DECLARATION retains the uploader statement path; VERIFIED_LICENSE records a catalog-verified workload registration with PROCESSING-only scope.';
COMMENT ON TABLE media_rights_attestations IS
    'Append-only exact-version rights records: authenticated human declarations or separately typed, server-catalog-verified workload license registrations. Actor, exact artifact digest, bounded scope, expiry and license provenance are retained.';
COMMENT ON COLUMN media_rights_attestations.license_prepared_artifact_sha256 IS
    'The prepared artifact digest from the trusted license catalog; constrained to equal the exact content_sha256 on this attestation.';
