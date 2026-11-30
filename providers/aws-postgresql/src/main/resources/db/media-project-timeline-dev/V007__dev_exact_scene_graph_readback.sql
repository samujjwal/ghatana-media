-- DEV_ONLY exact-version SceneGraph observations for the storyboard read adapter.
-- These tables add no write route or authority; records are seeded only by an
-- independently authorized source fixture/provider that this lane does not yet define.
CREATE TABLE media_scene_graph_versions (
    tenant_id TEXT NOT NULL,
    project_id TEXT NOT NULL,
    scene_graph_id TEXT NOT NULL,
    semantic_version TEXT NOT NULL CHECK (semantic_version !~* '^sha256:[a-f0-9]{64}$'),
    content_bytes BYTEA NOT NULL,
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[a-f0-9]{64}$'),
    PRIMARY KEY (tenant_id, project_id, scene_graph_id, semantic_version),
    FOREIGN KEY (tenant_id, project_id)
        REFERENCES media_timeline_projects (tenant_id, project_id)
);

CREATE TABLE media_scene_graph_asset_version_refs (
    tenant_id TEXT NOT NULL,
    project_id TEXT NOT NULL,
    scene_graph_id TEXT NOT NULL,
    semantic_version TEXT NOT NULL,
    ref_order INTEGER NOT NULL CHECK (ref_order >= 0),
    media_asset_id TEXT NOT NULL,
    artifact_id TEXT NOT NULL,
    artifact_version_id TEXT NOT NULL CHECK (artifact_version_id !~* '^sha256:[a-f0-9]{64}$'),
    PRIMARY KEY (tenant_id, project_id, scene_graph_id, semantic_version, ref_order),
    UNIQUE (tenant_id, project_id, scene_graph_id, semantic_version, media_asset_id),
    FOREIGN KEY (tenant_id, project_id, scene_graph_id, semantic_version)
        REFERENCES media_scene_graph_versions (tenant_id, project_id, scene_graph_id, semantic_version)
);

-- The explicit marker prevents an empty query result from being mistaken for
-- a proven empty membership set. UNKNOWN never permits graph admission.
CREATE TABLE media_project_revision_asset_memberships (
    tenant_id TEXT NOT NULL,
    project_id TEXT NOT NULL,
    revision_id TEXT NOT NULL,
    evidence_state TEXT NOT NULL CHECK (evidence_state IN ('EXACT', 'UNKNOWN')),
    PRIMARY KEY (tenant_id, project_id, revision_id),
    FOREIGN KEY (tenant_id, project_id, revision_id)
        REFERENCES media_timeline_revisions (tenant_id, project_id, revision_id)
);

-- A row is the exact ProjectRevision -> MediaAsset -> ArtifactVersion relation.
CREATE TABLE media_project_revision_asset_version_refs (
    tenant_id TEXT NOT NULL,
    project_id TEXT NOT NULL,
    revision_id TEXT NOT NULL,
    ref_order INTEGER NOT NULL CHECK (ref_order >= 0),
    media_asset_id TEXT NOT NULL,
    artifact_id TEXT NOT NULL,
    artifact_version_id TEXT NOT NULL CHECK (artifact_version_id !~* '^sha256:[a-f0-9]{64}$'),
    PRIMARY KEY (tenant_id, project_id, revision_id, ref_order),
    UNIQUE (tenant_id, project_id, revision_id, media_asset_id),
    FOREIGN KEY (tenant_id, project_id, revision_id)
        REFERENCES media_project_revision_asset_memberships (tenant_id, project_id, revision_id)
);

CREATE FUNCTION media_reject_scene_graph_readback_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'DEV_ONLY SceneGraph readback evidence is immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER media_scene_graph_versions_immutable
    BEFORE UPDATE OR DELETE ON media_scene_graph_versions
    FOR EACH ROW EXECUTE FUNCTION media_reject_scene_graph_readback_mutation();

CREATE TRIGGER media_scene_graph_asset_version_refs_immutable
    BEFORE UPDATE OR DELETE ON media_scene_graph_asset_version_refs
    FOR EACH ROW EXECUTE FUNCTION media_reject_scene_graph_readback_mutation();

CREATE TRIGGER media_project_revision_asset_memberships_immutable
    BEFORE UPDATE OR DELETE ON media_project_revision_asset_memberships
    FOR EACH ROW EXECUTE FUNCTION media_reject_scene_graph_readback_mutation();

CREATE TRIGGER media_project_revision_asset_version_refs_immutable
    BEFORE UPDATE OR DELETE ON media_project_revision_asset_version_refs
    FOR EACH ROW EXECUTE FUNCTION media_reject_scene_graph_readback_mutation();
