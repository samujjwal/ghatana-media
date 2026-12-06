-- Bind source ownership to a source workspace and distinguish byte-consuming project effects
-- from metadata-only project references. Existing rows remain usable for their original scopes,
-- but their blank source workspace cannot authorize workspace-bound project use.
ALTER TABLE media_source_records
    ADD COLUMN source_workspace_id VARCHAR(255) NOT NULL DEFAULT '';

ALTER TABLE media_source_rights_decisions
    DROP CONSTRAINT media_source_decision_use_context_check;

ALTER TABLE media_source_rights_decisions
    ADD CONSTRAINT media_source_decision_use_context_check CHECK (
        (use_mode = 'PROCESSING'
            AND provider_id <> '' AND provider_version <> ''
            AND workspace_id = '' AND source_workspace_id = '' AND project_id = '' AND expected_head_revision_id = ''
            AND project_revision_id = '' AND timeline_id = '' AND timeline_semantic_version_id = ''
            AND project_policy_decision_id = '')
        OR
        (use_mode = 'WORKSPACE_BOUND_PROCESSING'
            AND provider_id <> '' AND provider_version <> ''
            AND workspace_id <> '' AND source_workspace_id <> '' AND project_id <> ''
            AND expected_head_revision_id <> '' AND project_revision_id <> '' AND timeline_id <> ''
            AND timeline_semantic_version_id <> '' AND project_policy_decision_id <> ''
            AND project_policy_decision_id <> policy_decision_id)
        OR
        (use_mode = 'LOCAL_METADATA_REFERENCE'
            AND provider_id = '' AND provider_version = ''
            AND processing_boundary = 'LOCAL' AND processing_region = 'local' AND provider_retention = 'NONE'
            AND operation = 'media.operation-slice.attach-source-asset'
            AND purpose = 'media.project.source-asset.attach'
            AND workspace_id <> '' AND source_workspace_id <> '' AND project_id <> ''
            AND expected_head_revision_id <> '' AND project_revision_id <> '' AND timeline_id <> ''
            AND timeline_semantic_version_id <> '' AND project_policy_decision_id <> ''
            AND project_policy_decision_id <> policy_decision_id)
    );
