package com.ghatana.media.provider.aws;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEngineLifecycle;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.PolicyReasonCode;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.security.identity.PrincipalIdentity;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Source-bound tests for exact-request native lifecycle PolicyEngine authorization. */
class PostgresqlMediaNativeLifecyclePolicyTest {
    private static final String TENANT = "tenant-policy-test";
    private static final String PRINCIPAL = "principal-policy-test";
    private static final String TARGET = "media-lifecycle-target";
    private static final Scope SCOPE = new Scope(new AuthenticatedPrincipal(
            TENANT, PRINCIPAL, Instant.parse("2026-11-28T00:00:00Z")));

    @Test
    void unconfiguredPolicyWithoutInjectedEngineFailsClosed() {
        PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy();

        assertThat(policy.ready()).isFalse();
        assertThat(policy.authorize(Operation.FEED_READ, SCOPE, TARGET))
                .isEqualTo(new AuthorizationDecision(AuthorizationStatus.UNAVAILABLE, ""));
    }

    @Test
    void productionBindingWithoutAuthoritativeWorkspaceFailsBeforePolicyEvaluation() {
        AtomicInteger evaluations = new AtomicInteger();
        FakePolicyEngine engine = new FakePolicyEngine(request -> {
            evaluations.incrementAndGet();
            return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
        });
        PostgresqlMediaNativeLifecyclePolicy configured = new PostgresqlMediaNativeLifecyclePolicy(
                engine, "media-lifecycle-policy-v1");

        assertThat(configured.ready()).isFalse();
        assertThat(configured.authorize(Operation.FEED_READ, SCOPE, TARGET).status())
                .isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(evaluations).hasValue(0);
        assertThat(new PostgresqlMediaNativeLifecyclePolicy(engine).ready()).isFalse();
    }

    @Test
    void authoritativeAllowBindsEveryOperationToVerifiedScopeAndExactTarget() {
        for (Operation operation : Operation.values()) {
            AtomicReference<PolicyEvaluationRequest> observed = new AtomicReference<>();
            FakePolicyEngine engine = new FakePolicyEngine(request -> {
                observed.set(request);
                return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
            });
            PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(
                    engine, "media-lifecycle-policy-v1", true);

            AuthorizationDecision authorization = policy.authorize(operation, SCOPE, TARGET);

            assertThat(authorization.status()).isEqualTo(AuthorizationStatus.ALLOW);
            assertThat(authorization.decisionId()).isEqualTo("decision-fixture");
            PolicyEvaluationRequest request = observed.get();
            assertThat(request).isNotNull();
            assertThat(request.tenantId()).isEqualTo(TENANT);
            assertThat(request.principalId()).isEqualTo(PRINCIPAL);
            assertThat(request.targetId()).isEqualTo(TARGET);
            assertThat(request.policyVersion()).isEqualTo("media-lifecycle-policy-v1");
            assertThat(request.actionClass()).isEqualTo(
                    operation == Operation.CHECKPOINT_ACK ? "WRITE_REVERSIBLE" : "READ");
            assertThat(request.targetType()).isEqualTo(targetType(operation));
            assertThat(request.attributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "actorPrincipalId", PRINCIPAL,
                    "operation", operation.operationId(),
                    "policyTargetType", targetType(operation),
                    "policyTargetId", TARGET,
                    "targetScope", TARGET));
            assertThat(request.verifiedContext()).isNotNull();
            assertThat(request.verifiedContext().tenantId()).isEqualTo(TENANT);
            assertThat(request.verifiedContext().principalId()).isEqualTo(PRINCIPAL);
            assertThat(request.verifiedContext().correlationId()).isEqualTo(request.correlationId());
        }
    }

    @Test
    void explicitDenyNeverReturnsAnAuthorityReference() {
        FakePolicyEngine engine = new FakePolicyEngine(request ->
                decision(request, PolicyDecisionOutcome.DENY, requestContext(request), null));
        PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(engine, null, true);

        AuthorizationDecision authorization = policy.authorize(Operation.FEED_READ, SCOPE, TARGET);

        assertThat(authorization).isEqualTo(new AuthorizationDecision(AuthorizationStatus.DENY, ""));
    }

    @Test
    void staleOrRequestMismatchedAllowFailsClosed() {
        FakePolicyEngine staleEngine = new FakePolicyEngine(request -> {
            Instant expired = Instant.now().minusSeconds(1);
            return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request),
                    expired.minusSeconds(60), expired);
        });
        AuthorizationDecision stale = new PostgresqlMediaNativeLifecyclePolicy(staleEngine, null, true)
                .authorize(Operation.CHECKPOINT_ACK, SCOPE, TARGET);
        assertThat(stale.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(stale.decisionId()).isEmpty();

        FakePolicyEngine mismatchedEngine = new FakePolicyEngine(request ->
                decision(request, PolicyDecisionOutcome.ALLOW, contextWithTarget(request, "other-target"), null));
        AuthorizationDecision mismatched = new PostgresqlMediaNativeLifecyclePolicy(mismatchedEngine, null, true)
                .authorize(Operation.TERMINAL_JOB_READBACK, SCOPE, TARGET);
        assertThat(mismatched.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(mismatched.decisionId()).isEmpty();

        FakePolicyEngine wrongVersionEngine = new FakePolicyEngine(request ->
                decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null, "other-policy-v2"));
        AuthorizationDecision wrongVersion = new PostgresqlMediaNativeLifecyclePolicy(
                wrongVersionEngine, "media-lifecycle-policy-v1", true)
                .authorize(Operation.TERMINAL_JOB_READBACK, SCOPE, TARGET);
        assertThat(wrongVersion.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(wrongVersion.decisionId()).isEmpty();
    }

    @Test
    void sharedDecisionContractRejectsAnUntrustedAllowBeforeTheAdapterCanObserveIt() {
        PolicyEvaluationRequest request = requestFor(Operation.FEED_READ, TARGET);
        PolicyEvaluationContext untrusted = new PolicyEvaluationContext(
                request.principalId(), request.tenantId(), request.actionClass(), request.targetType(),
                request.targetId(), request.toolId(), request.criticality(), request.reversibility(),
                request.attributes(), Instant.now(), request.correlationId(), null);

        assertThatThrownBy(() -> decision(request, PolicyDecisionOutcome.ALLOW, untrusted, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("trusted context");
    }

    private static PolicyEvaluationRequest requestFor(Operation operation, String target) {
        String correlationId = "correlation-fixture";
        PrincipalIdentity identity = new PrincipalIdentity(
                TENANT, PRINCIPAL, null, Set.of(), SCOPE.principal().authenticatedAt());
        return PolicyEvaluationRequest.builder()
                .principalId(PRINCIPAL)
                .tenantId(TENANT)
                .actionClass(operation == Operation.CHECKPOINT_ACK ? "WRITE_REVERSIBLE" : "READ")
                .targetType(targetType(operation))
                .targetId(target)
                .criticality("HIGH")
                .reversibility("REVERSIBLE")
                .attributes(Map.of("operation", operation.operationId(), "targetScope", target))
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(identity, correlationId))
                .build();
    }

    private static PolicyEvaluationContext requestContext(PolicyEvaluationRequest request) {
        return new PolicyEvaluationContext(
                request.principalId(), request.tenantId(), request.actionClass(), request.targetType(),
                request.targetId(), request.toolId(), request.criticality(), request.reversibility(),
                request.attributes(), Instant.now(), request.correlationId(), request.verifiedContext());
    }

    private static PolicyEvaluationContext contextWithTarget(PolicyEvaluationRequest request, String target) {
        return new PolicyEvaluationContext(
                request.principalId(), request.tenantId(), request.actionClass(), request.targetType(),
                target, request.toolId(), request.criticality(), request.reversibility(),
                request.attributes(), Instant.now(), request.correlationId(), request.verifiedContext());
    }

    private static PolicyDecisionRecord decision(
            PolicyEvaluationRequest request,
            PolicyDecisionOutcome outcome,
            PolicyEvaluationContext context,
            Instant expiresAt) {
        return decision(request, outcome, context, Instant.now(), expiresAt);
    }

    private static PolicyDecisionRecord decision(
            PolicyEvaluationRequest request,
            PolicyDecisionOutcome outcome,
            PolicyEvaluationContext context,
            Instant expiresAt,
            String policyVersion) {
        return decision(request, outcome, context, Instant.now(), expiresAt, policyVersion);
    }

    private static PolicyDecisionRecord decision(
            PolicyEvaluationRequest request,
            PolicyDecisionOutcome outcome,
            PolicyEvaluationContext context,
            Instant decidedAt,
            Instant expiresAt) {
        return decision(request, outcome, context, decidedAt, expiresAt, "media-lifecycle-policy-v1");
    }

    private static PolicyDecisionRecord decision(
            PolicyEvaluationRequest request,
            PolicyDecisionOutcome outcome,
            PolicyEvaluationContext context,
            Instant decidedAt,
            Instant expiresAt,
            String policyVersion) {
        boolean allowed = outcome == PolicyDecisionOutcome.ALLOW;
        return new PolicyDecisionRecord(
                "decision-fixture", outcome,
                List.of("media-lifecycle-policy:v1"),
                List.of(allowed ? "allow-exact-operation" : "deny-exact-operation"),
                List.of("source-bound test policy decision"), context, decidedAt, expiresAt,
                policyVersion,
                List.of(allowed ? PolicyReasonCode.POLICY_ALLOWED : PolicyReasonCode.POLICY_DENIED));
    }

    private static String targetType(Operation operation) {
        return switch (operation) {
            case FEED_READ -> "MEDIA_LIFECYCLE_FEED";
            case CHECKPOINT_READ, CHECKPOINT_ACK -> "MEDIA_LIFECYCLE_CHECKPOINT";
            case TERMINAL_JOB_READBACK -> "MEDIA_JOB";
        };
    }

    private static class FakePolicyEngine implements PolicyEngine {
        private final Function<PolicyEvaluationRequest, PolicyDecisionRecord> evaluator;
        private final AtomicInteger evaluations = new AtomicInteger();
        private final AtomicReference<PolicyEvaluationRequest> lastRequest = new AtomicReference<>();
        private FakePolicyEngine(Function<PolicyEvaluationRequest, PolicyDecisionRecord> evaluator) {
            this.evaluator = evaluator;
        }
        @Override public CompletionStage<PolicyDecisionRecord> evaluate(PolicyEvaluationRequest request) {
            evaluations.incrementAndGet();
            lastRequest.set(request);
            return CompletableFuture.completedFuture(evaluator.apply(request));
        }
        int evaluations() { return evaluations.get(); }
        @Override public CompletionStage<Boolean> policyExists(String policyId) {
            return CompletableFuture.completedFuture(true);
        }
        @Override public CompletionStage<Boolean> policyExists(String policyId, String policyVersion) {
            return CompletableFuture.completedFuture(true);
        }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
        @Override public PolicyEngineLifecycle.State lifecycleState() { return PolicyEngineLifecycle.State.OPEN; }
        @Override public long inFlightEvaluations() { return 0; }
        @Override public PolicyEngineLifecycle.Result drain(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.DRAINED, 0);
        }
        @Override public PolicyEngineLifecycle.Result close(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.CLOSED, 0);
        }
    }
}
