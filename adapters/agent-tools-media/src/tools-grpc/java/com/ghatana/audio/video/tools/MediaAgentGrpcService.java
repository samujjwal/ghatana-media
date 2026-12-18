package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionResult;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentityPort;
import com.ghatana.toolruntime.ToolExecutor;
import com.ghatana.toolruntime.grpc.GrpcServerAuthorization;
import com.ghatana.toolruntime.grpc.GrpcToolServerInterceptor;
import com.ghatana.toolruntime.grpc.GrpcToolServiceBridge;
import com.ghatana.toolruntime.grpc.GrpcToolTransportPolicy;
import com.ghatana.toolruntime.grpc.GrpcTransportFailure;
import io.activej.promise.Promise;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import tools.jackson.databind.ObjectMapper;

/** Optional mount on the authenticated Tools server, with no listener or separate tool runtime. */
public final class MediaAgentGrpcService {
    private MediaAgentGrpcService() {}

    @FunctionalInterface
    private interface CurrentDelegation {
        boolean test(ToolExecutionEnvelope envelope, AuthenticatedPrincipal principal, MediaJobSubmissionContext context);
    }

    @FunctionalInterface
    private interface Host {
        Promise<ToolExecutionResult> execute(ToolExecutionEnvelope envelope, AuthenticatedPrincipal principal,
                MediaJobSubmissionContext context, CurrentDelegation currentDelegation);
    }

    /** The host resolves its current workspace and user credential from the exact verified decision.
     * No tool arguments, inbound workspace header or unverified principal can populate this context. */
    @FunctionalInterface
    public interface SubmissionAuthority {
        Optional<MediaJobSubmissionContext> current(GrpcServerAuthorization.Allowed decision,
                String tenant, String invocation, String callerAgent, String toolId);
    }

    /**
     * Mount for delegated agents on a mutually authenticated Tools listener. The deployment supplies
     * certificate-to-release bindings, the existing Tools authorization and the live delegation store.
     * A certificate binding alone never authorizes a call.
     */
    public static ServerServiceDefinition installDelegatedVerified(ToolExecutor executor,
            Map<String, ToolContract> catalog, MediaToolJobBridge jobs, MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolExecutionBinder.InvocationReplayAuthorizer replayAuthorizer,
            MediaToolExecutionBinder.AmbiguousInvocationReconciler reconciler,
            MediaToolExecutionBinder.ReplayRevalidator revalidator, GrpcServerAuthorization authorization,
            VerifiedIdentityPort identities, MediaVerifiedSubmissionAuthority submissions,
            Map<String, MediaDelegatedGrpcAuthorization.AgentBinding> certificateBindings,
            MediaDelegationGrantStore grants, java.time.Clock clock, GrpcToolTransportPolicy policy) {
        var delegated = new MediaDelegatedGrpcAuthorization(certificateBindings, submissions, authorization, grants, clock,
                jobs::matchesDelegatedSourceVersion);
        var host = new MediaCanonicalDelegatedToolHost(executor, ledger, jobs, grants, catalog, clock,
                Objects.requireNonNull(replayAuthorizer), Objects.requireNonNull(reconciler), Objects.requireNonNull(revalidator));
        var service = mount((envelope, principal, context, current) -> host.execute(envelope, principal, context,
                        (request, actor) -> current.test(request, actor, context)), catalog,
                delegated, identities, submissions, policy,
                (envelope, principal, context) -> delegated.current(envelope, principal, context.workspaceId()));
        return ServerInterceptors.intercept(service, submissions, delegated);
    }

    /** Mount the user-bearer verifier outside the Tools interceptor so its per-call context
     * is available only during this RPC. Shared resolves the server-selected workspace on use. */
    public static ServerServiceDefinition installVerified(ToolExecutor executor, Map<String, ToolContract> catalog,
            MediaToolJobBridge jobs, MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolExecutionBinder.InvocationReplayAuthorizer replayAuthorizer,
            MediaToolExecutionBinder.AmbiguousInvocationReconciler reconciler,
            MediaToolExecutionBinder.ReplayRevalidator revalidator,
            GrpcServerAuthorization authorization, VerifiedIdentityPort identities,
            MediaVerifiedSubmissionAuthority submissions, GrpcToolTransportPolicy policy) {
        Objects.requireNonNull(submissions);
        return ServerInterceptors.intercept(install(executor, catalog, jobs, ledger, replayAuthorizer,
                reconciler, revalidator, authorization, identities, submissions, policy), submissions);
    }

    /** Mount with the canonical bridge's read-only, local source-rights replay gate. */
    public static ServerServiceDefinition install(ToolExecutor executor, Map<String, ToolContract> catalog,
            MediaToolJobBridge jobs, MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolExecutionBinder.InvocationReplayAuthorizer replayAuthorizer,
            MediaToolExecutionBinder.AmbiguousInvocationReconciler reconciler,
            GrpcServerAuthorization authorization, VerifiedIdentityPort identities,
            SubmissionAuthority submissions, GrpcToolTransportPolicy policy) {
        return install(executor, catalog, jobs, ledger, replayAuthorizer, reconciler,
                jobs.replayRevalidator(), authorization, identities, submissions, policy);
    }

    public static ServerServiceDefinition install(ToolExecutor executor, Map<String, ToolContract> catalog,
            MediaToolJobBridge jobs, MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolExecutionBinder.InvocationReplayAuthorizer replayAuthorizer,
            MediaToolExecutionBinder.AmbiguousInvocationReconciler reconciler,
            MediaToolExecutionBinder.ReplayRevalidator revalidator,
            GrpcServerAuthorization authorization, VerifiedIdentityPort identities,
            SubmissionAuthority submissions, GrpcToolTransportPolicy policy) {
        return install(executor, catalog, jobs, ledger, replayAuthorizer, reconciler, revalidator,
                authorization, identities, submissions, policy, (envelope, principal, context) -> true);
    }

    private static ServerServiceDefinition install(ToolExecutor executor, Map<String, ToolContract> catalog,
            MediaToolJobBridge jobs, MediaToolExecutionBinder.InvocationLedger ledger,
            MediaToolExecutionBinder.InvocationReplayAuthorizer replayAuthorizer,
            MediaToolExecutionBinder.AmbiguousInvocationReconciler reconciler,
            MediaToolExecutionBinder.ReplayRevalidator revalidator,
            GrpcServerAuthorization authorization, VerifiedIdentityPort identities,
            SubmissionAuthority submissions, GrpcToolTransportPolicy policy,
            CurrentDelegation currentDelegation) {
        Objects.requireNonNull(authorization);
        Objects.requireNonNull(identities);
        Objects.requireNonNull(submissions);
        Objects.requireNonNull(policy);
        var contracts = Map.copyOf(catalog);
        var binder = new MediaToolExecutionBinder(ledger, jobs.readback(), replayAuthorizer,
                Objects.requireNonNull(reconciler), Objects.requireNonNull(revalidator));
        var host = new MediaAgentToolHost(executor, binder, jobs, contracts);
        return mount((envelope, principal, context, current) -> host.execute(envelope, principal, context,
                        (request, actor) -> current.test(request, actor, context)), contracts,
                authorization, identities, submissions, policy, currentDelegation);
    }

    private static ServerServiceDefinition mount(Host host, Map<String, ToolContract> contracts,
            GrpcServerAuthorization authorization, VerifiedIdentityPort identities,
            SubmissionAuthority submissions, GrpcToolTransportPolicy policy, CurrentDelegation currentDelegation) {
        Objects.requireNonNull(authorization);
        Objects.requireNonNull(identities);
        Objects.requireNonNull(submissions);
        Objects.requireNonNull(policy);
        contracts = Map.copyOf(contracts);
        final var catalog = contracts;
        var service = GrpcToolServiceBridge.forAuthorizedHost(
                (envelope, contract, decision) -> execute(host, identities, submissions, envelope, decision, currentDelegation),
                envelope -> catalog.get(envelope.toolId()), authorization, policy, new ObjectMapper());
        return ServerInterceptors.intercept(service, new GrpcToolServerInterceptor(policy, Set.of()));
    }

    private static Promise<ToolExecutionResult> execute(Host host, VerifiedIdentityPort identities,
            SubmissionAuthority submissions, ToolExecutionEnvelope envelope, GrpcServerAuthorization.Allowed decision,
            CurrentDelegation currentDelegation) {
        final MediaJobSubmissionContext context;
        final VerifiedIdentity identity;
        try {
            context = submissions.current(decision, envelope.tenantId(), envelope.invocationId(),
                    envelope.callerAgentId(), envelope.toolId()).orElse(null);
            identity = context == null ? null : identities.verify(context.userBearerToken()).orElse(null);
        } catch (RuntimeException unavailable) {
            throw new GrpcTransportFailure(GrpcTransportFailure.Code.UNAVAILABLE, "MEDIA_AUTHORITY_UNAVAILABLE", false);
        }
        if (identity == null || !identity.idpVerified()
                || !identity.tenantId().equals(envelope.tenantId())
                || !identity.principalId().equals(decision.principalId())) {
            throw new GrpcTransportFailure(GrpcTransportFailure.Code.PERMISSION_DENIED,
                    "MEDIA_SUBMISSION_IDENTITY_DENIED", false);
        }
        return host.execute(envelope, identity.toAuthenticatedPrincipal(), context, currentDelegation);
    }
}
