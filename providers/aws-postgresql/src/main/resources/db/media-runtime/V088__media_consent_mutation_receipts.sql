CREATE TABLE IF NOT EXISTS media_consent_mutation_receipts (
    tenant_id VARCHAR(255) NOT NULL,
    principal_id VARCHAR(255) NOT NULL,
    operation_ref VARCHAR(192) NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_fingerprint VARCHAR(80) NOT NULL,
    receipt_id VARCHAR(255) NOT NULL UNIQUE,
    authority_ref VARCHAR(256) NOT NULL,
    consent_id VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL,
    observed_at BIGINT,
    result_purposes_csv TEXT,
    result_allowed_regions_csv TEXT,
    result_external_processing_allowed BOOLEAN,
    result_biometric_processing_allowed BOOLEAN,
    result_granted_at BIGINT,
    result_expires_at BIGINT,
    result_revoked_at BIGINT,
    result_version BIGINT,
    PRIMARY KEY (tenant_id, principal_id, operation_ref, request_id),
    CONSTRAINT media_consent_mutation_status_check
        CHECK (status IN ('PENDING', 'COMMITTED')),
    CONSTRAINT media_consent_mutation_result_check CHECK (
        status = 'PENDING' OR (
            observed_at IS NOT NULL
            AND result_purposes_csv IS NOT NULL
            AND result_allowed_regions_csv IS NOT NULL
            AND result_external_processing_allowed IS NOT NULL
            AND result_biometric_processing_allowed IS NOT NULL
            AND result_granted_at IS NOT NULL
            AND result_version IS NOT NULL
            AND result_version > 0
        )
    )
);

CREATE INDEX IF NOT EXISTS idx_media_consent_mutation_receipt_lookup
    ON media_consent_mutation_receipts (tenant_id, principal_id, operation_ref, consent_id);
