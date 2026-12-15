package com.ghatana.multimodal.engine;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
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

    /** Reopen from the durable parent, never from a caller-selected output pointer alone. */
    public Optional<SourceGroundedCrossModalResultValidator.ValidatedArtifact> readCompleted(
            AuthenticatedPrincipal actor, String jobId, MediaArtifactVersionReference source,
            Set<String> requestedDimensions) {
        try {
            Set<String> dimensions = Set.copyOf(requestedDimensions);
            var job = owner.job(actor.tenantId(), actor.principalId(), jobId).orElseThrow();
            if (!jobId.equals(job.jobId()) || !actor.tenantId().equals(job.tenantId())
                    || !actor.principalId().equals(job.principalId()) || job.status() != JobStatus.COMPLETED
                    || job.jobType() != JobType.MULTIMODAL || !source.artifactId().equals(job.artifactId())
                    || !SourceGroundedCrossModalResultPublisher.OPERATION.equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(1).equals(job.canonicalTargetOperationVersion())
                    || !(job.result().get("outputs") instanceof List<?> outputs) || outputs.size() != 1
                    || !(outputs.getFirst() instanceof Map<?, ?> pointer)) return Optional.empty();
            var parsed = SourceGroundedCrossModalResultValidator.parsePointer(pointer);
            var output = new MediaArtifactVersionReference(parsed.artifactId(), parsed.versionId());
            if (!List.of(output.canonicalRef()).equals(job.result().get("outputVersionRefs"))
                    || !parsed.sourceRef().equals(Optional.of(source.canonicalRef()))) return Optional.empty();
            var input = owner.artifact(actor.tenantId(), actor.principalId(), source.artifactId()).orElseThrow();
            if (!actor.tenantId().equals(input.tenantId()) || !actor.principalId().equals(input.principalId())
                    || !source.equals(MediaArtifactVersionReference.from(input))
                    || !input.version().value().equals(job.expectedArtifactVersion())
                    || !input.expiresAt().isAfter(Instant.now())) return Optional.empty();
            var artifact = owner.artifact(actor.tenantId(), actor.principalId(), output.artifactId()).orElseThrow();
            var metadata = artifact.metadata();
            if (!jobId.equals(metadata.get("parentJobId")) || job.requestFingerprint().isBlank()
                    || !job.requestFingerprint().equals(metadata.get("requestFingerprint"))
                    || !dimensions.stream().sorted().toList().equals(metadata.get("requestedDimensions"))
                    || !source.canonicalRef().equals(metadata.get("sourceRef"))
                    || !parsed.contentSchemaRef().equals(metadata.get("contentSchemaRef"))) return Optional.empty();
            return readExact(actor, pointer, dimensions, artifact)
                    .filter(value -> value.content().sourceRefs().contains(source.canonicalRef()))
                    .filter(value -> owner.artifact(actor.tenantId(), actor.principalId(), source.artifactId())
                            .filter(input::equals).filter(current -> current.expiresAt().isAfter(Instant.now())).isPresent())
                    .filter(value -> owner.job(actor.tenantId(), actor.principalId(), jobId).filter(job::equals).isPresent());
        } catch (RuntimeException invalidOrUnavailable) {
            return Optional.empty();
        }
    }

    /** Missing, stale, unverifiable, malformed and denied results provide no typed readback. */
    public Optional<SourceGroundedCrossModalResultValidator.ValidatedArtifact> read(
            AuthenticatedPrincipal actor, Map<?, ?> ownerPointer, Set<String> requestedDimensions) {
        return readExact(actor, ownerPointer, requestedDimensions, null);
    }

    Optional<SourceGroundedCrossModalResultValidator.ValidatedArtifact> readExact(
            AuthenticatedPrincipal actor, Map<?, ?> ownerPointer, Set<String> requestedDimensions,
            MediaArtifact expected) {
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
            if (expected != null && !expected.equals(artifact)) return Optional.empty();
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
            Map<String, Object> document = decode(content.array());
            return Optional.of(SourceGroundedCrossModalResultValidator.validate(
                    pointer, document, dimensions));
        } catch (IOException | RuntimeException invalidOrUnavailable) {
            return Optional.empty();
        }
    }

    static Map<String, Object> decode(byte[] bytes) {
        return JSON.readValue(bytes, new TypeReference<>() { });
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
