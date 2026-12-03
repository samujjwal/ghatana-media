-- Pre-worker reservations use the canonical attempt row and its existing fence.
ALTER TABLE media_processing_attempts ALTER COLUMN lease_owner DROP NOT NULL;
ALTER TABLE media_processing_attempts ADD COLUMN transcode_reservation JSONB;
ALTER TABLE media_processing_attempts ADD CONSTRAINT media_transcode_reservation_shape CHECK (
    (lease_owner IS NOT NULL OR (
        transcode_reservation IS NOT NULL
        AND state = 'DISPATCH_INTENDED'
        AND provider_operation_id IS NULL
        AND provider_receipt_id IS NULL
    ))
    AND (transcode_reservation IS NULL OR (
        execution_kind = 'PROVIDER'
        AND attempt_number = 1
        AND fencing_token > 0
        AND transcode_reservation IS JSON OBJECT
    ))
);
