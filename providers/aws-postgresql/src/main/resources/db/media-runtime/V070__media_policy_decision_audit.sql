-- Shared PolicyAuditSink receipt. This stores bounded decision metadata and
-- digests; subject and provenance references are stored as SHA-256 values.
-- Arbitrary policy attributes, payloads, prompts, and free-form reasons are
-- not copied into the audit table.
CREATE TABLE media_policy_decision_audit (
    decision_id VARCHAR(256) PRIMARY KEY,
    tenant_id VARCHAR(255) NOT NULL,
    principal_id VARCHAR(512) NOT NULL,
    workspace_id VARCHAR(255),
    correlation_id VARCHAR(256),
    outcome VARCHAR(8) NOT NULL CHECK (outcome IN ('ALLOW', 'DENY')),
    policy_version VARCHAR(256),
    operation_id VARCHAR(128),
    subject_ref_sha256 CHAR(64),
    source_version VARCHAR(512),
    source_sha256 CHAR(64),
    purpose VARCHAR(128),
    processing_region VARCHAR(128),
    provider_retention VARCHAR(32),
    consent_reference VARCHAR(256),
    consent_disposition VARCHAR(128),
    revocation_epoch BIGINT,
    provider_id VARCHAR(256),
    provider_version VARCHAR(256),
    processing_boundary VARCHAR(64),
    provenance_ref_sha256 CHAR(64),
    policy_refs_json TEXT NOT NULL,
    matched_rules_json TEXT NOT NULL,
    reason_codes_json TEXT NOT NULL,
    action_class VARCHAR(32) NOT NULL,
    target_type VARCHAR(256) NOT NULL,
    tool_id VARCHAR(256),
    criticality VARCHAR(32) NOT NULL,
    reversibility VARCHAR(32) NOT NULL,
    context_timestamp BIGINT NOT NULL,
    identity_verified BOOLEAN NOT NULL,
    identity_verified_at BIGINT,
    attributes_sha256 CHAR(64) NOT NULL,
    decision_fingerprint CHAR(64) NOT NULL,
    decided_at BIGINT NOT NULL,
    expires_at BIGINT,
    CONSTRAINT media_policy_audit_digest_check CHECK (
        LENGTH(attributes_sha256) = 64 AND LENGTH(decision_fingerprint) = 64
        AND (subject_ref_sha256 IS NULL OR LENGTH(subject_ref_sha256) = 64)
        AND (provenance_ref_sha256 IS NULL OR LENGTH(provenance_ref_sha256) = 64)
        AND (source_sha256 IS NULL OR LENGTH(source_sha256) = 64)
        AND (revocation_epoch IS NULL OR revocation_epoch >= 0)),
    CONSTRAINT media_policy_audit_verified_time_check CHECK (
        (identity_verified = TRUE AND identity_verified_at IS NOT NULL)
        OR (identity_verified = FALSE AND identity_verified_at IS NULL))
);
