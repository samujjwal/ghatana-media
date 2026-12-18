package com.ghatana.multimodal.engine;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaProductionAdmissionBinding.ProviderQualification;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext.MonotonicDeadline;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ResultContent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Publishes only owner-resolved PXD-239 content through the authenticated Media upload port.
 * No analysis method, principal, claim or evidence is inferred from child status. The returned
 * terminal manifest is usable only after readback. The runtime still owns fenced job completion.
 */
public final class SourceGroundedCrossModalResultPublisher {
    static final String OPERATION = "media.operation.capability.media-multimodal-analyze-cross-modal";

    /** The host must resolve the exact method, profile, evidence, rights and live attempt fence. */
    public interface Authority {
        Optional<Resolved> resolve(ProcessingContext context, ProviderAttemptContext attempt,
                                   List<ProcessingJob> children, int byteLimit);
        boolean current(ProcessingContext context, ProviderAttemptContext attempt,
                        AuthenticatedPrincipal actor, ResultContent content);

        /**
         * Resolve the exact admitted profile's claim vocabulary, dimension modalities, child
         * source/clock lineage and evidence selectors. An unavailable decision cannot publish.
         * The host must revalidate these bindings against its current protected authorities.
         */
        default Optional<SourceGroundedCrossModalResultMapper.Grounding> resolveGrounding(
                ProcessingContext context, ProviderAttemptContext attempt, List<ProcessingJob> children,
                AuthenticatedPrincipal actor) {
            return Optional.empty();
        }

        /**
         * Resolve current independently established qualification for this exact operation.
         * Implementations must verify the selected method, profile, configuration, source,
         * provider and child configuration against their protected authority. The default
         * leaves publication-only authorities unable to admit new work.
         */
        default Optional<Admission> resolveAdmission(ProcessingJobRequest request, MediaArtifact source,
                String providerId, String providerVersion, AuthenticatedPrincipal actor) {
            return Optional.empty();
        }

        /** Deployment authority readiness for production-like runtimes. */
        default boolean productionEligible() { return false; }

        /** Independently observed capability profile for this exact provider revision. */
        default List<com.ghatana.media.runtime.MediaModalityContracts.CapabilityProfile> capabilityProfiles() {
            return List.of();
        }
    }

    /**
     * An owner-resolved, time-bounded qualification for one exact immutable operation.
     * The spec includes the method, profile, configuration digest, dimensions and child
     * selections. A qualification reference must identify independently measured evidence.
     */
    public record Admission(String tenantId, String principalId, String requestId,
            String providerId, String providerVersion, MultimodalOperationSpec spec,
            ProviderQualification qualification, String policyDecisionRef,
            Instant validFrom, Instant validUntil) {
        public Admission {
            Objects.requireNonNull(tenantId);
            Objects.requireNonNull(principalId);
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(providerId);
            Objects.requireNonNull(providerVersion);
            Objects.requireNonNull(spec);
            Objects.requireNonNull(qualification);
            Objects.requireNonNull(policyDecisionRef);
            Objects.requireNonNull(validFrom);
            Objects.requireNonNull(validUntil);
            if (policyDecisionRef.isBlank() || !validUntil.isAfter(validFrom)) {
                throw new IllegalArgumentException("invalid multimodal qualification decision");
            }
        }
    }

    /** Raw schema bytes from the analysis owner, never a synthesized projection of child maps. */
    public record Resolved(AuthenticatedPrincipal actor, byte[] json) {
        public Resolved {
            Objects.requireNonNull(actor);
            json = json.clone();
        }
        @Override public byte[] json() { return json.clone(); }
    }

    private final MediaProcessingRuntimePort owner;
    private final Authority authority;
    private final int byteLimit;
    private final int chunkSize;
    private final Duration retention;
    private final SourceGroundedCrossModalResultReader reader;

    public SourceGroundedCrossModalResultPublisher(MediaProcessingRuntimePort owner, Authority authority,
                                                    int byteLimit, int chunkSize, Duration retention) {
        this.owner = Objects.requireNonNull(owner);
        this.authority = Objects.requireNonNull(authority);
        if (chunkSize < 1) throw new IllegalArgumentException("chunk size must be positive");
        this.byteLimit = byteLimit;
        this.chunkSize = chunkSize;
        this.retention = Objects.requireNonNull(retention);
        this.reader = new SourceGroundedCrossModalResultReader(owner, byteLimit);
    }

    /** Resolve and independently check the exact current qualification before any effect. */
    public boolean admits(ProcessingJobRequest request, MediaArtifact source, String providerId,
            String providerVersion, AuthenticatedPrincipal actor, Instant now) {
        try {
            if (request == null || source == null || actor == null || now == null
                    || !actor.tenantId().equals(request.tenantId())
                    || !actor.principalId().equals(request.principalId())
                    || !source.tenantId().equals(request.tenantId())
                    || !source.principalId().equals(request.principalId())
                    || !source.expiresAt().isAfter(now)
                    || !OPERATION.equals(request.canonicalTargetOperationRef())
                    || !Long.valueOf(1).equals(request.canonicalTargetOperationVersion())) return false;
            var spec = MultimodalOperationSpec.from(request);
            if (spec == null || !spec.matchesRequest(request, source) || spec.sourceClock() == null
                    || spec.sourceClock().clockId().isBlank() || spec.sourceClock().durationTicks() <= 0
                    || spec.children().stream().anyMatch(child -> child.providerHint().isBlank()
                            || child.providerVersion().isBlank())
                    || !validAnalysisRequest(spec.plan().get("analysisRequest"))) return false;
            // Reject an inconsistent source clock before any child job is submitted.
            SourceGroundedCrossModalResultMapper.requireSourceClock(source, spec.sourceClock());
            var admission = authority.resolveAdmission(request, source, providerId, providerVersion, actor).orElse(null);
            return admission != null && actor.tenantId().equals(admission.tenantId())
                    && actor.principalId().equals(admission.principalId())
                    && request.requestId().equals(admission.requestId())
                    && providerId.equals(admission.providerId()) && providerVersion.equals(admission.providerVersion())
                    && spec.equals(admission.spec()) && admission.qualification().qualified()
                    && providerId.equals(admission.qualification().providerId())
                    && !now.isBefore(admission.validFrom()) && now.isBefore(admission.validUntil());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean validAnalysisRequest(Object value) {
        if (!(value instanceof Map<?, ?> analysis)
                || !(analysis.get("dimensions") instanceof List<?> dimensions)
                || dimensions.size() < 2 || dimensions.size() > 32
                || !(analysis.get("criteria") instanceof Map<?, ?> criteria)
                || !(criteria.get("subjectRefs") instanceof List<?> subjects)
                || subjects.isEmpty() || subjects.size() > 16
                || !(criteria.get("configurationDigest") instanceof String digest)
                || !digest.matches("sha256:[a-f0-9]{64}")
                || !boundedReference(criteria.get("analysisMethodRef"), 256)
                || !boundedReference(criteria.get("profileRef"), 384)
                || !boundedReference(criteria.get("purposeRef"), 256)) return false;
        var uniqueDimensions = new java.util.HashSet<String>();
        for (Object dimension : dimensions) {
            if (!(dimension instanceof String ref) || ref.length() > 128
                    || !ref.matches("[A-Za-z0-9][A-Za-z0-9._:-]*")) return false;
            uniqueDimensions.add(ref);
        }
        var uniqueSubjects = new java.util.HashSet<String>();
        for (Object subject : subjects) {
            if (!boundedReference(subject, 384) || !uniqueSubjects.add((String) subject)) return false;
        }
        return uniqueDimensions.size() >= 2;
    }

    private static boolean boundedReference(Object value, int limit) {
        return value instanceof String ref && !ref.isBlank() && ref.length() <= limit
                && ref.chars().noneMatch(Character::isISOControl);
    }

    /** The runtime's source decision must bind this exact parent and clock. */
    private static boolean currentSourceClock(ProcessingContext context, MultimodalOperationSpec spec) {
        var evidence = context.sourceAuthorization();
        var source = context.artifact();
        var request = context.request();
        return evidence != null && evidence.currentAt(java.time.Clock.systemUTC())
                && evidence.tenantId().equals(source.tenantId())
                && evidence.principalId().equals(source.principalId())
                && evidence.artifactId().equals(source.artifactId())
                && evidence.sourceVersionId().equals(source.versionId())
                && evidence.sourceVersion().equals(source.version())
                && evidence.sourceSha256().equals(source.sha256())
                && evidence.operation().equalsIgnoreCase(request.jobType().name())
                && evidence.providerId().equals(MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID)
                && evidence.providerVersion().equals("multimodal-delegating-v1")
                && evidence.sourceClockEvidenceRef().equals(spec.sourceClock().evidenceRef());
    }

    public boolean productionEligible() {
        try { return authority.productionEligible() && !authority.capabilityProfiles().isEmpty(); }
        catch (RuntimeException unavailable) { return false; }
    }

    public List<com.ghatana.media.runtime.MediaModalityContracts.CapabilityProfile> capabilityProfiles() {
        try { return List.copyOf(authority.capabilityProfiles()); }
        catch (RuntimeException unavailable) { return List.of(); }
    }

    /**
     * Read the exact persisted source versions and clock bindings before submitting any child.
     * This preflight grants no rights. Each child still uses the runtime's independently
     * authorized submission path and the publication fence rechecks the bindings.
     */
    public boolean canDispatch(ProcessingContext context, ProviderAttemptContext attempt) {
        try {
            if (context == null || attempt == null || context.cancellation().cancelled()
                    || context.deadlineBudget().expired() || context.childDispatcher() == null) return false;
            var request = context.request();
            var source = context.artifact();
            var spec = MultimodalOperationSpec.from(request);
            var actor = context.childDispatcher().authenticatedPrincipal().orElse(null);
            if (actor == null || !currentSourceClock(context, spec)
                    || !admits(request, source, MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID,
                            com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider.PROVIDER_VERSION,
                            actor, Instant.now())
                    || owner.job(source.tenantId(), source.principalId(), attempt.jobId())
                            .filter(job -> currentParent(job, attempt, source)).isEmpty()
                    || owner.artifact(source.tenantId(), source.principalId(), MediaArtifactVersionReference.from(source))
                            .filter(source::equals).filter(a -> a.expiresAt().isAfter(Instant.now())).isEmpty()) return false;
            currentChildSources(spec, source);
            return !context.cancellation().cancelled() && !context.deadlineBudget().expired();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Empty means no provable terminal result. Never retry ambiguous effects under a new key. */
    public Optional<Map<String, Object>> publish(ProcessingContext context, ProviderAttemptContext attempt,
                                                  List<ProcessingJob> children, MonotonicDeadline deadline) {
        try {
            var request = context.request();
            var source = context.artifact();
            var spec = MultimodalOperationSpec.from(request);
            if (attempt == null || !attempt.tenantId().equals(request.tenantId())
                    || !attempt.requestId().equals(request.requestId())
                    || !OPERATION.equals(spec.operationRef()) || !OPERATION.equals(request.canonicalTargetOperationRef())
                    || !Long.valueOf(1).equals(request.canonicalTargetOperationVersion())
                    || !source.tenantId().equals(request.tenantId()) || !source.principalId().equals(request.principalId())
                    || !spec.matchesRequest(request, source)
                    || !source.version().value().equals(request.expectedArtifactVersion())
                    || spec.sourceClock() == null
                    || spec.sourceClock().clockId().isBlank() || spec.sourceClock().durationTicks() <= 0
                    || !currentSourceClock(context, spec)
                    || deadline.expired() || context.cancellation().cancelled()) return Optional.empty();
            children = List.copyOf(children);
            if (children.size() != spec.children().size()) return Optional.empty();
            for (int i = 0; i < children.size(); i++) {
                var job = children.get(i);
                var expected = spec.children().get(i);
                if (job.status() != JobStatus.COMPLETED || job.jobType() != expected.jobType()
                        || !job.tenantId().equals(request.tenantId()) || !job.principalId().equals(request.principalId())
                        || !job.artifactId().equals(expected.artifactId())
                        || !job.expectedArtifactVersion().equals(expected.artifactVersion())
                        || !expected.providerHint().isBlank() && !expected.providerHint().equals(job.providerId())
                        || !job.requestFingerprint().matches("sha256:[0-9a-f]{64}")
                        || !job.requestId().equals(MultimodalOperationSpec.childRequestId(
                                request.requestId(), expected.childKey()))) return Optional.empty();
            }
            if (!currentChildren(request.tenantId(), request.principalId(), children)) return Optional.empty();
            if (!(spec.plan().get("analysisRequest") instanceof Map<?, ?> analysis)
                    || !(analysis.get("dimensions") instanceof List<?> requested)
                    || requested.isEmpty() || requested.size() > 32
                    || !(analysis.get("criteria") instanceof Map<?, ?> criteria)
                    || !(criteria.get("subjectRefs") instanceof List<?> subjects) || subjects.isEmpty()
                    || !(criteria.get("analysisMethodRef") instanceof String method) || method.isBlank()
                    || !(criteria.get("profileRef") instanceof String profile) || profile.isBlank()
                    || !(criteria.get("purposeRef") instanceof String purpose) || purpose.isBlank()
                    || !(criteria.get("configurationDigest") instanceof String config)
                    || !config.matches("sha256:[a-f0-9]{64}")) return Optional.empty();
            // Claim keys are a set. The immutable spec digest separately preserves request order and duplicates.
            Set<String> dimensions = new LinkedHashSet<>();
            for (Object dimension : requested) dimensions.add((String) dimension);
            var parent = owner.job(source.tenantId(), source.principalId(), attempt.jobId())
                    .filter(job -> currentParent(job, attempt, source)).orElse(null);
            if (parent == null
                    || owner.artifact(source.tenantId(), source.principalId(), MediaArtifactVersionReference.from(source))
                    .filter(source::equals).filter(a -> a.expiresAt().isAfter(Instant.now())).isEmpty()
                    || deadline.expired() || context.cancellation().cancelled()) return Optional.empty();
            var resolved = authority.resolve(context, attempt, children, byteLimit).orElseThrow();
            if (!admits(request, source, com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID,
                    "multimodal-delegating-v1", resolved.actor(), Instant.now())) return Optional.empty();
            if (resolved.json.length == 0 || resolved.json.length > byteLimit) return Optional.empty();
            byte[] bytes = resolved.json();
            ResultContent content = SourceGroundedCrossModalResultValidator.validateContent(
                    SourceGroundedCrossModalResultReader.decode(bytes), dimensions);
            String sourceRef = MediaArtifactVersionReference.from(source).canonicalRef();
            if (!content.sourceRefs().contains(sourceRef)) return Optional.empty();
            var actor = resolved.actor();
            if (context.childDispatcher() == null
                    || context.childDispatcher().authenticatedPrincipal().filter(actor::equals).isEmpty()
                    || !actor.tenantId().equals(source.tenantId()) || !actor.principalId().equals(source.principalId())) {
                return Optional.empty();
            }
            var childSources = currentChildSources(spec, source);
            var grounding = authority.resolveGrounding(context, attempt, children, actor).orElseThrow();
            var mapped = SourceGroundedCrossModalResultValidator.validateContent(
                    SourceGroundedCrossModalResultMapper.map(spec, source, childSources, children, grounding), dimensions);
            if (!content.equals(mapped)) return Optional.empty();
            var boundChildren = children;
            Runnable check = () -> {
                if (deadline.expired() || context.cancellation().cancelled()
                        || !currentSourceClock(context, spec)
                        || !currentChildren(request.tenantId(), request.principalId(), boundChildren)
                        || !childSources.equals(currentChildSources(spec, source))
                        || authority.resolveGrounding(context, attempt, boundChildren, actor).filter(grounding::equals).isEmpty()
                        || !authority.current(context, attempt, actor, content)
                        || owner.job(actor.tenantId(), actor.principalId(), attempt.jobId())
                        .filter(job -> currentParent(job, attempt, source))
                        .filter(job -> parent.requestFingerprint().equals(job.requestFingerprint())).isEmpty()
                        || owner.artifact(actor.tenantId(), actor.principalId(), MediaArtifactVersionReference.from(source))
                        .filter(source::equals).filter(a -> a.expiresAt().isAfter(Instant.now())).isEmpty()
                        || deadline.expired() || context.cancellation().cancelled()) {
                    throw new IllegalStateException("cross-modal publication authority is not current");
                }
            };
            String digest = SourceGroundedCrossModalResultReader.sha256(bytes);
            var upload = new UploadRequest(actor.tenantId(), actor.principalId(), "cross-modal-result.json",
                    "application/json", bytes.length, digest, source.classification(), retention,
                    Map.of("purpose", "multimodal-result", "sourceRef", sourceRef,
                            "requestFingerprint", parent.requestFingerprint(),
                            "attemptRequestFingerprint", attempt.requestFingerprint(), "parentJobId", attempt.jobId(),
                            "requestedDimensions", dimensions.stream().sorted().toList(),
                            "specDigest", spec.specDigest(),
                            "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF));
            String key = "mm-result:" + SourceGroundedCrossModalResultReader.sha256(
                    (attempt.jobId() + "\u0000" + attempt.requestFingerprint()).getBytes(StandardCharsets.UTF_8));
            check.run();
            var registration = context.requireChildDispatcher()
                    .beginCrossModalResult(upload, key, attempt, actor, check);
            UploadSession session = registration.session();
            String uploadId = session.uploadId();
            verifySession(session, upload, uploadId);
            while (session.status() == UploadStatus.OPEN && session.bytesReceived() < bytes.length) {
                int offset = Math.toIntExact(session.bytesReceived());
                int index = session.nextChunkIndex();
                int end = offset + Math.min(chunkSize, bytes.length - offset);
                check.run();
                session = registration.append(index, Arrays.copyOfRange(bytes, offset, end));
                verifySession(session, upload, uploadId);
                if (session.bytesReceived() != end || session.nextChunkIndex() != index + 1) return Optional.empty();
            }
            if (session.bytesReceived() != bytes.length) return Optional.empty();
            check.run();
            MediaArtifact stored = registration.complete();
            if (!digest.equals(stored.sha256()) || stored.sizeBytes() != bytes.length
                    || !upload.fileName().equals(stored.fileName()) || !upload.metadata().equals(stored.metadata())
                    || !upload.classification().equals(stored.classification())
                    || source.artifactId().equals(stored.artifactId())) return Optional.empty();
            var exact = MediaArtifactVersionReference.from(stored);
            Map<String, Object> pointer = Map.of("artifactType", SourceGroundedCrossModalResultValidator.ARTIFACT_TYPE,
                    "payload", Map.of("artifactId", exact.artifactId(), "versionId", exact.versionId(),
                            "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF,
                            "sourceRef", sourceRef, "declaredMediaType", "application/json",
                            "declaredByteLength", stored.sizeBytes()));
            check.run();
            var read = reader.readExact(actor, pointer, dimensions, stored).orElseThrow();
            if (!content.equals(read.content())) return Optional.empty();
            check.run();
            return Optional.of(Map.of("outputVersionRefs", List.of(exact.canonicalRef()), "outputs", List.of(pointer)));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** A child snapshot must still be the exact durable terminal result throughout publication. */
    private boolean currentChildren(String tenant, String principal, List<ProcessingJob> children) {
        for (var child : children) {
            if (owner.job(tenant, principal, child.jobId()).filter(child::equals).isEmpty()) return false;
        }
        return true;
    }

    /** Resolve opaque versions independently from the legacy digest-based job selectors. */
    private Map<String, MediaArtifact> currentChildSources(MultimodalOperationSpec spec, MediaArtifact source) {
        if (!(spec.plan().get("childVersionIds") instanceof Map<?, ?> versions)
                || !source.versionId().equals(spec.plan().get("sourceVersionId"))) {
            throw new IllegalArgumentException("opaque multimodal source versions are unavailable");
        }
        Map<String, MediaArtifact> resolved = new java.util.LinkedHashMap<>();
        for (var child : spec.children()) {
            if (!(versions.get(child.childKey()) instanceof String versionId)) {
                throw new IllegalArgumentException("opaque multimodal child version is unavailable");
            }
            var reference = new MediaArtifactVersionReference(child.artifactId(), versionId);
            var artifact = owner.artifact(source.tenantId(), source.principalId(), reference).orElseThrow();
            if (!source.tenantId().equals(artifact.tenantId()) || !source.principalId().equals(artifact.principalId())
                    || !child.artifactId().equals(artifact.artifactId())
                    || !artifact.versionId().equals(versions.get(child.childKey()))
                    || !child.artifactSha256().equals(artifact.sha256()) || !artifact.expiresAt().isAfter(Instant.now())) {
                throw new IllegalArgumentException("opaque multimodal child source is stale");
            }
            SourceGroundedCrossModalResultMapper.requireSourceClock(artifact, spec.sourceClock());
            resolved.put(child.childKey(), artifact);
        }
        return Map.copyOf(resolved);
    }

    private static boolean currentParent(ProcessingJob job, ProviderAttemptContext attempt, MediaArtifact source) {
        return job.status() == JobStatus.RUNNING && job.jobType() == JobType.MULTIMODAL
                && job.jobId().equals(attempt.jobId()) && job.requestId().equals(attempt.requestId())
                && job.tenantId().equals(source.tenantId()) && job.principalId().equals(source.principalId())
                && MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID.equals(job.providerId())
                && job.requestFingerprint().matches("sha256:[0-9a-f]{64}")
                && job.artifactId().equals(source.artifactId()) && job.expectedArtifactVersion().equals(source.version().value())
                && OPERATION.equals(job.canonicalTargetOperationRef()) && Long.valueOf(1).equals(job.canonicalTargetOperationVersion());
    }

    private void verifySession(UploadSession session, UploadRequest request, String uploadId) {
        if (!uploadId.equals(session.uploadId()) || !request.tenantId().equals(session.tenantId())
                || !request.principalId().equals(session.principalId()) || !request.fileName().equals(session.fileName())
                || !request.expectedSha256().equals(session.expectedSha256())
                || request.expectedSizeBytes() != session.expectedSizeBytes()
                || !request.contentType().equals(session.contentType()) || !request.metadata().equals(session.metadata())
                || !request.classification().equals(session.classification()) || !request.retention().equals(session.retention())
                || (session.status() != UploadStatus.OPEN && session.status() != UploadStatus.FINALIZING
                    && session.status() != UploadStatus.COMPLETED)
                || session.bytesReceived() > request.expectedSizeBytes()
                || session.nextChunkIndex() != (session.bytesReceived() + chunkSize - 1) / chunkSize
                || (session.bytesReceived() < request.expectedSizeBytes() && session.bytesReceived() % chunkSize != 0)
                || (session.status() == UploadStatus.OPEN && !session.expiresAt().isAfter(Instant.now()))) {
            throw new IllegalStateException("cross-modal upload binding changed");
        }
    }
}
