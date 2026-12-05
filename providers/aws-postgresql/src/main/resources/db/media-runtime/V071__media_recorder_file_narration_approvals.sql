-- Durable approval of one exact FILE narration performance use. The timeline's reference is only a selector;
-- every row binds it to the current project/timeline occurrence, exact script/audio versions, purpose and voice
-- rights attestation. Revocation is a separate append-only event.
CREATE TABLE media_recorder_file_narration_approvals (
    tenant_id VARCHAR(255) NOT NULL,
    performance_approval_ref VARCHAR(128) NOT NULL,
    workspace_id VARCHAR(255) NOT NULL,
    project_id VARCHAR(255) NOT NULL,
    revision_id VARCHAR(255) NOT NULL,
    timeline_version VARCHAR(255) NOT NULL,
    clip_id VARCHAR(255) NOT NULL,
    narration_id VARCHAR(255) NOT NULL,
    script_artifact_id VARCHAR(255) NOT NULL,
    script_version_id VARCHAR(128) NOT NULL,
    script_sha256 CHAR(64) NOT NULL,
    audio_artifact_id VARCHAR(255) NOT NULL,
    audio_version_id VARCHAR(128) NOT NULL,
    audio_sha256 CHAR(64) NOT NULL,
    locale VARCHAR(64) NOT NULL,
    purpose_ref VARCHAR(128) NOT NULL,
    voice_rights_ref VARCHAR(128) NOT NULL,
    time_map_ref VARCHAR(128) NOT NULL,
    approved_by_principal_id VARCHAR(255) NOT NULL,
    approved_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, performance_approval_ref),
    CONSTRAINT media_recorder_file_narration_ref_scope_unique
        UNIQUE (tenant_id, project_id, revision_id, timeline_version, clip_id, performance_approval_ref),
    CONSTRAINT media_recorder_file_narration_script_digest_check
        CHECK (LENGTH(script_sha256) = 64),
    CONSTRAINT media_recorder_file_narration_audio_digest_check
        CHECK (LENGTH(audio_sha256) = 64),
    CONSTRAINT media_recorder_file_narration_expiry_check CHECK (expires_at > approved_at)
);

CREATE TABLE media_recorder_file_narration_approval_events (
    tenant_id VARCHAR(255) NOT NULL,
    performance_approval_ref VARCHAR(128) NOT NULL,
    event_kind VARCHAR(16) NOT NULL,
    principal_id VARCHAR(255) NOT NULL,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    detail TEXT NOT NULL,
    PRIMARY KEY (tenant_id, performance_approval_ref, event_kind),
    FOREIGN KEY (tenant_id, performance_approval_ref)
        REFERENCES media_recorder_file_narration_approvals (tenant_id, performance_approval_ref),
    CONSTRAINT media_recorder_file_narration_event_kind_check CHECK (event_kind = 'REVOKED'),
    CONSTRAINT media_recorder_file_narration_event_detail_check CHECK (LENGTH(detail) BETWEEN 1 AND 2000)
);

CREATE INDEX idx_media_recorder_file_narration_scope
    ON media_recorder_file_narration_approvals
        (tenant_id, project_id, revision_id, timeline_version, clip_id, approved_at);
