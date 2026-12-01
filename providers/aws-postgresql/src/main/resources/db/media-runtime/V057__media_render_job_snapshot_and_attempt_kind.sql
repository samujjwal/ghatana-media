ALTER TABLE media_processing_jobs
    ALTER COLUMN artifact_id DROP NOT NULL;

ALTER TABLE media_processing_jobs
    ALTER COLUMN provider_id DROP NOT NULL;

ALTER TABLE media_processing_jobs
    ADD COLUMN render_submission_snapshot TEXT;

ALTER TABLE media_processing_jobs
    DROP CONSTRAINT media_job_target_operation_pair_check;

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT media_job_target_operation_pair_check
    CHECK (
        (canonical_target_operation_ref IS NULL AND canonical_target_operation_version IS NULL
            AND job_type <> 'RENDER')
        OR (
            canonical_target_operation_ref IS NOT NULL
            AND LENGTH(TRIM(canonical_target_operation_ref)) > 0
            AND canonical_target_operation_version BETWEEN 1 AND 9007199254740991
            AND (
                job_type IN ('VISION', 'MULTIMODAL')
                OR (job_type = 'RENDER'
                    AND canonical_target_operation_ref = 'media.operation.action.submit-render'
                    AND canonical_target_operation_version = 1)
            )
        )
    );

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT media_job_render_submission_shape_check
    CHECK (
        (job_type = 'RENDER' AND artifact_id IS NULL AND provider_id IS NULL
            AND render_submission_snapshot IS NOT NULL)
        OR (job_type <> 'RENDER' AND artifact_id IS NOT NULL AND provider_id IS NOT NULL
            AND render_submission_snapshot IS NULL)
    );

ALTER TABLE media_processing_attempts
    ALTER COLUMN provider_id DROP NOT NULL;

ALTER TABLE media_processing_attempts
    ADD COLUMN execution_kind VARCHAR(32) NOT NULL DEFAULT 'PROVIDER';

ALTER TABLE media_processing_attempts
    ADD COLUMN output_slot_id VARCHAR(128);

ALTER TABLE media_processing_attempts
    ADD CONSTRAINT media_processing_attempt_execution_shape_check
    CHECK (
        (execution_kind = 'PROVIDER' AND provider_id IS NOT NULL AND output_slot_id IS NULL)
        OR (execution_kind = 'LOCAL_RENDER' AND provider_id IS NULL
            AND output_slot_id IS NOT NULL AND LENGTH(TRIM(output_slot_id)) > 0)
    );
