package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.*;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevRigProcessingRightsTest {
    @Test
    void requiresCurrentRightsForBothVideoAndSpatialOutputs() {
        var artifact = new MediaArtifact("tenant", "owner", "asset", "av1_exact", "asset.png", "image/png", 1,
                "a".repeat(64), "fixture:asset", "INTERNAL", Instant.EPOCH, Instant.MAX, Map.of());
        var purposes = new ArrayList<String>();
        var resolver = new RightsConsentResolver() {
            boolean denySpatial;
            @Override public String resolverId() { return "fixture"; }
            @Override public boolean ready() { return true; }
            @Override public Resolution resolve(ResolutionRequest request) {
                purposes.add(request.purpose());
                assertThat(request.artifactVersion()).isEqualTo(artifact.versionId());
                assertThat(request.contentSha256()).isEqualTo(artifact.sha256());
                if (denySpatial && request.purpose().equals("media.spatial.export")) {
                    return new Resolution(Verdict.DENIED, Set.of(Reason.LICENSE_PURPOSE_NOT_ALLOWED), List.of(), resolverId());
                }
                return new Resolution(Verdict.ADMITTED, Set.of(), List.of("att-" + request.purpose()), resolverId());
            }
        };
        var admitted = MediaDevRigRuntime.resolveRigProcessingRights(resolver, "tenant", artifact);
        assertThat(purposes).containsExactly("media.project.render", "media.spatial.export");
        assertThat(admitted.attestationIds()).hasSize(2);
        resolver.denySpatial = true;
        assertThat(MediaDevRigRuntime.resolveRigProcessingRights(resolver, "tenant", artifact).admitted()).isFalse();
    }
}
