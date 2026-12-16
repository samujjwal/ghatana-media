package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultReader;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Projects an already completed, owner-readable cross-modal job to the PXD-239
 * tool result. This does not authorize submission or establish a live grant.
 */
final class MultimodalToolResultMapper {
    private static final String OPERATION =
            "media.operation.capability.media-multimodal-analyze-cross-modal";
    private final MediaProcessingRuntimePort owner;
    private final SourceGroundedCrossModalResultReader reader;
    private final MultimodalArtifactResolver resolver;

    MultimodalToolResultMapper(MediaProcessingRuntimePort owner, int maxResultBytes) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.reader = new SourceGroundedCrossModalResultReader(owner, maxResultBytes);
        this.resolver = new MultimodalArtifactResolver(owner);
    }

    Optional<Map<String, Object>> completed(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor,
            String jobId, String requestFingerprint, MediaArtifactVersionReference source, Set<String> dimensions) {
        Objects.requireNonNull(envelope, "envelope");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(dimensions, "dimensions");
        if (!MultimodalInferenceToolHandler.TOOL_ID.equals(envelope.toolId())
                || !envelope.tenantId().equals(actor.tenantId()) || requestFingerprint == null
                || !requestFingerprint.matches("sha256:[a-f0-9]{64}")) return Optional.empty();
        try {
            var mapped = MultimodalCanonicalRequestAdapter.map(envelope, envelope.input());
            var binding = mapped.binding();
            if (!source.artifactId().equals(binding.getSourceArtifactId())
                    || !source.versionId().equals(binding.getSourceVersionId())
                    || !dimensions.equals(Set.copyOf(binding.getAnalysisRequest().getDimensionsList()))
                    || resolver.resolve(actor, mapped).isEmpty()) {
                return Optional.empty();
            }
            var job = owner.job(actor.tenantId(), actor.principalId(), jobId).orElseThrow();
            String requestId = MediaToolJobBridge.requestIdFor(envelope.invocationId());
            if (!jobId.equals(job.jobId()) || !actor.tenantId().equals(job.tenantId())
                    || !actor.principalId().equals(job.principalId()) || !requestId.equals(job.requestId())
                    || !requestFingerprint.equals(fingerprintRef(job.requestFingerprint())) || job.status() != JobStatus.COMPLETED
                    || job.jobType() != JobType.MULTIMODAL || !source.artifactId().equals(job.artifactId())
                    || !OPERATION.equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(1).equals(job.canonicalTargetOperationVersion())
                    || job.completedAt() == null) return Optional.empty();
            var validated = reader.readCompleted(actor, jobId, source, dimensions).orElseThrow();
            if (!owner.job(actor.tenantId(), actor.principalId(), jobId).filter(job::equals).isPresent()) {
                return Optional.empty();
            }
            var pointer = validated.pointer();
            var output = Map.of("artifactType", SourceGroundedCrossModalResultValidator.ARTIFACT_TYPE,
                    "payload", Map.of("artifactId", pointer.artifactId(), "versionId", pointer.versionId(),
                            "contentSchemaRef", pointer.contentSchemaRef()));
            String observedAt = job.completedAt().toString();
            var provenance = Map.of("operationRef", OPERATION, "observedAt", observedAt,
                    "sourceRefs", validated.content().sourceRefs());
            var result = Map.of("outcome", "SUCCEEDED", "observedAt", observedAt, "outputs", List.of(output),
                    "provenance", provenance, "implementationState", "UNKNOWN",
                    "qualificationState", "NOT_EVALUATED", "runtimeAvailability", "UNKNOWN");
            return Optional.of(Map.of("contractId", "media.agent-tool-contract.multimodal-inference.v1",
                    "toolId", envelope.toolId(), "outcome", "SUCCEEDED", "operationRef", OPERATION,
                    "operationId", jobId, "requestId", requestId, "requestFingerprint", requestFingerprint,
                    "completedAt", observedAt, "canonicalResult", result));
        } catch (RuntimeException unavailableOrInvalid) {
            return Optional.empty();
        }
    }

    private static String fingerprintRef(String value) {
        return value.matches("[a-f0-9]{64}") ? "sha256:" + value : value;
    }
}
