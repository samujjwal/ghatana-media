-- Current PXD-291 admission facts are read by the runtime. No Media runtime API writes this owner record.
-- A row is usable only when profile approval, provider qualification, and private destination approval
-- are all explicit and the exact decision remains within its validity interval.
CREATE TABLE media_transcode_profile_approvals (
    decision_ref VARCHAR(384) PRIMARY KEY,
    profile_approval_ref VARCHAR(384) NOT NULL,
    qualification_ref VARCHAR(384) NOT NULL,
    destination_approval_ref VARCHAR(384) NOT NULL,
    profile_id VARCHAR(128) NOT NULL,
    profile_version VARCHAR(128) NOT NULL,
    provider_profile_ref VARCHAR(384) NOT NULL,
    provider_profile_version VARCHAR(128) NOT NULL,
    profile_version_ref VARCHAR(384) NOT NULL,
    configuration_digest VARCHAR(71) NOT NULL,
    target_schema_digest VARCHAR(71) NOT NULL,
    destination_ref VARCHAR(384) NOT NULL,
    destination_classification VARCHAR(128) NOT NULL,
    approval_state VARCHAR(16) NOT NULL,
    qualification_state VARCHAR(16) NOT NULL,
    destination_state VARCHAR(16) NOT NULL,
    approved_by_principal_id VARCHAR(128) NOT NULL,
    approved_at TIMESTAMPTZ NOT NULL,
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL,
    maximum_input_bytes BIGINT NOT NULL,
    maximum_output_bytes BIGINT NOT NULL,
    maximum_attempts INTEGER NOT NULL,
    maximum_cost_units BIGINT NOT NULL,
    maximum_duration_ms BIGINT NOT NULL,
    CHECK (LENGTH(TRIM(decision_ref)) > 0),
    CHECK (LENGTH(TRIM(profile_approval_ref)) > 0),
    CHECK (LENGTH(TRIM(qualification_ref)) > 0),
    CHECK (LENGTH(TRIM(destination_approval_ref)) > 0),
    CHECK (LENGTH(TRIM(profile_id)) > 0),
    CHECK (LENGTH(TRIM(profile_version)) > 0),
    CHECK (LENGTH(TRIM(provider_profile_ref)) > 0),
    CHECK (LENGTH(TRIM(provider_profile_version)) > 0),
    CHECK (LENGTH(TRIM(profile_version_ref)) > 0),
    CONSTRAINT media_transcode_profile_approvals_configuration_digest_check
        CHECK (configuration_digest ~ '^sha256:[a-f0-9]{64}$'),
    CONSTRAINT media_transcode_profile_approvals_target_schema_digest_check
        CHECK (target_schema_digest ~ '^sha256:[a-f0-9]{64}$'),
    CHECK (LENGTH(TRIM(destination_ref)) > 0),
    CHECK (LENGTH(TRIM(destination_classification)) > 0),
    CHECK (approval_state IN ('APPROVED', 'PENDING', 'REJECTED')),
    CHECK (qualification_state IN ('QUALIFIED', 'NOT_EVALUATED', 'FAILED')),
    CHECK (destination_state IN ('APPROVED', 'PENDING', 'REJECTED')),
    CHECK (LENGTH(TRIM(approved_by_principal_id)) > 0),
    CHECK (valid_until > valid_from),
    CHECK (maximum_input_bytes > 0),
    CHECK (maximum_output_bytes > 0),
    CHECK (maximum_attempts > 0),
    CHECK (maximum_cost_units >= 0),
    CHECK (maximum_duration_ms > 0)
);

CREATE INDEX media_transcode_profile_approvals_current_idx
    ON media_transcode_profile_approvals(profile_id, profile_version, destination_ref, valid_from, valid_until)
    WHERE approval_state = 'APPROVED' AND qualification_state = 'QUALIFIED' AND destination_state = 'APPROVED';

CREATE TABLE media_transcode_profile_approval_events (
    decision_ref VARCHAR(384) NOT NULL REFERENCES media_transcode_profile_approvals(decision_ref),
    event_kind VARCHAR(16) NOT NULL,
    event_ref VARCHAR(384) NOT NULL UNIQUE,
    recorded_by_principal_id VARCHAR(128) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    detail VARCHAR(512) NOT NULL,
    PRIMARY KEY (decision_ref, event_kind),
    CHECK (event_kind = 'REVOKED'),
    CHECK (LENGTH(TRIM(event_ref)) > 0),
    CHECK (LENGTH(TRIM(recorded_by_principal_id)) > 0),
    CHECK (LENGTH(TRIM(detail)) > 0)
);

-- Approval and revocation records are immutable. A new decision is a new row; withdrawal is an event.
CREATE FUNCTION media_transcode_profile_reject_mutation() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'media transcode profile authority records are append-only: % on % is refused',
        TG_OP, TG_TABLE_NAME USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER media_transcode_profile_approvals_append_only
    BEFORE UPDATE OR DELETE ON media_transcode_profile_approvals
    FOR EACH ROW EXECUTE FUNCTION media_transcode_profile_reject_mutation();

CREATE TRIGGER media_transcode_profile_approvals_no_truncate
    BEFORE TRUNCATE ON media_transcode_profile_approvals
    FOR EACH STATEMENT EXECUTE FUNCTION media_transcode_profile_reject_mutation();

CREATE TRIGGER media_transcode_profile_approval_events_append_only
    BEFORE UPDATE OR DELETE ON media_transcode_profile_approval_events
    FOR EACH ROW EXECUTE FUNCTION media_transcode_profile_reject_mutation();

CREATE TRIGGER media_transcode_profile_approval_events_no_truncate
    BEFORE TRUNCATE ON media_transcode_profile_approval_events
    FOR EACH STATEMENT EXECUTE FUNCTION media_transcode_profile_reject_mutation();
