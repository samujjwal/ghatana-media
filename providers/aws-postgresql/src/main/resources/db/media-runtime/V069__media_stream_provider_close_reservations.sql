-- An EOS frame may enter DRAINING before a provider close is attempted. Keep that close reservation separate.
CREATE TABLE media_stream_provider_close_reservations (
    tenant_id VARCHAR(255) NOT NULL,
    session_id VARCHAR(255) NOT NULL,
    reserved_session_version BIGINT NOT NULL CHECK (reserved_session_version > 0),
    reserved_at BIGINT NOT NULL,
    PRIMARY KEY (tenant_id, session_id),
    CONSTRAINT fk_media_stream_provider_close_session FOREIGN KEY (tenant_id, session_id)
        REFERENCES media_stream_sessions (tenant_id, session_id) ON DELETE CASCADE
);
