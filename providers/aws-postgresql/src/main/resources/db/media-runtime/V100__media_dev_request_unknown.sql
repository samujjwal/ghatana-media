-- A speech provider may have run. Keep this fence across restarts and retention pruning.
ALTER TABLE media_dev_request_ledger DROP CONSTRAINT media_dev_request_ledger_state_check;
ALTER TABLE media_dev_request_ledger ADD CONSTRAINT media_dev_request_ledger_state_check
    CHECK (state IN ('IN_PROGRESS', 'COMPLETED', 'RELEASED', 'ERASED', 'UNKNOWN'));
