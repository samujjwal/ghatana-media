ALTER TABLE media_processing_jobs
    ADD COLUMN reconciliation_fence_epoch BIGINT NOT NULL DEFAULT 0
        CHECK (reconciliation_fence_epoch >= 0);

-- The reconciliation command scope must match the persisted owner and original submit identity.
ALTER TABLE media_processing_jobs
    ADD CONSTRAINT uk_media_job_reconciliation_owner
        UNIQUE (tenant_id, job_id, principal_id, request_id);

CREATE TABLE media_job_reconciliation_ledger (
    tenant_id VARCHAR(255) NOT NULL,
    principal_id VARCHAR(255) NOT NULL,
    job_id VARCHAR(255) NOT NULL,
    reconciliation_request_id VARCHAR(128) NOT NULL,
    reconciliation_request_fingerprint VARCHAR(71) NOT NULL,
    expected_job_version BIGINT NOT NULL CHECK (expected_job_version BETWEEN 1 AND 9007199254740991),
    accepted_request_snapshot_ref VARCHAR(512) NOT NULL,
    original_submit_request_id VARCHAR(255) NOT NULL,
    original_submission_fingerprint VARCHAR(71) NOT NULL,
    resolved_attempt_id VARCHAR(128) NOT NULL,
    attempt_number INTEGER NOT NULL CHECK (attempt_number > 0),
    reconciliation_fence_ref VARCHAR(512) NOT NULL UNIQUE,
    fence_epoch BIGINT NOT NULL CHECK (fence_epoch > 0),
    reconciling_job_revision_ref VARCHAR(512) NOT NULL,
    reconciliation_receipt_ref VARCHAR(512) NOT NULL UNIQUE,
    outcome VARCHAR(24) NOT NULL CHECK (outcome IN ('ACCEPTED','RECONCILING','UNKNOWN_OUTCOME','COMPLETED')),
    provider_receipt_ref VARCHAR(512),
    current_rights_decision_ref VARCHAR(512),
    package_registration_receipt_ref VARCHAR(512),
    output_manifest_ref VARCHAR(512),
    output_manifest_digest VARCHAR(71),
    t04_transition_ref VARCHAR(512) NOT NULL,
    t05_transition_ref VARCHAR(512),
    terminal_job_revision_ref VARCHAR(512),
    terminal_readback_ref VARCHAR(512),
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL CHECK (updated_at >= created_at),
    PRIMARY KEY (tenant_id, principal_id, job_id, reconciliation_request_id),
    CONSTRAINT uk_media_job_reconciliation_epoch UNIQUE (tenant_id, job_id, fence_epoch),
    CONSTRAINT fk_media_job_reconciliation_owner
        FOREIGN KEY (tenant_id, job_id, principal_id, original_submit_request_id)
        REFERENCES media_processing_jobs(tenant_id, job_id, principal_id, request_id) ON DELETE CASCADE,
    CONSTRAINT fk_media_job_reconciliation_attempt
        FOREIGN KEY (tenant_id, job_id, attempt_number)
        REFERENCES media_processing_attempts(tenant_id, job_id, attempt_number) ON DELETE CASCADE,
    CONSTRAINT media_job_reconciliation_request_check CHECK (
        LENGTH(TRIM(reconciliation_request_id)) > 0
        AND reconciliation_request_id <> original_submit_request_id
        AND LENGTH(reconciliation_request_fingerprint) = 71
        AND reconciliation_request_fingerprint LIKE 'sha256:%'
        AND LENGTH(original_submission_fingerprint) = 71
        AND original_submission_fingerprint LIKE 'sha256:%'
    ),
    CONSTRAINT media_job_reconciliation_terminal_check CHECK (
        (outcome = 'COMPLETED'
            AND provider_receipt_ref IS NOT NULL AND LENGTH(TRIM(provider_receipt_ref)) > 0
            AND current_rights_decision_ref IS NOT NULL AND LENGTH(TRIM(current_rights_decision_ref)) > 0
            AND package_registration_receipt_ref IS NOT NULL AND LENGTH(TRIM(package_registration_receipt_ref)) > 0
            AND output_manifest_ref IS NOT NULL AND LENGTH(TRIM(output_manifest_ref)) > 0
            AND output_manifest_digest IS NOT NULL AND LENGTH(output_manifest_digest) = 71
            AND output_manifest_digest LIKE 'sha256:%'
            AND t05_transition_ref IS NOT NULL AND LENGTH(TRIM(t05_transition_ref)) > 0
            AND terminal_job_revision_ref IS NOT NULL AND LENGTH(TRIM(terminal_job_revision_ref)) > 0
            AND terminal_readback_ref IS NOT NULL AND LENGTH(TRIM(terminal_readback_ref)) > 0)
        OR (outcome <> 'COMPLETED' AND package_registration_receipt_ref IS NULL
            AND output_manifest_ref IS NULL AND output_manifest_digest IS NULL AND t05_transition_ref IS NULL
            AND terminal_job_revision_ref IS NULL AND terminal_readback_ref IS NULL)
    )
);

-- Observation history uses a separate ordered insert path so retry cannot replace prior evidence.
CREATE TABLE media_job_reconciliation_observations (
    tenant_id VARCHAR(255) NOT NULL,
    principal_id VARCHAR(255) NOT NULL,
    job_id VARCHAR(255) NOT NULL,
    reconciliation_request_id VARCHAR(128) NOT NULL,
    observation_sequence BIGINT NOT NULL CHECK (observation_sequence > 0),
    observation_json TEXT NOT NULL,
    observed_at BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, principal_id, job_id, reconciliation_request_id, observation_sequence),
    CONSTRAINT fk_media_job_reconciliation_observation
        FOREIGN KEY (tenant_id, principal_id, job_id, reconciliation_request_id)
        REFERENCES media_job_reconciliation_ledger(tenant_id, principal_id, job_id, reconciliation_request_id)
        ON DELETE CASCADE
);
