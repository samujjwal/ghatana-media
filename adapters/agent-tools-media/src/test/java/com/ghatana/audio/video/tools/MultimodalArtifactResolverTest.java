package com.ghatana.audio.video.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalOperationBinding;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MultimodalArtifactResolverTest {
    @Test
    void comparesEveryOptionalAssertionAgainstTheCurrentOwnedVersion() {
        Instant now = Instant.now();
        var actor = new AuthenticatedPrincipal("tenant", "owner", now);
        var source = new MediaArtifactVersionReference("source", "av1_source");
        var artifact = new MediaArtifact("tenant", "owner", "source", "av1_source", "source.mp4", "video/mp4",
                42, "a".repeat(64), "object", "INTERNAL", now, now.plusSeconds(120), Map.of());
        var owner = mock(MediaProcessingRuntimePort.class);
        when(owner.artifact("tenant", "owner", source)).thenReturn(Optional.of(artifact));
        var resolver = new MultimodalArtifactResolver(owner);
        var binding = CanonicalOperationBinding.newBuilder().setSourceArtifactId("source")
                .setSourceVersionId("av1_source").build();
        var exact = new MultimodalCanonicalRequestAdapter.MappedRequest(binding, Map.of(),
                new MultimodalCanonicalRequestAdapter.ArtifactMetadataAssertions(source.canonicalRef(), "video/mp4", 42L));
        assertThat(resolver.resolve(actor, exact)).contains(artifact);
        verify(owner, never()).artifact("tenant", "owner", "source");
        // A legacy port exposing only the current head cannot resolve the selected immutable version.
        var headOnly = mock(MediaProcessingRuntimePort.class);
        when(headOnly.artifact("tenant", "owner", "source")).thenReturn(Optional.of(artifact));
        assertThat(new MultimodalArtifactResolver(headOnly).resolve(actor, exact)).isEmpty();
        for (var assertions : java.util.List.of(
                new MultimodalCanonicalRequestAdapter.ArtifactMetadataAssertions(
                        new MediaArtifactVersionReference("source", "av1_other").canonicalRef(), null, null),
                new MultimodalCanonicalRequestAdapter.ArtifactMetadataAssertions("unresolved-source-ref", null, null),
                new MultimodalCanonicalRequestAdapter.ArtifactMetadataAssertions(null, "audio/wav", null),
                new MultimodalCanonicalRequestAdapter.ArtifactMetadataAssertions(null, null, 41L))) {
            assertThat(resolver.resolve(actor, new MultimodalCanonicalRequestAdapter.MappedRequest(
                    binding, Map.of(), assertions))).isEmpty();
        }
        assertThat(resolver.resolve(new AuthenticatedPrincipal("tenant", "other", now), exact)).isEmpty();
    }
}
