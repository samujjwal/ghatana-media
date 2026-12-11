-- Preserve the historical tenant/request identity while explicitly versioning the
-- principal-scoped submit-render v1 identity. The old tenant-wide unique constraint
-- remains in place until V085 contracts it after this backfill and replacement key.
ALTER TABLE media_processing_jobs
    ADD COLUMN request_identity_scope VARCHAR(32) NOT NULL DEFAULT 'TENANT_REQUEST';

ALTER TABLE media_processing_jobs
    ADD COLUMN request_identity_version SMALLINT NOT NULL DEFAULT 1;

ALTER TABLE media_processing_jobs
    ADD COLUMN request_identity_principal_id VARCHAR(255) NOT NULL DEFAULT '';

-- This discriminator is derived only from the exact accepted operation identity.
-- Existing job IDs, request IDs, ownership, snapshots, and reconciliation rows remain intact.
UPDATE media_processing_jobs
SET request_identity_scope = 'TENANT_PRINCIPAL',
    request_identity_principal_id = principal_id
WHERE job_type = 'RENDER'
  AND canonical_target_operation_ref = 'media.operation.action.submit-render'
  AND canonical_target_operation_version = 1;

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT media_job_request_identity_shape_check
    CHECK (
        request_identity_version = 1
        AND (
            (request_identity_scope = 'TENANT_REQUEST'
                AND request_identity_principal_id = ''
                AND NOT (job_type = 'RENDER'
                    AND canonical_target_operation_ref = 'media.operation.action.submit-render'
                    AND canonical_target_operation_version = 1))
            OR (request_identity_scope = 'TENANT_PRINCIPAL'
                AND LENGTH(TRIM(principal_id)) > 0
                AND request_identity_principal_id = principal_id
                AND job_type = 'RENDER'
                AND canonical_target_operation_ref = 'media.operation.action.submit-render'
                AND canonical_target_operation_version = 1)
        )
    );

ALTER TABLE media_processing_jobs
    ADD CONSTRAINT uk_media_job_request_identity
    UNIQUE (tenant_id, request_id, request_identity_scope, request_identity_version,
        request_identity_principal_id);
