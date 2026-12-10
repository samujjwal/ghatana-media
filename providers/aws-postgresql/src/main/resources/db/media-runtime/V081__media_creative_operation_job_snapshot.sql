ALTER TABLE media_processing_jobs
    ADD COLUMN creative_operation_snapshot TEXT;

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
                OR (job_type = 'RENDER'
                    AND canonical_target_operation_ref IN (
                        'media.operation.capability.media-animation-output-output-composited-video',
                        'media.operation.spatial-export.execute.v1')
                    AND canonical_target_operation_version = 1)
                OR (job_type = 'TRANSCODE'
                    AND canonical_target_operation_ref = 'media.operation.capability.media-deliver-transcode'
                    AND canonical_target_operation_version = 1)
            )
        )
    );

ALTER TABLE media_processing_jobs
    DROP CONSTRAINT media_job_render_submission_shape_check;

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT media_job_render_submission_shape_check
    CHECK (
        (job_type = 'RENDER' AND artifact_id IS NULL AND provider_id IS NULL
            AND canonical_target_operation_ref = 'media.operation.action.submit-render'
            AND render_submission_snapshot IS NOT NULL AND creative_operation_snapshot IS NULL)
        OR (job_type = 'RENDER' AND artifact_id IS NULL AND provider_id IS NULL
            AND canonical_target_operation_ref IN (
                'media.operation.capability.media-animation-output-output-composited-video',
                'media.operation.spatial-export.execute.v1')
            AND canonical_target_operation_version = 1
            AND render_submission_snapshot IS NULL AND creative_operation_snapshot IS NOT NULL
            AND LENGTH(creative_operation_snapshot) BETWEEN 2 AND 262144)
        OR (job_type <> 'RENDER' AND artifact_id IS NOT NULL AND provider_id IS NOT NULL
            AND render_submission_snapshot IS NULL AND creative_operation_snapshot IS NULL)
    );
