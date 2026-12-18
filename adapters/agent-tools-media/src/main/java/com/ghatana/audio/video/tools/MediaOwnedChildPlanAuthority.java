package com.ghatana.audio.video.tools;

import com.ghatana.audio.video.multimodal.grpc.MediaCanonicalOperationExecutor;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisRequest;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalOperationBinding;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.ChildOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Host-owned cross-modal plan for the selected source. Every use rechecks the Media rights authority. */
public final class MediaOwnedChildPlanAuthority implements MediaToolMultimodalBridge.ChildPlanAuthority {
    /** Trusted host configuration, never populated from tool arguments. */
    public record Child(String key, JobType type, String providerId, String providerVersion,
                        Map<String, Object> parameters) {
        public Child {
            if (key == null || key.isBlank() || providerId == null || providerId.isBlank()
                    || providerVersion == null || providerVersion.isBlank()
                    || !Set.of(JobType.SPEECH_TO_TEXT, JobType.VISION).contains(type)) {
                throw new IllegalArgumentException("invalid host child plan");
            }
            parameters = immutableMap(parameters == null ? Map.of() : parameters);
        }
    }

    /** The exact approved analysis contract and provider pins selected by the host. */
    public record Plan(CanonicalAnalysisRequest analysis, String parentProviderId, String parentProviderVersion,
                       List<Child> children, Map<String, Set<JobType>> dimensionModalities) {
        public Plan {
            Objects.requireNonNull(analysis, "analysis");
            if (!analysis.hasCriteria() || parentProviderId == null || parentProviderId.isBlank()
                    || parentProviderVersion == null || parentProviderVersion.isBlank()) {
                throw new IllegalArgumentException("invalid host analysis plan");
            }
            children = List.copyOf(children);
            if (children.size() != 2 || !children.stream().map(Child::type).collect(
                    java.util.stream.Collectors.toSet()).equals(Set.of(JobType.SPEECH_TO_TEXT, JobType.VISION))
                    || children.get(0).key().equals(children.get(1).key())) {
                throw new IllegalArgumentException("host plan requires distinct speech and vision children");
            }
            var dimensions = new LinkedHashMap<String, Set<JobType>>();
            dimensionModalities.forEach((dimension, modalities) -> {
                var selected = Set.copyOf(modalities);
                if (dimension == null || dimension.isBlank() || selected.isEmpty()
                        || !Set.of(JobType.SPEECH_TO_TEXT, JobType.VISION).containsAll(selected)) {
                    throw new IllegalArgumentException("invalid host dimension binding");
                }
                dimensions.put(dimension, selected);
            });
            dimensionModalities = Map.copyOf(dimensions);
            var requested = Set.copyOf(analysis.getDimensionsList());
            var modalities = dimensionModalities.values().stream().flatMap(Set::stream)
                    .collect(java.util.stream.Collectors.toSet());
            if (requested.size() != analysis.getDimensionsCount() || !requested.equals(dimensionModalities.keySet())
                    || !modalities.equals(Set.of(JobType.SPEECH_TO_TEXT, JobType.VISION))) {
                throw new IllegalArgumentException("host plan requires exact dimensions covering speech and vision");
            }
        }
    }

    private final MediaProcessingRuntimePort runtime;
    private final Plan plan;
    private final Clock clock;

    public MediaOwnedChildPlanAuthority(MediaProcessingRuntimePort runtime, Plan plan) {
        this(runtime, plan, Clock.systemUTC());
    }

    MediaOwnedChildPlanAuthority(MediaProcessingRuntimePort runtime, Plan plan, Clock clock) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.plan = Objects.requireNonNull(plan, "plan");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public Optional<MultimodalOperationSpec.ProviderBinding> parentProvider() {
        return Optional.of(new MultimodalOperationSpec.ProviderBinding(
                plan.parentProviderId(), plan.parentProviderVersion()));
    }

    @Override
    public Optional<List<ChildOperationSpec>> resolve(AuthenticatedPrincipal actor, MediaArtifact source,
                                                      CanonicalOperationBinding binding) {
        try {
            if (actor == null || source == null || binding == null || !binding.hasAnalysisRequest()
                    || !plan.analysis().equals(binding.getAnalysisRequest())
                    || !plan.analysis().getCriteria().getPurposeRef().equals(binding.getPurpose())
                    || !source.artifactId().equals(binding.getSourceArtifactId())
                    || !source.versionId().equals(binding.getSourceVersionId())
                    || !actor.tenantId().equals(source.tenantId())
                    || !actor.principalId().equals(source.principalId())
                    || !source.expiresAt().isAfter(clock.instant())) return Optional.empty();
            var live = runtime.artifact(actor.tenantId(), actor.principalId(),
                    com.ghatana.media.runtime.MediaArtifactVersionReference.from(source)).orElse(null);
            if (live == null || !live.versionId().equals(source.versionId()) || !live.sha256().equals(source.sha256())
                    || !live.expiresAt().isAfter(clock.instant())) return Optional.empty();
            String purpose = binding.getPurpose();
            if (!allowed(actor, live, JobType.MULTIMODAL, purpose, plan.parentProviderId(), plan.parentProviderVersion())) {
                return Optional.empty();
            }
            List<ChildOperationSpec> children = new ArrayList<>();
            for (Child child : plan.children()) {
                if (!allowed(actor, live, child.type(), purpose, child.providerId(), child.providerVersion())) {
                    return Optional.empty();
                }
                children.add(new ChildOperationSpec(child.key(), child.type(), live.artifactId(), live.version().value(),
                        live.sha256(), child.providerId(), child.providerVersion(), child.parameters()));
            }
            return Optional.of(List.copyOf(children));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    @Override
    public boolean current(AuthenticatedPrincipal actor, MediaArtifact source,
                           CanonicalOperationBinding binding, ProcessingJob job) {
        try {
            if (job == null || job.jobType() != JobType.MULTIMODAL || job.status() != JobStatus.COMPLETED
                    || !actor.tenantId().equals(job.tenantId()) || !actor.principalId().equals(job.principalId())
                    || !binding.getRequestId().equals(job.requestId()) || !source.artifactId().equals(job.artifactId())
                    || !source.version().value().equals(job.expectedArtifactVersion())
                    || !plan.parentProviderId().equals(job.providerId())
                    || !binding.getOperationRef().equals(job.canonicalTargetOperationRef())
                    || !Long.valueOf(binding.getOperationVersion()).equals(job.canonicalTargetOperationVersion())) return false;
            var children = resolve(actor, source, binding).orElseThrow();
            var request = new MediaCanonicalOperationExecutor(runtime).prepareExistingCrossModal(
                    binding, actor, children, parentProvider());
            var snapshot = runtime.multimodalSnapshot(actor.tenantId(), actor.principalId(), job.jobId()).orElseThrow();
            return snapshot.operationSpec().equals(MultimodalOperationSpec.from(request));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean allowed(AuthenticatedPrincipal actor, MediaArtifact source, JobType type, String purpose,
                            String provider, String version) {
        var decision = runtime.resolveSourceAuthorization(actor.tenantId(), actor.principalId(), source.artifactId(),
                source.version(), type, purpose, actor);
        var e = decision == null ? null : decision.evidence();
        return decision != null && decision.status() == MediaSourceAuthorizationContracts.Status.ALLOWED && e != null
                && e.currentAt(clock) && actor.tenantId().equals(e.tenantId())
                && actor.principalId().equals(e.principalId()) && source.artifactId().equals(e.artifactId())
                && source.versionId().equals(e.sourceVersionId()) && source.version().equals(e.sourceVersion())
                && source.sha256().equals(e.sourceSha256()) && type.name().equals(e.operation())
                && purpose.equalsIgnoreCase(e.purpose()) && provider.equals(e.providerId()) && version.equals(e.providerVersion())
                && e.useMode() == MediaSourceAuthorizationContracts.UseMode.PROCESSING
                && e.processingBoundary() == ProcessingBoundary.LOCAL && "local".equals(e.processingRegion())
                && e.providerRetention() == ProviderDataRetention.NONE;
    }

    private static Map<String, Object> immutableMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            if (!(key instanceof String name)) throw new IllegalArgumentException("invalid plan parameter key");
            copy.put(name, immutableValue(value));
        });
        return Map.copyOf(copy);
    }

    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?> map) return immutableMap(map);
        if (value instanceof List<?> list) return list.stream().map(MediaOwnedChildPlanAuthority::immutableValue).toList();
        if (value instanceof String || value instanceof Boolean || value instanceof Number) return value;
        throw new IllegalArgumentException("invalid plan parameter value");
    }
}
