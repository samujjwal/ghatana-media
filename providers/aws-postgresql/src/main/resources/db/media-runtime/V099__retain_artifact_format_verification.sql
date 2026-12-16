-- An admitted artifact outlives its upload session. Keep its exact signature evidence
-- until the artifact is erased. Unbound rejection records are removed with expired
-- uploads by the privacy maintenance authority.
ALTER TABLE media_artifact_format_verifications
    DROP CONSTRAINT fk_media_format_verification_upload;
