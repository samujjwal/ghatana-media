package com.ghatana.media.provider.aws;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.internal.MediaPolicyEngineAware;
import com.ghatana.security.identity.PrincipalIdentity;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Exact-request Media lifecycle policy adapter. Missing Shared policy installation fails closed. */
public final class PostgresqlMediaNativeLifecyclePolicy
        implements MediaNativeLifecycleFeedContracts.Policy, MediaPolicyEngineAware,
        MediaLifecycleEventConsumer.Authorization {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final AtomicReference<PolicyBinding> policyBinding = new AtomicReference<>();

    /** ServiceLoader fallback only; without runtime injection this policy stays unavailable. */
    public PostgresqlMediaNativeLifecyclePolicy() { }

    /** Legacy constructor retained for source compatibility; it cannot authorize without runtime binding. */
    public PostgresqlMediaNativeLifecyclePolicy(PolicyEngine policyEngine) {
        // PolicyEngine injection through an unpinned public path is deliberately ignored.
    }

    /** Creates an adapter pinned to the exact current consumer-owned policy snapshot. */
    public PostgresqlMediaNativeLifecyclePolicy(PolicyEngine policyEngine, String policyVersion) {
        configurePolicyEngine(policyEngine, policyVersion);
    }

    /** Package-private harness seam for positive adapter tests with an explicit workspace fixture. */
    PostgresqlMediaNativeLifecyclePolicy(
            PolicyEngine policyEngine, String policyVersion, boolean workspaceScopeAvailable) {
        if (policyEngine != null) {
            policyBinding.set(new PolicyBinding(policyEngine, policyVersion, workspaceScopeAvailable));
        }
    }

    @Override
    public void configurePolicyEngine(PolicyEngine engine, String policyVersion) {
        Objects.requireNonNull(engine, "engine");
        if (policyVersion == null || policyVersion.isBlank()) {
            throw new IllegalArgumentException("exact policyVersion is required");
        }
        if (!engine.isOpen()) throw new IllegalStateException("Shared policy engine must be open before injection");
        // The host performs current Shared membership resolution and supplies its immutable evidence
        // in Scope. This adapter can consume that evidence but never creates it.
        if (!policyBinding.compareAndSet(null, new PolicyBinding(engine, policyVersion, true))) {
            throw new IllegalStateException("Shared policy engine configuration is one-shot");
        }
    }

    @Override
    public MediaNativeLifecycleFeedContracts.AuthorizationDecision authorize(
            MediaNativeLifecycleFeedContracts.Operation operation,
            MediaNativeLifecycleFeedContracts.Scope scope,
            String targetScope) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(scope, "scope");
        if (targetScope == null || targetScope.isBlank() || targetScope.length() > 1024) {
            return unavailable();
        }
        PolicyBinding binding = policyBinding.get();
        if (!ready(binding) || !workspaceAuthorizationReady(binding)) return unavailable();
        AuthenticatedPrincipal authenticated = scope.principal();
        if (!scope.hasWorkspaceEvidence()) return unavailable();
        if (!operation.membershipScope().equals(scope.operationScope())) {
            return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                    MediaNativeLifecycleFeedContracts.AuthorizationStatus.DENY, "");
        }
        if (!scope.hasCurrentMembership(operation, Instant.now())) return unavailable();
        PolicyEvaluationRequest evaluation;
        try {
            evaluation = request(operation, authenticated, scope, targetScope, binding.policyVersion());
        } catch (RuntimeException invalidContext) {
            return unavailable();
        }
        if (!hasWorkspaceScope(evaluation)) return unavailable();
        PolicyDecisionRecord decision = evaluate(binding.engine(), evaluation);
        if (decision == null) return unavailable();
        if (decision.outcome() == PolicyDecisionOutcome.DENY) {
            return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                    MediaNativeLifecycleFeedContracts.AuthorizationStatus.DENY, "");
        }
        if (!authoritativeAllow(decision, authenticated, evaluation)) return unavailable();
        return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                MediaNativeLifecycleFeedContracts.AuthorizationStatus.ALLOW, decision.decisionId());
    }

    @Override
    public boolean mayApplyProjection(
            MediaNativeLifecycleFeedContracts.Scope scope,
            String subscriptionId,
            MediaPublicLifecycleEvent event) {
        if (scope == null || !scope.hasCurrentMembership(
                MediaNativeLifecycleFeedContracts.Operation.PROJECTION_APPLY, Instant.now())
                || event == null || subscriptionId == null || subscriptionId.isBlank()) {
            return false;
        }
        PolicyBinding binding = policyBinding.get();
        if (!workspaceAuthorizationReady(binding)) return false;
        PolicyEvaluationRequest request;
        try {
            request = projectionRequest(scope, subscriptionId, event, binding.policyVersion());
        } catch (RuntimeException invalidContext) {
            return false;
        }
        if (!hasWorkspaceScope(request)) return false;
        PolicyDecisionRecord decision = evaluate(binding.engine(), request);
        return decision != null && authoritativeAllow(decision, scope.principal(), request);
    }

    /** Projection effects have no contextless observation authority. */
    @Override public boolean mayObserve(String principal, String tenant, String eventPrincipal) { return false; }

    /** Terminal truth remains a separately authorized readback and is not part of the feed subscriber. */
    @Override public boolean mayReadTerminalJob(String principal, String tenant, String jobRef) { return false; }

    private static PolicyEvaluationRequest projectionRequest(
            MediaNativeLifecycleFeedContracts.Scope scope,
            String subscriptionId,
            MediaPublicLifecycleEvent event,
            String policyVersion) {
        AuthenticatedPrincipal authenticated = scope.principal();
        String operation = MediaNativeLifecycleFeedContracts.Operation.PROJECTION_APPLY.operationId();
        String targetType = "MEDIA_LIFECYCLE_PROJECTION";
        String policyTargetId = subscriptionId;
        String correlationId = UUID.randomUUID().toString();
        PrincipalIdentity principal = new PrincipalIdentity(authenticated.tenantId(), authenticated.principalId(),
                null, Set.of(), authenticated.authenticatedAt());
        PolicyEvaluationRequest.Builder builder = PolicyEvaluationRequest.builder()
                .principalId(authenticated.principalId())
                .tenantId(authenticated.tenantId())
                .actionClass("WRITE_REVERSIBLE")
                .targetType(targetType)
                .targetId(policyTargetId)
                .criticality("HIGH")
                .reversibility("REVERSIBLE")
                .attributes(Map.ofEntries(
                        Map.entry("actorPrincipalId", authenticated.principalId()),
                        Map.entry("identityEpoch", Long.toString(scope.identityEpoch())),
                        Map.entry("workspaceId", scope.workspaceId()),
                        Map.entry("operationScope", scope.operationScope()),
                        Map.entry("membershipRevision", scope.membershipRevision()),
                        Map.entry("checkedAt", scope.checkedAt().toString()),
                        Map.entry("membershipExpiresAt", scope.membershipExpiresAt().toString()),
                        Map.entry("operation", operation),
                        Map.entry("policyTargetType", targetType),
                        Map.entry("policyTargetId", policyTargetId),
                        Map.entry("targetScope", subscriptionId),
                        Map.entry("subscriptionId", subscriptionId),
                        Map.entry("eventRef", event.eventRef()),
                        Map.entry("aggregateType", event.aggregateType()),
                        Map.entry("aggregateRef", event.aggregateRef()),
                        Map.entry("aggregateVersion", Long.toString(event.aggregateVersion()))))
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(principal, correlationId));
        if (policyVersion != null) builder.policyVersion(policyVersion);
        return builder.build();
    }

    private PolicyEvaluationRequest request(
            MediaNativeLifecycleFeedContracts.Operation operation,
            AuthenticatedPrincipal authenticated,
            MediaNativeLifecycleFeedContracts.Scope scope,
            String targetScope,
            String policyVersion) {
        String correlationId = UUID.randomUUID().toString();
        PrincipalIdentity principal = new PrincipalIdentity(
                authenticated.tenantId(), authenticated.principalId(), null, Set.of(), authenticated.authenticatedAt());
        String actionClass = operation == MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK
                || operation == MediaNativeLifecycleFeedContracts.Operation.PROJECTION_APPLY
                ? "WRITE_REVERSIBLE" : "READ";
        String targetType = switch (operation) {
            case FEED_READ -> "MEDIA_LIFECYCLE_FEED";
            case CHECKPOINT_READ, CHECKPOINT_ACK -> "MEDIA_LIFECYCLE_CHECKPOINT";
            case TERMINAL_JOB_READBACK -> "MEDIA_JOB";
            case PROJECTION_APPLY -> "MEDIA_LIFECYCLE_PROJECTION";
        };
        PolicyEvaluationRequest.Builder builder = PolicyEvaluationRequest.builder()
                .principalId(authenticated.principalId())
                .tenantId(authenticated.tenantId())
                .actionClass(actionClass)
                .targetType(targetType)
                .targetId(targetScope)
                .criticality("HIGH")
                .reversibility("REVERSIBLE")
                .attributes(Map.ofEntries(
                        Map.entry("actorPrincipalId", authenticated.principalId()),
                        Map.entry("identityEpoch", Long.toString(scope.identityEpoch())),
                        Map.entry("workspaceId", scope.workspaceId()),
                        Map.entry("operationScope", scope.operationScope()),
                        Map.entry("membershipRevision", scope.membershipRevision()),
                        Map.entry("checkedAt", scope.checkedAt().toString()),
                        Map.entry("membershipExpiresAt", scope.membershipExpiresAt().toString()),
                        Map.entry("operation", operation.operationId()),
                        Map.entry("policyTargetType", targetType),
                        Map.entry("policyTargetId", targetScope),
                        Map.entry("targetScope", targetScope)))
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(principal, correlationId));
        if (policyVersion != null) builder.policyVersion(policyVersion);
        return builder.build();
    }

    private static PolicyDecisionRecord evaluate(PolicyEngine policyEngine, PolicyEvaluationRequest request) {
        try {
            CompletionStage<PolicyDecisionRecord> stage = policyEngine.evaluate(request);
            if (stage == null) return null;
            return stage.toCompletableFuture().get(TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
            return null;
        }
    }

    private static boolean authoritativeAllow(
            PolicyDecisionRecord decision, AuthenticatedPrincipal authenticated, PolicyEvaluationRequest request) {
        if (decision.outcome() != PolicyDecisionOutcome.ALLOW || !decision.isAuthoritative()
                || decision.decisionId() == null || decision.decisionId().isBlank()
                || decision.policyVersion() == null || decision.policyVersion().isBlank()
                || (request.policyVersion() != null && !request.policyVersion().equals(decision.policyVersion()))
                || (decision.expiresAt() != null && !decision.expiresAt().isAfter(Instant.now()))) {
            return false;
        }
        var context = decision.context();
        if (context == null || !context.isTrusted()
                || !context.principalId().equals(authenticated.principalId())
                || !context.tenantId().equals(authenticated.tenantId())
                || context.verifiedContext() == null) return false;
        var verified = context.verifiedContext();
        return verified.principalId().equals(authenticated.principalId())
                && verified.tenantId().equals(authenticated.tenantId())
                && PostgresqlMediaSourceAuthorizationAuthority.matchesPolicyEvaluation(decision, request);
    }

    private static MediaNativeLifecycleFeedContracts.AuthorizationDecision unavailable() {
        return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                MediaNativeLifecycleFeedContracts.AuthorizationStatus.UNAVAILABLE, "");
    }

    @Override
    public boolean ready() {
        return ready(policyBinding.get());
    }

    @Override
    public boolean workspaceAuthorizationReady() {
        return workspaceAuthorizationReady(policyBinding.get());
    }

    private static boolean ready(PolicyBinding binding) {
        if (binding == null) return false;
        try { return binding.engine().isOpen(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static boolean workspaceAuthorizationReady(PolicyBinding binding) {
        return binding != null && binding.workspaceAuthorizationAvailable() && ready(binding);
    }

    private static boolean hasWorkspaceScope(PolicyEvaluationRequest request) {
        Object workspace = request.attributes().get("workspaceId");
        Object revision = request.attributes().get("membershipRevision");
        Object operation = request.attributes().get("operationScope");
        Object epoch = request.attributes().get("identityEpoch");
        return workspace instanceof String value && !value.isBlank()
                && revision instanceof String revisionValue && !revisionValue.isBlank()
                && operation instanceof String operationValue && !operationValue.isBlank()
                && epoch instanceof String epochValue && epochValue.matches("0|[1-9][0-9]*");
    }

    private record PolicyBinding(PolicyEngine engine, String policyVersion, boolean workspaceAuthorizationAvailable) { }
}
