-- Internal PXD-289 capture owner reservation. A different actor cannot allocate a second row for the attempt.
CREATE TABLE media_recorder_capture_upload_reservations (
    tenant_id VARCHAR(255) NOT NULL,
    run_id VARCHAR(384) NOT NULL,
    source_id VARCHAR(384) NOT NULL,
    capture_attempt_id VARCHAR(384) NOT NULL,
    principal_id VARCHAR(255) NOT NULL,
    upload_idempotency_key VARCHAR(255) NOT NULL,
    upload_request_fingerprint VARCHAR(80) NOT NULL,
    reservation_fingerprint VARCHAR(80) NOT NULL,
    reservation_json TEXT NOT NULL,
    upload_id VARCHAR(255),
    PRIMARY KEY (tenant_id, run_id, source_id, capture_attempt_id),
    UNIQUE (tenant_id, principal_id, upload_idempotency_key)
);
