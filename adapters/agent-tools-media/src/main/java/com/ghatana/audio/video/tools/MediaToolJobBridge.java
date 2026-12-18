/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionFailure;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.agent.framework.tools.ToolExecutionStatus;
import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaDeploymentProfiles;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import io.activej.promise.Promise;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Maps one validated Media agent tool call to exactly one canonical Media job and the job's
 * observed outcome back to a {@link ToolExecutionResult}. Nothing is self-admitted: no
 * model, voice, licence, consent or quality claim is made here, and the governance context
 * stays the runtime's conservative default so provider admission is decided by the runtime.
 *
 * <p>Tool identity is bound to an authenticated Media principal. In development profiles the
 * host supplies the DEV_ONLY signed identity; production-like profiles admit only a principal
 * verified by the configured OIDC identity provider ({@code AssuranceSource.OIDC_VERIFIED}), and
 * unknown profiles fail closed. The verified invoking principal is carried unchanged into job
 * submission; it is never replaced by a synthetic one.
 *
 * @doc.type class
 * @doc.purpose Tool-call to canonical Media job mapping
 * @doc.layer product
 * @doc.pattern Adapter
 */
public final class MediaToolJobBridge {

    public static final String SOURCE_VERSION_FIELD = "sourceArtifactVersion";
    public static final String IDENTITY_CONTRACT_UNAVAILABLE = "TOOLS_IDENTITY_CONTRACT_UNAVAILABLE";
    public static final String PRINCIPAL_REQUIRED = "AUTHENTICATED_PRINCIPAL_REQUIRED";
    public static final String PRINCIPAL_TENANT_MISMATCH = "PRINCIPAL_TENANT_MISMATCH";

    static final java.util.concurrent.Executor AWAIT_EXECUTOR = java.util.concurrent.Executors
            .newCachedThreadPool(task -> {
                Thread thread = new Thread(task, "media-tool-job-await");
                thread.setDaemon(true);
                return thread;
            });
    private static final long POLL_MILLIS = 200;

    /**
     * Server-owned speech-to-text profile identity. The host copies it from the admitted provider's own profile
     * at composition time; an agent can never supply or alter it, so a tool call cannot select a profile.
     */
    public record SpeechProfilePin(String profileId, String profileVersion, String configurationDigest) {
        public SpeechProfilePin {
            if (profileId == null || profileId.isBlank() || profileVersion == null || profileVersion.isBlank()
                    || configurationDigest == null || !configurationDigest.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("speech profile pin requires id, version and sha256 digest");
            }
        }
    }

    private final MediaJobSubmissionPort port;
    private final String deploymentProfile;
    private final SpeechProfilePin speechProfilePin;
    private final Duration awaitTerminal;
    private final Map<JobType, MediaGovernanceContext> governance;
    private final java.util.Set<String> supportedTtsEncodings;
    private final MediaJobSubmissionContext submissionContext;
    private final MediaToolMultimodalBridge multimodal;

    public MediaToolJobBridge(MediaJobSubmissionPort port, String deploymentProfile) {
        this(port, deploymentProfile, null, Duration.ZERO);
    }

    /**
     * @param speechProfilePin server-owned STT profile identity added to every speech-to-text job (null = none, so the
     *                         runtime's admission refuses with its typed profile reasons)
     * @param awaitTerminal    bounded wait for a terminal job state through the port's request-id lookup; zero keeps
     *                         the immediate ACCEPTED/RUNNING observation. A job still running at the deadline is
     *                         reported as OUTCOME_UNKNOWN, never as success.
     */
    public MediaToolJobBridge(MediaJobSubmissionPort port, String deploymentProfile,
            SpeechProfilePin speechProfilePin, Duration awaitTerminal) {
        this(port, deploymentProfile, speechProfilePin, awaitTerminal, Map.of());
    }

    /**
     * @param governance server-owned governance context per job type (for example the purpose a tool is defined for).
     *                   It is host configuration, never caller input, and the runtime's rights authority still has to
     *                   find a registered, current source record that allows exactly this purpose. A job type without
     *                   an entry keeps the runtime's conservative compatibility default.
     */
    public MediaToolJobBridge(MediaJobSubmissionPort port, String deploymentProfile,
            SpeechProfilePin speechProfilePin, Duration awaitTerminal,
            Map<JobType, MediaGovernanceContext> governance) {
        this(port, deploymentProfile, speechProfilePin, awaitTerminal, governance, null);
    }

    private MediaToolJobBridge(MediaJobSubmissionPort port, String deploymentProfile,
            SpeechProfilePin speechProfilePin, Duration awaitTerminal,
            Map<JobType, MediaGovernanceContext> governance, java.util.Set<String> supportedTtsEncodings) {
        this(port, deploymentProfile, speechProfilePin, awaitTerminal, governance, supportedTtsEncodings, null);
    }

    private MediaToolJobBridge(MediaJobSubmissionPort port, String deploymentProfile,
            SpeechProfilePin speechProfilePin, Duration awaitTerminal,
            Map<JobType, MediaGovernanceContext> governance, java.util.Set<String> supportedTtsEncodings,
            MediaJobSubmissionContext submissionContext) {
        this(port, deploymentProfile, speechProfilePin, awaitTerminal, governance, supportedTtsEncodings,
                submissionContext, null);
    }

    private MediaToolJobBridge(MediaJobSubmissionPort port, String deploymentProfile,
            SpeechProfilePin speechProfilePin, Duration awaitTerminal,
            Map<JobType, MediaGovernanceContext> governance, java.util.Set<String> supportedTtsEncodings,
            MediaJobSubmissionContext submissionContext, MediaToolMultimodalBridge multimodal) {
        this.supportedTtsEncodings = supportedTtsEncodings == null ? null : java.util.Set.copyOf(supportedTtsEncodings);
        this.governance = Map.copyOf(Objects.requireNonNull(governance, "governance"));
        this.port = Objects.requireNonNull(port, "port");
        this.deploymentProfile = MediaDeploymentProfiles.canonical(deploymentProfile);
        this.speechProfilePin = speechProfilePin;
        this.awaitTerminal = Objects.requireNonNull(awaitTerminal, "awaitTerminal");
        if (awaitTerminal.isNegative()) throw new IllegalArgumentException("awaitTerminal must not be negative");
        this.submissionContext = submissionContext;
        this.multimodal = multimodal;
    }

    /**
     * Returns a bridge that refuses, before any job is submitted, a text-to-speech call whose audio encoding the
     * host's admitted TTS profile cannot produce. The set is server-owned composition (for example the provider's own
     * {@code supportedEncodings()}); an agent can never extend it. A bridge without a set applies no up-front limit and
     * leaves the decision to the provider, which refuses unsupported encodings with a typed no-effect failure.
     */
    public MediaToolJobBridge withSupportedTtsEncodings(java.util.Set<String> encodings) {
        return new MediaToolJobBridge(port, deploymentProfile, speechProfilePin, awaitTerminal, governance,
                Objects.requireNonNull(encodings, "encodings"), submissionContext, multimodal);
    }

    /** Enables cross-modal dispatch only with a separately composed, owner-backed plan authority. */
    public MediaToolJobBridge withMultimodal(MediaToolMultimodalBridge bridge) {
        return new MediaToolJobBridge(port, deploymentProfile, speechProfilePin, awaitTerminal, governance,
                supportedTtsEncodings, submissionContext, Objects.requireNonNull(bridge, "bridge"));
    }

    /** Compose the fourth tool with the same canonical runtime used for submission and readback. */
    public MediaToolJobBridge withOwnedMultimodal(MediaOwnedChildPlanAuthority.Plan plan,
                                                   int maxResultBytes, Duration wait) {
        if (!(port instanceof RuntimeMediaJobSubmissionPort canonical)) {
            throw new IllegalStateException("canonical Media runtime is required for owned multimodal plans");
        }
        var runtime = canonical.runtime();
        return withMultimodal(new MediaToolMultimodalBridge(runtime,
                new MediaOwnedChildPlanAuthority(runtime, plan), maxResultBytes, wait));
    }

    /** Returns an invocation-scoped bridge carrying a host-verified user context for Shared delegation. */
    MediaToolJobBridge withSubmissionContext(MediaJobSubmissionContext context) {
        return new MediaToolJobBridge(port, deploymentProfile, speechProfilePin, awaitTerminal, governance,
                supportedTtsEncodings, Objects.requireNonNull(context, "context"), multimodal);
    }

    /** Resolve the grant's opaque version against the caller's digest without using an artifact head. */
    boolean matchesDelegatedSourceVersion(AuthenticatedPrincipal actor, String artifactId,
            String digestVersion, String grantedVersionId) {
        if (!(port instanceof RuntimeMediaJobSubmissionPort canonical) || actor == null
                || artifactId == null || digestVersion == null || grantedVersionId == null) return false;
        try {
            var ref = new com.ghatana.media.runtime.MediaArtifactVersionReference(artifactId, grantedVersionId);
            return canonical.runtime().artifact(actor.tenantId(), actor.principalId(), ref)
                    .filter(source -> actor.tenantId().equals(source.tenantId())
                            && actor.principalId().equals(source.principalId())
                            && ref.equals(com.ghatana.media.runtime.MediaArtifactVersionReference.from(source))
                            && digestVersion.equals(source.version().value())
                            && source.expiresAt().isAfter(Instant.now())).isPresent();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Resolve an opaque immutable version for a canonical cross-modal grant. */
    boolean matchesDelegatedSourceReference(AuthenticatedPrincipal actor, String artifactId, String versionId) {
        if (!(port instanceof RuntimeMediaJobSubmissionPort canonical) || actor == null
                || artifactId == null || versionId == null) return false;
        try {
            var ref = new com.ghatana.media.runtime.MediaArtifactVersionReference(artifactId, versionId);
            return canonical.runtime().artifact(actor.tenantId(), actor.principalId(), ref)
                    .filter(source -> actor.tenantId().equals(source.tenantId())
                            && actor.principalId().equals(source.principalId())
                            && ref.equals(com.ghatana.media.runtime.MediaArtifactVersionReference.from(source))
                            && source.expiresAt().isAfter(Instant.now())).isPresent();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    Promise<ToolExecutionResult> executeMultimodal(ToolExecutionEnvelope envelope,
            com.ghatana.agent.framework.tools.ToolContract contract, AuthenticatedPrincipal actor, Instant start) {
        if (multimodal == null || submissionContext == null || actor == null
                || !MediaDeploymentProfiles.isSupported(deploymentProfile)
                || (MediaDeploymentProfiles.productionLike(deploymentProfile) && !actor.idpVerified())
                || !actor.tenantId().equals(envelope.tenantId())) {
            return Promise.of(unavailable(envelope, "MULTIMODAL_NOT_ADMITTED", start));
        }
        return multimodal.execute(envelope, contract, actor, submissionContext, start);
    }

    /** True when no host limit is configured or the encoding is one the host's TTS profile can produce. */
    boolean ttsEncodingSupported(String encoding) {
        return supportedTtsEncodings == null || supportedTtsEncodings.contains(encoding);
    }

    /**
     * Server-owned parameters of a speech-to-text child of a multimodal operation, or {@code null} when no speech
     * profile is pinned (a transcription child then cannot be specified and the runtime keeps its typed refusal).
     * The profile identity comes from host configuration exactly as for a direct speech-to-text call.
     */
    java.util.Map<String, Object> speechChildParameters(String language) {
        if (speechProfilePin == null) return null;
        String tag = language == null || language.isBlank() ? "en"
                : java.util.Locale.forLanguageTag(language).getLanguage();
        Map<String, Object> parameters = new java.util.LinkedHashMap<>();
        parameters.put("profileId", speechProfilePin.profileId());
        parameters.put("profileVersion", speechProfilePin.profileVersion());
        parameters.put("profileConfigurationDigest", speechProfilePin.configurationDigest());
        parameters.put("languageIntent", Map.of("mode", "EXPLICIT", "languageTag", tag.isEmpty() ? "en" : tag));
        return Map.copyOf(parameters);
    }

    /** Deterministic job request id derived from the durable invocation id. */
    public static String requestIdFor(String invocationId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(invocationId.getBytes(StandardCharsets.UTF_8));
            return "agtool-" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** Typed validation failure for source-binding errors. */
    static ToolExecutionResult validationFailure(ToolExecutionEnvelope envelope, String code, Instant start) {
        Instant end = Instant.now();
        return ToolExecutionResult.failed(envelope.invocationId(),
                new ToolExecutionFailure(ToolExecutionFailure.Kind.VALIDATION,
                        ToolExecutionFailure.Stage.EXECUTION, code, false, end),
                envelope.invocationId(), end, Duration.between(start, end));
    }

    /** Runtime-readback adapter used by the binder to reconcile ambiguous submissions. */
    public MediaToolExecutionBinder.MediaJobReadback readback() {
        return (authenticated, tenantId, invocationId) -> {
            if (authenticated == null || !authenticated.tenantId().equals(tenantId)) return Optional.empty();
            String requestId = requestIdFor(invocationId);
            return port.findByRequestId(authenticated, requestId)
                    .filter(job -> requestId.equals(job.requestId())
                            && tenantId.equals(job.tenantId())
                            && authenticated.principalId().equals(job.principalId()))
                    .map(job -> job.status().name());
        };
    }

    /** Reconstruct only a currently authorized completed result, without submitting work. */
    public MediaToolExecutionBinder.AmbiguousInvocationReconciler reconciler() {
        return (envelope, contract, actor) -> {
            if (actor == null || !actor.tenantId().equals(envelope.tenantId())) return Optional.empty();
            if (MultimodalInferenceToolHandler.TOOL_ID.equals(envelope.toolId())) {
                return multimodal == null ? Optional.empty() : multimodal.reconcile(envelope, actor);
            }
            var job = port.findByRequestId(actor, requestIdFor(envelope.invocationId())).orElse(null);
            if (job == null || job.status() != JobStatus.COMPLETED
                    || replayRevalidator().revalidate(envelope, contract, actor).isPresent()
                    || port.findByRequestId(actor, requestIdFor(envelope.invocationId())).filter(job::equals).isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(observed(envelope, job, Instant.now()));
        };
    }

    /**
     * Read-only replay gate for locally processed, non-consent sources. The host must also
     * supply its current actor/workspace authorizer to the binder. Consent-bearing or external
     * processing needs a separate live consent check and is deliberately withheld here.
     * This method never submits a job or returns a stored result itself.
     */
    public MediaToolExecutionBinder.ReplayRevalidator replayRevalidator() {
        return new MediaToolExecutionBinder.ReplayRevalidator() {
            @Override public Optional<ToolExecutionResult> revalidate(ToolExecutionEnvelope envelope,
                    ToolContract contract, AuthenticatedPrincipal actor) {
                return checkReplay(envelope, actor, null);
            }

            @Override public Optional<ToolExecutionResult> revalidateResult(ToolExecutionEnvelope envelope,
                    ToolContract contract, AuthenticatedPrincipal actor, ToolExecutionResult result) {
                return checkReplay(envelope, actor, Objects.requireNonNull(result));
            }
        };
    }

    private Optional<ToolExecutionResult> checkReplay(ToolExecutionEnvelope envelope,
            AuthenticatedPrincipal actor, ToolExecutionResult result) {
        if (actor == null || !actor.tenantId().equals(envelope.tenantId())
                || !MediaDeploymentProfiles.isSupported(deploymentProfile)
                || (MediaDeploymentProfiles.productionLike(deploymentProfile) && !actor.idpVerified())) {
            return Optional.of(ToolExecutionResult.denied(envelope.invocationId(),
                    "MEDIA_REPLAY_NOT_AUTHORIZED", Instant.now()));
        }
        try {
            if (MultimodalInferenceToolHandler.TOOL_ID.equals(envelope.toolId())) {
                if (multimodal != null && (result == null ? multimodal.current(envelope, actor)
                        : multimodal.current(envelope, actor, result))) return Optional.empty();
                throw new IllegalArgumentException("cross-modal replay authority unavailable");
            }
            var input = envelope.input();
            JobType type;
            String source;
            switch (envelope.toolId()) {
                case SpeechToTextToolHandler.TOOL_ID -> {
                    type = JobType.SPEECH_TO_TEXT;
                    source = AgentToolInput.sourceArtifactId(AgentToolInput.source(
                            input, "audioSource", "audioBytes", 20 * 1024 * 1024, false));
                }
                case TextToSpeechToolHandler.TOOL_ID -> {
                    type = JobType.TEXT_TO_SPEECH;
                    source = AgentToolInput.requiredString(input, "sourceArtifactId", 512);
                }
                case VisionAnalysisToolHandler.TOOL_ID -> {
                    type = JobType.VISION;
                    source = AgentToolInput.sourceArtifactId(AgentToolInput.source(
                            input, "mediaSource", "imageBytes", 20 * 1024 * 1024, true));
                }
                default -> throw new IllegalArgumentException("unsupported replay operation");
            }
            String version = AgentToolInput.sourceVersion(input);
            String requestId = requestIdFor(envelope.invocationId());
            var job = port.findByRequestId(actor, requestId).filter(value ->
                    requestId.equals(value.requestId()) && actor.tenantId().equals(value.tenantId())
                            && actor.principalId().equals(value.principalId())
                            && type == value.jobType() && source.equals(value.artifactId())
                            && version.equals(value.expectedArtifactVersion())
                            && value.completedAt() != null && !value.result().isEmpty()
                            && value.requestFingerprint().matches("(?:sha256:)?[a-f0-9]{64}")
                            && value.status() == com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus.COMPLETED)
                    .orElseThrow();
            String purpose = governance.getOrDefault(type, MediaGovernanceContext.compatibilityDefault()).purpose();
            var decision = port.resolveSourceAuthorization(actor, source, new ArtifactVersion(version), type, purpose);
            var evidence = decision == null ? null : decision.evidence();
            boolean allowed = decision != null && decision.status() == MediaSourceAuthorizationContracts.Status.ALLOWED
                    && evidence != null && evidence.currentAt(java.time.Clock.systemUTC())
                    && actor.tenantId().equals(evidence.tenantId()) && actor.principalId().equals(evidence.principalId())
                    && source.equals(evidence.artifactId()) && version.equals(evidence.sourceVersion().value())
                    && !evidence.sourceVersionId().isBlank() && type.name().equals(evidence.operation())
                    && purpose.equalsIgnoreCase(evidence.purpose()) && job.providerId().equals(evidence.providerId())
                    && evidence.useMode() == MediaSourceAuthorizationContracts.UseMode.PROCESSING
                    && evidence.processingBoundary() == ProcessingBoundary.LOCAL
                    && "local".equals(evidence.processingRegion())
                    && evidence.providerRetention() == ProviderDataRetention.NONE
                    && evidence.humanConsentDisposition()
                        == MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT;
            if (allowed) return Optional.empty();
        } catch (RuntimeException unavailableOrInvalid) {
            // No source, no current authority, or no matching completed job: withhold the result.
        }
        return Optional.of(ToolExecutionResult.denied(envelope.invocationId(),
                "MEDIA_REPLAY_NOT_AUTHORIZED", Instant.now()));
    }

    Promise<ToolExecutionResult> submit(ToolExecutionEnvelope envelope, AuthenticatedPrincipal authenticated,
            JobType jobType, String artifactId, String sourceVersion, Map<String, Object> parameters,
            Instant start) {
        if (!MediaDeploymentProfiles.isSupported(deploymentProfile)) {
            return Promise.of(unavailable(envelope, IDENTITY_CONTRACT_UNAVAILABLE, start));
        }
        if (authenticated == null) {
            return Promise.of(unavailable(envelope, PRINCIPAL_REQUIRED, start));
        }
        // Production-like profiles admit only a principal that an OIDC identity provider verified at the host's
        // ingress. A synthetic, DEV-issued, shared-secret, local or unstated principal remains unavailable.
        if (MediaDeploymentProfiles.productionLike(deploymentProfile) && !authenticated.idpVerified()) {
            return Promise.of(unavailable(envelope, IDENTITY_CONTRACT_UNAVAILABLE, start));
        }
        if (!authenticated.tenantId().equals(envelope.tenantId())) {
            return Promise.of(denied(envelope, PRINCIPAL_TENANT_MISMATCH));
        }
        final ProcessingJobRequest request;
        try {
            Map<String, Object> jobParameters = new HashMap<>(parameters);
            if (jobType == JobType.SPEECH_TO_TEXT && speechProfilePin != null) {
                jobParameters.put("profileId", speechProfilePin.profileId());
                jobParameters.put("profileVersion", speechProfilePin.profileVersion());
                jobParameters.put("profileConfigurationDigest", speechProfilePin.configurationDigest());
                Object language = parameters.get("language");
                String tag = language instanceof String text && !text.isBlank()
                        ? java.util.Locale.forLanguageTag(text).getLanguage() : "en";
                jobParameters.put("languageIntent", Map.of("mode", "EXPLICIT", "languageTag", tag));
            }
            MediaGovernanceContext context = governance.get(jobType);
            request = context == null
                    ? new ProcessingJobRequest(requestIdFor(envelope.invocationId()), envelope.tenantId(),
                            authenticated.principalId(), envelope.invocationId(), artifactId, sourceVersion,
                            jobType, "", jobParameters)
                    : new ProcessingJobRequest(requestIdFor(envelope.invocationId()), envelope.tenantId(),
                            authenticated.principalId(), envelope.invocationId(), artifactId, sourceVersion,
                            jobType, "", jobParameters, context);
        } catch (IllegalArgumentException invalid) {
            return Promise.of(validationFailure(envelope, "SOURCE_VERSION_INVALID", start));
        }
        final ProcessingJob job;
        try {
            job = submissionContext == null
                    ? port.submit(request, authenticated)
                    : port.submit(request, authenticated, submissionContext);
        } catch (MediaCapabilityNotAdmittedException refusal) {
            return Promise.of(refusal(envelope, refusal, start));
        } catch (MediaJobSubmissionContext.DelegationDeniedException denied) {
            return Promise.of(ToolExecutionResult.denied(envelope.invocationId(), "MEDIA_DELEGATION_NOT_CURRENT", Instant.now()));
        } catch (RuntimeException ambiguous) {
            // Dispatch outcome is not established: stay on the error channel so the
            // binder keeps the UNKNOWN fence and reconciles via readback.
            return Promise.ofException(ambiguous);
        }
        if (job == null || !matches(request, job)) {
            return Promise.ofException(new IllegalStateException("MEDIA_JOB_IDENTITY_MISMATCH"));
        }
        if (!awaitTerminal.isZero() && !terminal(job)) {
            return Promise.ofBlocking(AWAIT_EXECUTOR, () -> {
                ProcessingJob latest = awaitTerminalState(request, job, authenticated);
                return observed(envelope, latest, start);
            });
        }
        return Promise.of(observed(envelope, job, start));
    }

    private static boolean terminal(ProcessingJob job) {
        return switch (job.status()) {
            case COMPLETED, FAILED, CANCELLED, OUTCOME_UNKNOWN -> true;
            case ACCEPTED, RUNNING -> false;
        };
    }

    /** Polls the exact request-id lookup until a terminal state or the bounded deadline; never invents a result. */
    private ProcessingJob awaitTerminalState(ProcessingJobRequest request, ProcessingJob accepted,
            AuthenticatedPrincipal authenticated)
            throws InterruptedException {
        // A legacy record without a submission fingerprint cannot bind later observations.
        if (!accepted.requestFingerprint().matches("(?:sha256:)?[a-f0-9]{64}")) return accepted;
        long deadline = System.nanoTime() + awaitTerminal.toNanos();
        ProcessingJob latest = accepted;
        while (!terminal(latest) && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS);
            Optional<ProcessingJob> found = port.findByRequestId(authenticated, request.requestId());
            if (found.isPresent() && matches(request, found.get())
                    && accepted.jobId().equals(found.get().jobId())
                    && accepted.requestFingerprint().equals(found.get().requestFingerprint())) latest = found.get();
        }
        return latest;
    }

    private static boolean matches(ProcessingJobRequest request, ProcessingJob job) {
        return request.requestId().equals(job.requestId())
                && request.tenantId().equals(job.tenantId())
                && request.principalId().equals(job.principalId())
                && request.artifactId().equals(job.artifactId())
                && request.jobType() == job.jobType()
                && request.expectedArtifactVersion().equals(job.expectedArtifactVersion())
                && Objects.equals(request.canonicalTargetOperationRef(), job.canonicalTargetOperationRef())
                && Objects.equals(request.canonicalTargetOperationVersion(), job.canonicalTargetOperationVersion());
    }

    static ToolExecutionResult observed(ToolExecutionEnvelope envelope, ProcessingJob job, Instant start) {
        Instant end = Instant.now();
        Duration took = Duration.between(start, end);
        String id = envelope.invocationId();
        return switch (job.status()) {
            case COMPLETED -> {
                Map<String, Object> output = new HashMap<>();
                output.put("jobId", job.jobId());
                output.put("requestId", job.requestId());
                output.put("jobType", job.jobType().name());
                output.put("status", job.status().name());
                output.put("sourceArtifactId", job.artifactId());
                output.put("sourceArtifactVersion", job.expectedArtifactVersion());
                output.put("providerId", job.providerId());
                output.put("result", publicResult(job.jobType(), job.result()));
                if (job.jobType() == JobType.TEXT_TO_SPEECH
                        && job.result().get("audioArtifactId") instanceof String audioId
                        && job.result().get("audioArtifactVersion") instanceof String audioVersion) {
                    // The synthesized audio is a canonical artifact version; surface its exact identity.
                    output.put("audioArtifactId", audioId);
                    output.put("audioArtifactVersion", audioVersion);
                }
                yield ToolExecutionResult.succeeded(id, Map.copyOf(output),
                        Map.of("mediaJobId", job.jobId()), id, end, took);
            }
            case ACCEPTED, RUNNING -> ToolExecutionResult.outcomeUnknown(id, job.jobId(), null, id,
                    "MEDIA_JOB_" + job.status().name(), end, took);
            case OUTCOME_UNKNOWN -> ToolExecutionResult.outcomeUnknown(id, job.jobId(), null, id,
                    "MEDIA_JOB_OUTCOME_UNKNOWN", end, took);
            case CANCELLED -> ToolExecutionResult.cancelled(id, ToolExecutionFailure.Stage.EXECUTION,
                    "MEDIA_JOB_CANCELLED", id, end, took);
            case FAILED -> ToolExecutionResult.failed(id,
                    new ToolExecutionFailure(ToolExecutionFailure.Kind.UNAVAILABLE,
                            ToolExecutionFailure.Stage.EXECUTION,
                            code(Optional.ofNullable(job.failureCode()).orElse(""), "MEDIA_JOB_FAILED"),
                            false, end),
                    id, end, took);
        };
    }

    /** Older durable successes can contain an unfiltered provider document. Apply today's
     * projection after authorization without rewriting the ledger or sending another job. */
    static ToolExecutionResult forDisclosure(String toolId, ToolExecutionResult result) {
        if (result.status() != ToolExecutionStatus.SUCCESS
                || MultimodalInferenceToolHandler.TOOL_ID.equals(toolId)) return result;
        JobType type = switch (toolId) {
            case SpeechToTextToolHandler.TOOL_ID -> JobType.SPEECH_TO_TEXT;
            case TextToSpeechToolHandler.TOOL_ID -> JobType.TEXT_TO_SPEECH;
            case VisionAnalysisToolHandler.TOOL_ID -> JobType.VISION;
            default -> null;
        };
        if (type == null || !(result.output() instanceof Map<?, ?> output)
                || !type.name().equals(output.get("jobType")) || !(output.get("result") instanceof Map<?, ?> payload)) {
            return ToolExecutionResult.denied(result.invocationId(), "MEDIA_RESULT_BINDING_INVALID", Instant.now());
        }
        var projected = new HashMap<String, Object>();
        copyStrings(output, projected, "jobId", "requestId", "jobType", "status",
                "sourceArtifactId", "sourceArtifactVersion", "providerId");
        if (type == JobType.TEXT_TO_SPEECH) {
            copyStrings(output, projected, "audioArtifactId", "audioArtifactVersion");
        }
        projected.put("result", publicResult(type, payload));
        if (projected.equals(output)) return result;
        return new ToolExecutionResult(result.invocationId(), result.status(), projected,
                result.policyDecision(), result.approvalDecision(), result.sideEffectSummary(),
                result.errorMessage(), result.correlationId(), result.completedAt(), result.executionDuration(),
                result.failure(), result.operationId(), result.attemptId());
    }

    /** Project only the fields used by the tool's media result. Provider diagnostics and
     * internal authorization/receipt documents must never cross the tool boundary. */
    private static Map<String, Object> publicResult(JobType type, Map<?, ?> result) {
        var projected = new java.util.LinkedHashMap<String, Object>();
        switch (type) {
            case SPEECH_TO_TEXT -> {
                copyStrings(result, projected, "text", "language");
                if (result.get("cues") instanceof List<?> cues) {
                    var safe = new java.util.ArrayList<Map<String, Object>>();
                    for (Object item : cues) {
                        if (!(item instanceof Map<?, ?> cue) || !(cue.get("text") instanceof String text)
                                || !(cue.get("startMillis") instanceof Number start)
                                || !(cue.get("endMillis") instanceof Number end)) continue;
                        safe.add(Map.of("text", text, "startMillis", start.longValue(), "endMillis", end.longValue()));
                    }
                    projected.put("cues", List.copyOf(safe));
                }
            }
            case TEXT_TO_SPEECH -> {
                copyStrings(result, projected, "audioArtifactRef", "audioArtifactId", "audioArtifactVersion",
                        "audioArtifactVersionId", "audioArtifactSha256", "audioContentType", "audioEncoding");
                copyNumbers(result, projected, "sampleRate", "durationMillis", "sizeBytes");
            }
            case VISION -> {
                copyNumbers(result, projected, "detectedObjectCount");
                if (result.get("detections") instanceof List<?> detections) {
                    var safe = new java.util.ArrayList<Map<String, Object>>();
                    for (Object item : detections) {
                        if (!(item instanceof Map<?, ?> detection) || !(detection.get("label") instanceof String label)
                                || !(detection.get("confidence") instanceof Number confidence)
                                || !Double.isFinite(confidence.doubleValue())) continue;
                        var entry = new java.util.LinkedHashMap<String, Object>();
                        entry.put("label", label);
                        entry.put("confidence", confidence);
                        if (detection.get("boundingBox") instanceof Map<?, ?> box) {
                            var bounds = new java.util.LinkedHashMap<String, Object>();
                            copyNumbers(box, bounds, "x", "y", "width", "height");
                            if (bounds.size() == 4) entry.put("boundingBox", Map.copyOf(bounds));
                        }
                        safe.add(Map.copyOf(entry));
                    }
                    projected.put("detections", List.copyOf(safe));
                }
            }
            default -> { }
        }
        return Map.copyOf(projected);
    }

    private static void copyStrings(Map<?, ?> from, Map<String, Object> to, String... keys) {
        for (String key : keys) if (from.get(key) instanceof String value) to.put(key, value);
    }

    private static void copyNumbers(Map<?, ?> from, Map<String, Object> to, String... keys) {
        for (String key : keys) if (from.get(key) instanceof Number value && Double.isFinite(value.doubleValue())) {
            to.put(key, value);
        }
    }

    private static ToolExecutionResult refusal(ToolExecutionEnvelope envelope,
            MediaCapabilityNotAdmittedException refusal, Instant start) {
        String code = "MEDIA_" + refusal.reason().name();
        if (refusal.reason() == MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED) {
            return ToolExecutionResult.denied(envelope.invocationId(), code, Instant.now());
        }
        return unavailable(envelope, code, start);
    }

    private static ToolExecutionResult denied(ToolExecutionEnvelope envelope, String code) {
        return ToolExecutionResult.denied(envelope.invocationId(), code, Instant.now());
    }

    private static ToolExecutionResult unavailable(ToolExecutionEnvelope envelope, String code, Instant start) {
        Instant end = Instant.now();
        return ToolExecutionResult.failed(envelope.invocationId(),
                new ToolExecutionFailure(ToolExecutionFailure.Kind.UNAVAILABLE,
                        ToolExecutionFailure.Stage.ADMISSION, code, false, end),
                envelope.invocationId(), end, Duration.between(start, end));
    }

    private static String code(String candidate, String fallback) {
        String normalized = candidate.trim().toUpperCase(java.util.Locale.ROOT);
        return normalized.matches("^[A-Z][A-Z0-9_]{0,127}$") ? normalized : fallback;
    }
}
