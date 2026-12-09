CREATE TABLE media_job_workload_delegation_refs (
    tenant_id VARCHAR(255) NOT NULL,
    job_id VARCHAR(255) NOT NULL,
    attempt_number INTEGER NOT NULL CHECK (attempt_number > 0),
    delegation_ref VARCHAR(512) NOT NULL,
    created_at BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, job_id, attempt_number),
    UNIQUE (delegation_ref),
    FOREIGN KEY (tenant_id, job_id)
        REFERENCES media_processing_jobs (tenant_id, job_id) ON DELETE CASCADE
);
