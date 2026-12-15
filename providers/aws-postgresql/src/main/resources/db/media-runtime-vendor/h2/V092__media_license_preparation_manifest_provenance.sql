-- Bind the exact source-to-prepared transformation manifest into verified-license provenance.
-- NULL pairs retain historical V089/V090 license records; new catalog-v2 registrations require the pair in code.
ALTER TABLE media_rights_attestations
    ADD COLUMN license_preparation_manifest_ref VARCHAR(512);
ALTER TABLE media_rights_attestations
    ADD COLUMN license_preparation_manifest_sha256 CHAR(64);

ALTER TABLE media_rights_attestations
    ADD CONSTRAINT media_rights_attestation_preparation_manifest_check CHECK (
        (attestation_origin = 'VERIFIED_LICENSE'
            AND ((license_preparation_manifest_ref IS NULL AND license_preparation_manifest_sha256 IS NULL)
                OR (license_preparation_manifest_ref IS NOT NULL AND license_preparation_manifest_ref <> ''
                    AND license_preparation_manifest_sha256 IS NOT NULL
                    AND CHAR_LENGTH(license_preparation_manifest_sha256) = 64)))
        OR (attestation_origin <> 'VERIFIED_LICENSE'
            AND license_preparation_manifest_ref IS NULL
            AND license_preparation_manifest_sha256 IS NULL));

COMMENT ON COLUMN media_rights_attestations.license_preparation_manifest_ref IS
    'Read-only catalog reference to the exact transformation/preparation manifest for the licensed source bytes; NULL only for historical verified-license records predating this binding.';
COMMENT ON COLUMN media_rights_attestations.license_preparation_manifest_sha256 IS
    'SHA-256 of the exact preparation manifest bound into verified-license provenance.';
