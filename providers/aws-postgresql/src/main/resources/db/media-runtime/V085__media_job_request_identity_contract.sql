-- V084 backfilled and verified the versioned discriminator and added the replacement
-- unique key. Remove the former tenant-only key so canonical submit-render v1 may reuse
-- a request ID across principals while the normalized key preserves legacy collisions.
ALTER TABLE media_processing_jobs
    DROP CONSTRAINT uk_media_job_request;
