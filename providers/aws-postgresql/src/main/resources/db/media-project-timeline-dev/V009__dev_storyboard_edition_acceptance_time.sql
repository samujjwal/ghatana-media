-- Stable host observation time for immutable append readback and exact request replay.
ALTER TABLE media_storyboard_plan_editions
    ADD COLUMN accepted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp();
