package com.ghatana.media.provider.aws;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.security.identity.PrincipalIdentity;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Exact-request Media lifecycle policy adapter. Missing Shared policy installation fails closed. */
public final class PostgresqlMediaNativeLifecyclePolicy
        implements MediaNativeLifecycleFeedContracts.Policy {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final PolicyEngine policyEngine;

    public PostgresqlMediaNativeLifecyclePolicy() {
        this(discoverPolicyEngine());
    }

    public PostgresqlMediaNativeLifecyclePolicy(PolicyEngine policyEngine) {
        this.policyEngine = policyEngine;
    }

    static PolicyEngine discoverPolicyEngine() {
        try {
            var candidates = ServiceLoader.load(PolicyEngine.class).stream().limit(2).toList();
            if (candidates.size() != 1) return null;
            PolicyEngine candidate = candidates.getFirst().get();
            return candidate.isOpen() ? candidate : null;
        } catch (RuntimeException | ServiceConfigurationError unavailable) {
            return null;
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
        if (!ready()) return unavailable();
        AuthenticatedPrincipal authenticated = scope.principal();
        PolicyEvaluationRequest evaluation;
        try {
            evaluation = request(operation, authenticated, targetScope);
        } catch (RuntimeException invalidContext) {
            return unavailable();
        }
        PolicyDecisionRecord decision = evaluate(evaluation);
        if (decision == null) return unavailable();
        if (decision.outcome() == PolicyDecisionOutcome.DENY) {
            return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                    MediaNativeLifecycleFeedContracts.AuthorizationStatus.DENY, "");
        }
        if (!authoritativeAllow(decision, authenticated, evaluation)) return unavailable();
        return new MediaNativeLifecycleFeedContracts.AuthorizationDecision(
                MediaNativeLifecycleFeedContracts.AuthorizationStatus.ALLOW, decision.decisionId());
    }

    private static PolicyEvaluationRequest request(
            MediaNativeLifecycleFeedContracts.Operation operation,
            AuthenticatedPrincipal authenticated,
            String targetScope) {
        String correlationId = UUID.randomUUID().toString();
        PrincipalIdentity principal = new PrincipalIdentity(
                authenticated.tenantId(), authenticated.principalId(), null, Set.of(), authenticated.authenticatedAt());
        String actionClass = operation == MediaNativeLifecycleFeedContracts.Operation.CHECKPOINT_ACK
                ? "WRITE_REVERSIBLE" : "READ";
        String targetType = switch (operation) {
            case FEED_READ -> "MEDIA_LIFECYCLE_FEED";
            case CHECKPOINT_READ, CHECKPOINT_ACK -> "MEDIA_LIFECYCLE_CHECKPOINT";
            case TERMINAL_JOB_READBACK -> "MEDIA_JOB";
        };
        return PolicyEvaluationRequest.builder()
                .principalId(authenticated.principalId())
                .tenantId(authenticated.tenantId())
                .actionClass(actionClass)
                .targetType(targetType)
                .targetId(targetScope)
                .criticality("HIGH")
                .reversibility("REVERSIBLE")
                .attributes(Map.of(
                        "operation", operation.operationId(),
                        "targetScope", targetScope))
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(principal, correlationId))
                .build();
    }

    private PolicyDecisionRecord evaluate(PolicyEvaluationRequest request) {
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
        if (policyEngine == null) return false;
        try { return policyEngine.isOpen(); }
        catch (RuntimeException unavailable) { return false; }
    }
}
