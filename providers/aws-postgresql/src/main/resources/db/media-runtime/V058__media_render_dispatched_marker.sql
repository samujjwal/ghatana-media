ALTER TABLE media_processing_attempts
    DROP CONSTRAINT media_attempt_state_check;

ALTER TABLE media_processing_attempts
    ADD CONSTRAINT media_attempt_state_check CHECK (state IN (
        'DISPATCH_INTENDED','DISPATCHED','OUTCOME_UNKNOWN','SUCCEEDED','FAILED','NO_EFFECT_PROVEN'
    ));
