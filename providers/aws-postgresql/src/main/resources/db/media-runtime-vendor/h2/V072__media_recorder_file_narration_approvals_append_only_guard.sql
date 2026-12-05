-- H2 lineage counterpart of the PostgreSQL V072 append-only database guard.
COMMENT ON TABLE media_recorder_file_narration_approvals IS
    'Durable exact-scope FILE narration approvals; approval rows and revocation events are append-only.';
