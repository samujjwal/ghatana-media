-- PostgreSQL V051: durable complete attempt output manifest, distinct from provider result JSON.
ALTER TABLE media_processing_attempts
    ADD COLUMN outputs_recorded BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE media_processing_attempt_outputs (
    tenant_id VARCHAR(255) NOT NULL,
    job_id VARCHAR(255) NOT NULL,
    attempt_number INTEGER NOT NULL CHECK (attempt_number > 0),
    artifact_id VARCHAR(255) NOT NULL,
    artifact_sha256 VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, job_id, attempt_number, artifact_id, artifact_sha256),
    CONSTRAINT media_attempt_output_sha256_check
        CHECK (LENGTH(artifact_sha256) = 64 AND artifact_sha256 = LOWER(artifact_sha256)),
    CONSTRAINT fk_media_attempt_output_attempt FOREIGN KEY (tenant_id, job_id, attempt_number)
        REFERENCES media_processing_attempts (tenant_id, job_id, attempt_number) ON DELETE CASCADE,
    CONSTRAINT fk_media_attempt_output_artifact FOREIGN KEY (tenant_id, artifact_id)
        REFERENCES media_artifacts (tenant_id, artifact_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_media_attempt_outputs_attempt
    ON media_processing_attempt_outputs (tenant_id, job_id, attempt_number);
CREATE INDEX IF NOT EXISTS idx_media_attempt_outputs_artifact
    ON media_processing_attempt_outputs (tenant_id, artifact_id, artifact_sha256);
