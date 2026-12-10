ALTER TABLE media_stream_sessions
    ADD COLUMN in_flight_frame_modality VARCHAR(8);
ALTER TABLE media_stream_sessions
    ADD COLUMN last_frame_modality VARCHAR(8);

ALTER TABLE media_stream_sessions
    ADD CONSTRAINT media_stream_frame_modality_shape_check CHECK (
        (in_flight_frame_modality IS NULL OR
            (stream_kind = 'MULTIMODAL' AND in_flight_sequence IS NOT NULL
                AND in_flight_frame_modality IN ('AUDIO', 'VIDEO')))
        AND (last_frame_modality IS NULL OR
            (stream_kind = 'MULTIMODAL' AND last_frame_modality IN ('AUDIO', 'VIDEO')
                AND last_sequence >= sequence_start))
    );

ALTER TABLE media_stream_sessions
    DROP CONSTRAINT media_stream_source_pts_video_bound_check;
ALTER TABLE media_stream_sessions
    ADD CONSTRAINT media_stream_source_pts_video_bound_check CHECK (
        source_pts_status IS NULL OR
            ((stream_kind = 'VIDEO'
                OR (stream_kind = 'MULTIMODAL' AND COALESCE(last_frame_modality = 'VIDEO', FALSE)))
                AND source_version IS NOT NULL AND source_cursor IS NOT NULL)
    );
