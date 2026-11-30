package com.ghatana.media.production.timeline;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class StoryboardSceneGraphResolverTest {
    @Test
    void contentDigestCannotBeUsedAsSceneGraphOrArtifactVersionIdentity() {
        String contentDigest = "sha256:" + "a".repeat(64);

        assertThatThrownBy(() -> new StoryboardSceneGraphResolver.ArtifactVersionRef(
                "tenant-1", "artifact-1", contentDigest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be a content digest");
        assertThatThrownBy(() -> new StoryboardSceneGraphResolver.SceneGraphSelector(
                "project-1", "scene-graph-1", contentDigest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be a content digest");
        assertThatThrownBy(() -> new StoryboardSceneGraphResolver.SceneGraphRef(
                "tenant-1", "project-1", "scene-graph-1", contentDigest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be a content digest");
        assertThatThrownBy(() -> new StoryboardPlanner.SceneGraphRef(
                "tenant-1", "project-1", "scene-graph-1", contentDigest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be a content digest");
    }
}
