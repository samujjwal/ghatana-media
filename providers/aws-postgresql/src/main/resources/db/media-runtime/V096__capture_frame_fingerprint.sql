-- No backfill. A cursor alone cannot prove the bytes or timing of a prior capture.
ALTER TABLE media_stream_frame_outcomes ADD COLUMN capture_fingerprint VARCHAR(64)
    CHECK (capture_fingerprint IS NULL OR
           (outcome = 'ACK' AND source_version IS NOT NULL AND length(capture_fingerprint) = 64));
