-- The DI child reserves only a fingerprint. Its parent owns any registered output.
ALTER TABLE media_dev_request_ledger DROP CONSTRAINT media_dev_request_ledger_completed_check;
ALTER TABLE media_dev_request_ledger ADD CONSTRAINT media_dev_request_ledger_completed_check CHECK (
    (state = 'COMPLETED' AND completed_at IS NOT NULL AND (
        (lane = 'scene-text-di-operation' AND outputs_json = '[]')
        OR (lane <> 'scene-text-di-operation' AND outputs_json <> '[]')))
    OR (state = 'ERASED' AND outputs_json = '[]')
    OR (state NOT IN ('COMPLETED', 'ERASED') AND completed_at IS NULL));
