-- Source-rights decision receipts persist the exact operation identity admitted by the
-- source record. Preserve legacy rows while supporting canonical operation references
-- up to the 255-character bound enforced by the shared source-rights contract.
ALTER TABLE media_source_rights_decisions
    ALTER COLUMN operation SET DATA TYPE VARCHAR(255);
