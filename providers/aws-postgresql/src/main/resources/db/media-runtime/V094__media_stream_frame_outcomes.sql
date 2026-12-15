-- No backfill. A session checkpoint cannot identify earlier provider attempts.
CREATE TABLE media_stream_frame_outcomes (
    tenant_id VARCHAR(255) NOT NULL,
    session_id VARCHAR(255) NOT NULL,
    frame_sequence BIGINT NOT NULL CHECK (frame_sequence >= 0),
    attempt_id VARCHAR(128) NOT NULL,
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('ACK', 'EOS', 'UNKNOWN')),
    session_version BIGINT NOT NULL,
    lease_expires_at BIGINT NOT NULL,
    acknowledgement_revision BIGINT NOT NULL,
    frame_modality VARCHAR(16),
    source_version VARCHAR(384),
    source_cursor BIGINT,
    source_pts_status VARCHAR(32),
    source_pts_ticks BIGINT,
    source_pts_timebase_numerator BIGINT,
    source_pts_timebase_denominator BIGINT,
    source_pts_clock_id TEXT,
    source_pts_unknown_reason TEXT,
    PRIMARY KEY (tenant_id, session_id, frame_sequence),
    FOREIGN KEY (tenant_id, session_id)
        REFERENCES media_stream_sessions (tenant_id, session_id) ON DELETE CASCADE,
    CHECK ((source_version IS NULL) = (source_cursor IS NULL)),
    CHECK (outcome = 'ACK' OR (source_version IS NULL AND source_pts_status IS NULL))
);
