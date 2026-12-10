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
            AND LENGTH(creative_operation_snapshot) BETWEEN 2 AND 262144
            AND (creative_operation_snapshot::jsonb ->> 'version') = 'media.creative-operation-submission.v1'
            AND (creative_operation_snapshot::jsonb ->> 'operationRef') = canonical_target_operation_ref
            AND (creative_operation_snapshot::jsonb ->> 'operationVersion')::BIGINT = canonical_target_operation_version
            AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages') = 'array'
            AND ((canonical_target_operation_ref = 'media.operation.capability.media-animation-output-output-composited-video'
                    AND jsonb_array_length(creative_operation_snapshot::jsonb -> 'stages') = 1
                    AND (creative_operation_snapshot::jsonb -> 'stages' -> 0 ->> 'operationRef') = canonical_target_operation_ref)
                OR (canonical_target_operation_ref = 'media.operation.spatial-export.execute.v1'
                    AND jsonb_array_length(creative_operation_snapshot::jsonb -> 'stages') = 3
                    AND (creative_operation_snapshot::jsonb -> 'stages' -> 0 ->> 'operationRef')
                        = 'media.operation.capability.media-animation-3d'
                    AND (creative_operation_snapshot::jsonb -> 'stages' -> 1 ->> 'operationRef')
                        = 'media.operation.capability.media-animation-output-output-composited-video'
                    AND (creative_operation_snapshot::jsonb -> 'stages' -> 2 ->> 'operationRef')
                        = canonical_target_operation_ref))
            AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 0 -> 'inputs') = 'array'
            AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 0 -> 'binding') = 'object'
            AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 0 -> 'outputSlots') = 'array'
            AND (jsonb_array_length(creative_operation_snapshot::jsonb -> 'stages') = 1
                OR (jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 1 -> 'inputs') = 'array'
                    AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 1 -> 'binding') = 'object'
                    AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 1 -> 'outputSlots') = 'array'
                    AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 2 -> 'inputs') = 'array'
                    AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 2 -> 'binding') = 'object'
                    AND jsonb_typeof(creative_operation_snapshot::jsonb -> 'stages' -> 2 -> 'outputSlots') = 'array'))
        )
        OR (job_type <> 'RENDER' AND artifact_id IS NOT NULL AND provider_id IS NOT NULL
            AND render_submission_snapshot IS NULL AND creative_operation_snapshot IS NULL)
    );
