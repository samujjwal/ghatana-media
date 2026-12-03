ALTER TABLE media_recorder_capture_upload_reservations
    ADD COLUMN final_receipt_ref VARCHAR(128);
ALTER TABLE media_recorder_capture_upload_reservations
    ADD COLUMN final_artifact_version_ref VARCHAR(369);
ALTER TABLE media_recorder_capture_upload_reservations
    ADD CONSTRAINT media_capture_final_receipt_shape CHECK (
        (final_receipt_ref IS NULL AND final_artifact_version_ref IS NULL)
        OR (upload_id IS NOT NULL AND final_receipt_ref IS NOT NULL AND final_artifact_version_ref IS NOT NULL)
    );
