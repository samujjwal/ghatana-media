package com.ghatana.multimodal.engine;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Canonical typed readback for an already owner-observed result pointer. */
public final class SourceGroundedCrossModalResultReader {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final MediaProcessingRuntimePort owner;
    private final int maxBytes;

    public SourceGroundedCrossModalResultReader(MediaProcessingRuntimePort owner, int maxBytes) {
        this.owner = Objects.requireNonNull(owner, "owner");
        if (maxBytes < 1) throw new IllegalArgumentException("result byte ceiling must be positive");
        this.maxBytes = maxBytes;
    }

    /** Missing, stale, unverifiable, malformed and denied results provide no typed readback. */
    public Optional<SourceGroundedCrossModalResultValidator.ValidatedArtifact> read(
            AuthenticatedPrincipal actor, Map<?, ?> ownerPointer, Set<String> requestedDimensions) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(requestedDimensions, "requestedDimensions");
        try {
            Set<String> dimensions = Set.copyOf(requestedDimensions);
            var pointer = SourceGroundedCrossModalResultValidator.parsePointer(ownerPointer);
            var exact = new MediaArtifactVersionReference(pointer.artifactId(), pointer.versionId());
            Optional<MediaArtifact> observed = owner.artifact(actor.tenantId(), actor.principalId(), exact.artifactId())
                    .filter(value -> actor.tenantId().equals(value.tenantId())
                            && actor.principalId().equals(value.principalId())
                            && exact.artifactId().equals(value.artifactId())
                            && exact.versionId().equals(value.versionId())
                            && "application/json".equals(value.contentType())
                            && value.sizeBytes() <= maxBytes && value.expiresAt().isAfter(Instant.now()));
            if (observed.isEmpty()) return Optional.empty();
            MediaArtifact artifact = observed.orElseThrow();
            if (pointer.declaredMediaType().filter(type -> !type.equals(artifact.contentType())).isPresent()
                    || (pointer.declaredByteLength().isPresent()
                        && pointer.declaredByteLength().getAsLong() != artifact.sizeBytes())) return Optional.empty();

            ByteBuffer content = ByteBuffer.allocate(Math.toIntExact(artifact.sizeBytes()));
            OutputStream bounded = new OutputStream() {
                @Override public void write(int value) { content.put((byte) value); }
                @Override public void write(byte[] bytes, int offset, int length) {
                    content.put(bytes, offset, length);
                }
            };
            var receipt = owner.copyArtifactContent(actor.tenantId(), actor.principalId(),
                    exact.artifactId(), artifact.version(), bounded, artifact.sizeBytes());
            if (receipt.isEmpty() || !receipt.get().version().equals(artifact.version())
                    || !receipt.get().sha256().equals(artifact.sha256())
                    || receipt.get().bytesCopied() != artifact.sizeBytes() || content.hasRemaining()
                    || !sha256(content.array()).equals(artifact.sha256())
                    || !owner.artifact(actor.tenantId(), actor.principalId(), exact.artifactId())
                        .filter(artifact::equals).filter(value -> value.expiresAt().isAfter(Instant.now())).isPresent()) {
                return Optional.empty();
            }
            Map<String, Object> document = JSON.readValue(content.array(), new TypeReference<>() { });
            return Optional.of(SourceGroundedCrossModalResultValidator.validate(
                    pointer, document, dimensions));
        } catch (IOException | RuntimeException invalidOrUnavailable) {
            return Optional.empty();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
