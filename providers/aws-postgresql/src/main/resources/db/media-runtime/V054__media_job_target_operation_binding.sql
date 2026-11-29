ALTER TABLE media_processing_jobs
    ADD COLUMN canonical_target_operation_ref VARCHAR(192);

ALTER TABLE media_processing_jobs
    ADD COLUMN canonical_target_operation_version BIGINT;

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT media_job_target_operation_pair_check
    CHECK (
        (canonical_target_operation_ref IS NULL AND canonical_target_operation_version IS NULL)
        OR (
            canonical_target_operation_ref IS NOT NULL
            AND LENGTH(TRIM(canonical_target_operation_ref)) > 0
            AND canonical_target_operation_version BETWEEN 1 AND 9007199254740991
            AND job_type IN ('VISION', 'MULTIMODAL')
        )
    );
