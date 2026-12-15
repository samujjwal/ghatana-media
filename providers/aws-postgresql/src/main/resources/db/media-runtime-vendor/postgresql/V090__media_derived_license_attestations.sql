-- Derived outputs keep their license conditions in the existing append-only exact-version rights ledger.
-- The row is a scoped PROCESSING projection of exact current catalog-verified parents; it is not consent,
-- external-delivery authority, or a new blanket grant.
ALTER TABLE media_rights_attestations
    ADD COLUMN derived_license_provenance_json JSONB;

ALTER TABLE media_rights_attestations
    DROP CONSTRAINT media_rights_attestation_origin_check;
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
            AND license_allowed_processing_purposes IS NULL
            AND derived_license_provenance_json IS NULL)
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
            AND license_allowed_processing_purposes IS NOT NULL AND license_allowed_processing_purposes <> ''
            AND derived_license_provenance_json IS NULL)
        OR
        (attestation_origin = 'DERIVED_LICENSE'
            AND statement_kind = 'MEDIA_RIGHTS'
            AND scopes_csv = 'PROCESSING'
            AND attesting_principal_id LIKE 'oidc:%'
            AND requested_confirmer_principal_id = ''
            AND expires_at IS NOT NULL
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
            AND license_allowed_processing_purposes IS NULL
            AND derived_license_provenance_json IS NOT NULL
            AND jsonb_typeof(derived_license_provenance_json) = 'object'
            AND derived_license_provenance_json->>'outputSha256' = content_sha256
            AND CASE WHEN jsonb_typeof(derived_license_provenance_json->'parents') = 'array'
                THEN jsonb_array_length(derived_license_provenance_json->'parents') BETWEEN 1 AND 32 ELSE FALSE END
            AND COALESCE(derived_license_provenance_json->>'transformOperation', '') <> ''
            AND COALESCE(derived_license_provenance_json->>'profile', '') <> ''
            AND COALESCE(derived_license_provenance_json->>'engine', '') <> ''
            AND COALESCE(derived_license_provenance_json->>'engineVersion', '') <> ''
            AND COALESCE(derived_license_provenance_json->>'parametersJson', '') <> ''
            AND COALESCE(derived_license_provenance_json->>'provenanceRef', '') <> ''
            AND CHAR_LENGTH(COALESCE(derived_license_provenance_json->>'provenanceSha256', '')) = 64
            AND CASE WHEN jsonb_typeof(derived_license_provenance_json->'allowedProcessingPurposes') = 'array'
                THEN jsonb_array_length(derived_license_provenance_json->'allowedProcessingPurposes') BETWEEN 1 AND 32 ELSE FALSE END)
    );

ALTER TABLE media_rights_attestations
    DROP CONSTRAINT media_rights_attestation_license_origin_check;
ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_license_origin_check CHECK (
        attestation_origin IN ('HUMAN_DECLARATION', 'VERIFIED_LICENSE', 'DERIVED_LICENSE'));

ALTER TABLE media_rights_attestations
    DROP CONSTRAINT media_rights_attestation_license_key_check;
ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_license_key_check CHECK (
        (attestation_origin = 'HUMAN_DECLARATION'
            AND license_catalog_entry_id IS NULL AND license_catalog_version IS NULL)
        OR
        (attestation_origin = 'VERIFIED_LICENSE'
            AND license_catalog_entry_id IS NOT NULL AND license_catalog_version IS NOT NULL)
        OR
        (attestation_origin = 'DERIVED_LICENSE'
            AND license_catalog_entry_id IS NULL AND license_catalog_version IS NULL));

COMMENT ON COLUMN media_rights_attestations.derived_license_provenance_json IS
    'Exact output digest, direct verified or derived parent records, preserved attribution and processing purposes narrowed to the parent intersection, plus immutable transform provenance. Any ancestor revocation or expiry closes PROCESSING admission.';
