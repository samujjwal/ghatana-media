package com.ghatana.audio.video.tools;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves PXD-240 selectors through the current owner-scoped artifact port.
 * Metadata consistency does not establish permission to process the artifact.
 */
final class MultimodalArtifactResolver {
    private final MediaProcessingRuntimePort owner;

    MultimodalArtifactResolver(MediaProcessingRuntimePort owner) {
        this.owner = Objects.requireNonNull(owner, "owner");
    }

    Optional<MediaArtifact> resolve(AuthenticatedPrincipal actor,
            MultimodalCanonicalRequestAdapter.MappedRequest request) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(request, "request");
        try {
            var binding = request.binding();
            var selected = new MediaArtifactVersionReference(binding.getSourceArtifactId(), binding.getSourceVersionId());
            var artifact = owner.artifact(actor.tenantId(), actor.principalId(), selected.artifactId())
                    .filter(value -> actor.tenantId().equals(value.tenantId())
                            && actor.principalId().equals(value.principalId())
                            && selected.equals(MediaArtifactVersionReference.from(value))
                            && value.expiresAt().isAfter(Instant.now()));
            if (artifact.isEmpty()) return Optional.empty();
            var assertions = request.artifactMetadataAssertions();
            if (assertions.sourceRef() != null) {
                var referenced = MediaArtifactVersionReference.parse(assertions.sourceRef());
                if (!selected.equals(referenced)) return Optional.empty();
                var resolved = owner.artifact(actor.tenantId(), actor.principalId(), referenced.artifactId());
                if (!artifact.equals(resolved)) return Optional.empty();
            }
            if (assertions.declaredMediaType() != null
                    && !assertions.declaredMediaType().equals(artifact.orElseThrow().contentType())) return Optional.empty();
            if (assertions.declaredByteLength() != null
                    && assertions.declaredByteLength() != artifact.orElseThrow().sizeBytes()) return Optional.empty();
            return artifact;
        } catch (RuntimeException unavailableOrInvalid) {
            return Optional.empty();
        }
    }
}
