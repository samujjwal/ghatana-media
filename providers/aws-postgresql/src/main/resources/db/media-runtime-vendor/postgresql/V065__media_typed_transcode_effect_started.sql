-- Keep the first crossing marker independently of mutable provider observations.
ALTER TABLE media_processing_attempts
    ADD COLUMN transcode_effect_started JSONB,
    ADD CONSTRAINT media_transcode_effect_started_shape CHECK (
        transcode_effect_started IS NULL OR (
            transcode_reservation IS NOT NULL
            AND lease_owner IS NOT NULL
            AND state <> 'DISPATCH_INTENDED'
            AND jsonb_typeof(transcode_effect_started) = 'object'
        )
    );
