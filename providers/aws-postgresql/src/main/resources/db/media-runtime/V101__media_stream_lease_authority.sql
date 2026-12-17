-- Legacy sessions have no issued lease authority. Never infer an epoch or budget for them.
ALTER TABLE media_stream_sessions ADD COLUMN lease_authority_version VARCHAR(128);
ALTER TABLE media_stream_sessions ADD COLUMN lease_fencing_token BIGINT;
ALTER TABLE media_stream_sessions ADD COLUMN reconnect_budget_remaining INTEGER;
ALTER TABLE media_stream_sessions ADD COLUMN lease_authority_expires_at BIGINT;
ALTER TABLE media_stream_sessions ADD COLUMN lease_authority_reconnect_count INTEGER;
ALTER TABLE media_stream_sessions ADD COLUMN frame_lease_fencing_token BIGINT;
ALTER TABLE media_stream_sessions ADD CONSTRAINT media_stream_lease_authority_complete CHECK (
    (lease_authority_version IS NULL AND lease_fencing_token IS NULL AND reconnect_budget_remaining IS NULL
        AND lease_authority_expires_at IS NULL AND lease_authority_reconnect_count IS NULL
        AND frame_lease_fencing_token IS NULL)
    OR (lease_authority_version IS NOT NULL AND lease_fencing_token IS NOT NULL
        AND reconnect_budget_remaining IS NOT NULL AND lease_authority_expires_at IS NOT NULL
        AND lease_authority_reconnect_count IS NOT NULL AND lease_expires_at IS NOT NULL
        AND lease_fencing_token BETWEEN 1 AND 9007199254740991
        AND reconnect_budget_remaining BETWEEN 0 AND 1000
        AND lease_authority_expires_at = lease_expires_at
        AND lease_authority_reconnect_count = reconnect_count
        AND ((in_flight_sequence IS NULL AND frame_lease_fencing_token IS NULL)
            OR (in_flight_sequence IS NOT NULL AND frame_lease_fencing_token IS NOT NULL
                AND frame_lease_fencing_token = lease_fencing_token)))
);
