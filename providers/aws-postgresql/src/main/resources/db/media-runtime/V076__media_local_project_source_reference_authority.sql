-- A local project source reference has no processing provider. Keep this effect distinct from
-- existing processing decisions and persist the exact project/timeline context and both policy ALLOWs.
ALTER TABLE media_source_rights_decisions
    ADD COLUMN use_mode VARCHAR(40) NOT NULL DEFAULT 'PROCESSING';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN workspace_id VARCHAR(255) NOT NULL DEFAULT '';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN source_workspace_id VARCHAR(255) NOT NULL DEFAULT '';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN project_id VARCHAR(255) NOT NULL DEFAULT '';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN expected_head_revision_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN project_revision_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN timeline_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN timeline_semantic_version_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE media_source_rights_decisions
    ADD COLUMN project_policy_decision_id VARCHAR(255) NOT NULL DEFAULT '';

ALTER TABLE media_source_rights_decisions
    ADD CONSTRAINT media_source_decision_use_context_check CHECK (
        (use_mode = 'PROCESSING'
            AND provider_id <> '' AND provider_version <> ''
            AND workspace_id = '' AND source_workspace_id = '' AND project_id = '' AND expected_head_revision_id = ''
            AND project_revision_id = '' AND timeline_id = '' AND timeline_semantic_version_id = ''
            AND project_policy_decision_id = '')
        OR
        (use_mode = 'LOCAL_METADATA_REFERENCE'
            AND provider_id = '' AND provider_version = ''
            AND processing_boundary = 'LOCAL' AND processing_region = 'local' AND provider_retention = 'NONE'
            AND operation = 'media.operation-slice.attach-source-asset'
            AND purpose = 'media.project.source-asset.attach'
            AND workspace_id <> '' AND source_workspace_id <> '' AND project_id <> '' AND expected_head_revision_id <> ''
            AND project_revision_id <> '' AND timeline_id <> '' AND timeline_semantic_version_id <> ''
            AND project_policy_decision_id <> '' AND project_policy_decision_id <> policy_decision_id)
    );
