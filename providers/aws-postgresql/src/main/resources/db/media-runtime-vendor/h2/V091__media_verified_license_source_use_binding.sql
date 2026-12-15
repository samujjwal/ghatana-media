-- Bind a licensed nonhuman source-use record to the exact current verified-license attestation.
ALTER TABLE media_source_records
    ADD COLUMN license_attestation_id VARCHAR(255) NOT NULL DEFAULT '';

ALTER TABLE media_source_records
    DROP CONSTRAINT media_source_kind_check;
ALTER TABLE media_source_records
    DROP CONSTRAINT media_source_consent_binding_check;

ALTER TABLE media_source_records
    ADD CONSTRAINT media_source_kind_check CHECK (
        source_kind IN ('ORIGINAL_NONHUMAN','LICENSED_NONHUMAN','HUMAN_RECORDING','THIRD_PARTY'));
ALTER TABLE media_source_records
    ADD CONSTRAINT media_source_consent_binding_check CHECK (
        (source_kind = 'ORIGINAL_NONHUMAN'
            AND human_consent_disposition = 'NOT_APPLICABLE_HUMAN_CONSENT'
            AND consent_decision_id = '' AND license_attestation_id = '')
        OR (source_kind = 'LICENSED_NONHUMAN'
            AND human_consent_disposition = 'NOT_APPLICABLE_HUMAN_CONSENT'
            AND consent_decision_id = ''
            AND license_attestation_id ~ '^att-license-[0-9a-f]{64}$')
        OR (source_kind IN ('HUMAN_RECORDING','THIRD_PARTY')
            AND human_consent_disposition = 'REQUIRED'
            AND consent_decision_id <> '' AND license_attestation_id = '')
    );
