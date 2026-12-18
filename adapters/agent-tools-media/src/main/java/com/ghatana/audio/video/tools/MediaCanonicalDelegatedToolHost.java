package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.toolruntime.ToolExecutor;
import io.activej.promise.Promise;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiPredicate;

/**
 * Grant-scoped Tools host for canonical Media jobs, including an explicitly composed cross-modal bridge.
 * The caller supplies authenticated identity and workspace credentials at ingress. The grant only narrows
 * that authority; Media still admits each source, provider, profile and child independently.
 */
public final class MediaCanonicalDelegatedToolHost {
    /** The canonical cross-modal operation reference used as the grant operation. */
    public static final String MULTIMODAL_OPERATION = "media.operation.capability.media-multimodal-analyze-cross-modal";

    private final MediaAgentToolHost host;
    private final MediaToolJobBridge jobs;
    private final MediaDelegationGrantStore grants;
    private final Clock clock;

    public MediaCanonicalDelegatedToolHost(ToolExecutor tools, MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolJobBridge jobs, MediaDelegationGrantStore grants, Map<String, ToolContract> contracts, Clock clock) {
        this(tools, ledger, jobs, grants, contracts, clock, null, null, null);
    }

    MediaCanonicalDelegatedToolHost(ToolExecutor tools, MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolJobBridge jobs, MediaDelegationGrantStore grants, Map<String, ToolContract> contracts, Clock clock,
            MediaToolExecutionBinder.InvocationReplayAuthorizer replayAuthorizer,
            MediaToolExecutionBinder.AmbiguousInvocationReconciler reconciler,
            MediaToolExecutionBinder.ReplayRevalidator revalidator) {
        this.jobs = Objects.requireNonNull(jobs, "jobs");
        this.grants = Objects.requireNonNull(grants, "grants");
        this.clock = Objects.requireNonNull(clock, "clock");
        var binder = new MediaToolExecutionBinder(ledger, jobs.readback(), (actor, identity) -> {
            if (actor == null || !actor.tenantId().equals(identity.tenantId())) return false;
            return live(grants.findFor(identity.tenantId(), actor.principalId(), identity.callerAgentId(), identity.toolId())
                    .orElse(null), actor, identity.callerAgentId(), identity.toolId())
                    && (replayAuthorizer == null || replayAuthorizer.mayReplay(actor, identity));
        }, reconciler == null ? jobs.reconciler() : reconciler, revalidator == null ? jobs.replayRevalidator() : revalidator);
        this.host = new MediaAgentToolHost(tools, binder, jobs, contracts);
    }

    /** Captures the exact live grant before Tools policy evaluation and rechecks it at dispatch and readback. */
    public Promise<ToolExecutionResult> execute(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor,
            MediaJobSubmissionContext submission) {
        return execute(envelope, actor, submission, (request, principal) -> true);
    }

    Promise<ToolExecutionResult> execute(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor,
            MediaJobSubmissionContext submission, BiPredicate<ToolExecutionEnvelope, AuthenticatedPrincipal> ingressCurrent) {
        Objects.requireNonNull(envelope, "envelope");
        final ToolExecutionEnvelope snapshot;
        try { snapshot = MediaToolExecutionBinder.snapshotEnvelope(envelope); }
        catch (RuntimeException invalid) { return Promise.of(denied(envelope)); }
        MediaDelegationGrant grant = authorized(snapshot, actor, submission).orElse(null);
        if (grant == null) return Promise.of(denied(snapshot));
        var scoped = submission.withAuthority(() -> current(snapshot, actor, submission, grant)
                && ingressCurrent.test(snapshot, actor));
        return host.execute(snapshot, actor, scoped, (request, principal) -> current(request, principal, submission, grant)
                && ingressCurrent.test(request, principal));
    }

    private boolean current(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor,
            MediaJobSubmissionContext context, MediaDelegationGrant expected) {
        return authorized(envelope, actor, context).filter(expected::equals).isPresent();
    }

    Optional<MediaDelegationGrant> authorized(ToolExecutionEnvelope envelope, AuthenticatedPrincipal actor,
            MediaJobSubmissionContext context) {
        try {
            if (actor == null || context == null || !actor.tenantId().equals(envelope.tenantId())) return Optional.empty();
            var grant = grants.findFor(actor.tenantId(), actor.principalId(), envelope.callerAgentId(), envelope.toolId())
                    .orElse(null);
            if (!live(grant, actor, envelope.callerAgentId(), envelope.toolId())
                    || !context.workspaceId().equals(grant.workspaceId())) return Optional.empty();
            String operation;
            String source;
            String version;
            boolean opaque = false;
            var input = envelope.input();
            switch (envelope.toolId()) {
                case AudioVideoToolHandlerFactory.TOOL_ID_STT -> {
                    operation = MediaLauncherDelegate.Operation.SPEECH_TRANSCRIBE.lane();
                    source = AgentToolInput.sourceArtifactId(AgentToolInput.source(input, "audioSource", "audioBytes", 20 * 1024 * 1024, false));
                    version = AgentToolInput.sourceVersion(input);
                }
                case AudioVideoToolHandlerFactory.TOOL_ID_TTS -> {
                    operation = MediaLauncherDelegate.Operation.SPEECH_SYNTHESIZE.lane();
                    source = AgentToolInput.requiredString(input, "sourceArtifactId", 512);
                    version = AgentToolInput.sourceVersion(input);
                }
                case AudioVideoToolHandlerFactory.TOOL_ID_VISION -> {
                    operation = MediaLauncherDelegate.Operation.VISION_ANALYZE.lane();
                    source = AgentToolInput.sourceArtifactId(AgentToolInput.source(input, "mediaSource", "imageBytes", 20 * 1024 * 1024, true));
                    version = AgentToolInput.sourceVersion(input);
                }
                case AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL -> {
                    operation = MULTIMODAL_OPERATION;
                    var binding = MultimodalCanonicalRequestAdapter.map(envelope, input).binding();
                    source = binding.getSourceArtifactId();
                    version = binding.getSourceVersionId();
                    opaque = true;
                }
                default -> { return Optional.empty(); }
            }
            String grantedVersion = grant.sourceArtifactVersionIds().get(source);
            if (!grant.operations().contains(operation) || !grant.sourceArtifactIds().contains(source)
                    || grantedVersion == null || (opaque && !version.equals(grantedVersion))) return Optional.empty();
            boolean sourceCurrent = opaque ? jobs.matchesDelegatedSourceReference(actor, source, grantedVersion)
                    : jobs.matchesDelegatedSourceVersion(actor, source, version, grantedVersion);
            return sourceCurrent ? Optional.of(grant) : Optional.empty();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private boolean live(MediaDelegationGrant grant, AuthenticatedPrincipal actor, String agent, String tool) {
        if (grant == null || actor == null || !actor.tenantId().equals(grant.tenantId())
                || !actor.principalId().equals(grant.principalId()) || !Objects.equals(agent, grant.agentId())
                || !Objects.equals(tool, grant.toolId()) || grant.isRevoked()) return false;
        Instant now = clock.instant();
        return !now.isBefore(grant.issuedAt()) && now.isBefore(grant.expiresAt());
    }

    private static ToolExecutionResult denied(ToolExecutionEnvelope envelope) {
        return ToolExecutionResult.denied(envelope.invocationId(), "MEDIA_DELEGATION_NOT_CURRENT", Instant.now());
    }
}
