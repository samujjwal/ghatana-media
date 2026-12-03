CREATE TABLE media_recorder_credit_registration_receipts (
    tenant_id VARCHAR(255) NOT NULL,
    principal_id VARCHAR(255) NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL,
    request_body TEXT NOT NULL,
    receipt_ref VARCHAR(128) NOT NULL UNIQUE,
    candidate_ref VARCHAR(384) NOT NULL,
    artifact_id VARCHAR(255) NOT NULL,
    artifact_version_id VARCHAR(128) NOT NULL,
    committed_at BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, principal_id, request_id),
    UNIQUE (tenant_id, principal_id, candidate_ref)
);
