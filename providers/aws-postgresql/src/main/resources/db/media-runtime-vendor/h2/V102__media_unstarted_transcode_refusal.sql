-- Preserve the reservation for a proven unstarted cancellation or delegation refusal.
ALTER TABLE media_processing_attempts DROP CONSTRAINT media_transcode_reservation_shape;
ALTER TABLE media_processing_attempts ADD CONSTRAINT media_transcode_reservation_shape CHECK (
    (lease_owner IS NOT NULL OR (
        transcode_reservation IS NOT NULL
        AND provider_operation_id IS NULL AND provider_receipt_id IS NULL
        AND transcode_effect_started IS NULL AND result_digest IS NULL AND outputs_recorded = FALSE
        AND (state = 'DISPATCH_INTENDED' OR (
            state = 'NO_EFFECT_PROVEN'
            AND observation_json LIKE '%"finality":"NO_EFFECT_PROVEN"%'
            AND (
                (observation_json LIKE '%"source":"cancelled-unmarked-transcode"%'
                 AND observation_json LIKE '%"cancellationRequestId":"%"%')
                OR (observation_json LIKE '%"source":"failed-unmarked-transcode"%'
                    AND (observation_json LIKE '%"failureCode":"WORKLOAD_DELEGATION_DENIED"%'
                         OR observation_json LIKE '%"failureCode":"WORKLOAD_DELEGATION_CONFLICT"%'
                         OR observation_json LIKE '%"failureCode":"WORKLOAD_USER_BEARER_REQUIRED"%'
                         OR observation_json LIKE '%"failureCode":"WORKLOAD_WORKSPACE_BINDING_CONFLICT"%'))
            )
        ))
    ))
    AND (transcode_reservation IS NULL OR (
        execution_kind = 'PROVIDER' AND attempt_number = 1 AND fencing_token > 0
        AND transcode_reservation IS JSON OBJECT
    ))
);
