ALTER TABLE media_processing_jobs
    ADD COLUMN transcode_submission_snapshot TEXT;

ALTER TABLE media_processing_jobs
    DROP CONSTRAINT media_job_target_operation_pair_check;

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT media_job_target_operation_pair_check
    CHECK (
        (canonical_target_operation_ref IS NULL AND canonical_target_operation_version IS NULL AND job_type <> 'RENDER')
        OR (
            canonical_target_operation_ref IS NOT NULL
            AND LENGTH(TRIM(canonical_target_operation_ref)) > 0
            AND canonical_target_operation_version BETWEEN 1 AND 9007199254740991
            AND (
                job_type IN ('VISION', 'MULTIMODAL')
                OR (job_type = 'RENDER'
                    AND canonical_target_operation_ref = 'media.operation.action.submit-render'
                    AND canonical_target_operation_version = 1)
                OR (job_type = 'TRANSCODE'
                    AND canonical_target_operation_ref = 'media.operation.capability.media-deliver-transcode'
                    AND canonical_target_operation_version = 1)
            )
        )
    );

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT media_job_transcode_submission_shape_check
    CHECK (
        (job_type = 'TRANSCODE' AND canonical_target_operation_ref IS NOT NULL
            AND canonical_target_operation_version IS NOT NULL AND transcode_submission_snapshot IS NOT NULL)
        OR ((job_type <> 'TRANSCODE' OR canonical_target_operation_ref IS NULL)
            AND transcode_submission_snapshot IS NULL)
    );
