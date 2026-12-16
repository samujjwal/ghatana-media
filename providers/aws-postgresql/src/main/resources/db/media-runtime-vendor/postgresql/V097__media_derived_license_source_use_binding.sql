-- A derived source is bound to its exact derived attestation and cannot claim a publisher owner.
ALTER TABLE media_source_records DROP CONSTRAINT media_source_consent_binding_check;
ALTER TABLE media_source_records ADD CONSTRAINT media_source_consent_binding_check CHECK (
    (source_kind = 'ORIGINAL_NONHUMAN'
        AND human_consent_disposition = 'NOT_APPLICABLE_HUMAN_CONSENT'
        AND consent_decision_id = '' AND license_attestation_id = '')
    OR (source_kind = 'LICENSED_NONHUMAN'
        AND human_consent_disposition = 'NOT_APPLICABLE_HUMAN_CONSENT'
        AND consent_decision_id = ''
        AND (license_attestation_id ~ '^att-license-[0-9a-f]{64}$'
            OR (license_attestation_id ~ '^att-derived-license-[0-9a-f]{64}$'
                AND source_owner_id = 'derived-license:' || license_attestation_id
                AND provenance_ref = 'derived-license:' || license_attestation_id)))
    OR (source_kind IN ('HUMAN_RECORDING','THIRD_PARTY')
        AND human_consent_disposition = 'REQUIRED'
        AND consent_decision_id <> '' AND license_attestation_id = '')
);
