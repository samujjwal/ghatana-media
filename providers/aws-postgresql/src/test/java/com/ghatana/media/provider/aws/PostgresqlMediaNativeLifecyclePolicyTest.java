package com.ghatana.media.provider.aws;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEngineLifecycle;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.PolicyReasonCode;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedRecord;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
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
    void engineHealthIsReadyButMissingRequestWorkspaceFailsBeforePolicyEvaluation() {
        AtomicInteger evaluations = new AtomicInteger();
        FakePolicyEngine engine = new FakePolicyEngine(request -> {
            evaluations.incrementAndGet();
            return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
        });
        PostgresqlMediaNativeLifecyclePolicy configured = new PostgresqlMediaNativeLifecyclePolicy(
                engine, "media-lifecycle-policy-v1");

        assertThat(configured.ready()).isTrue();
        assertThat(configured.workspaceAuthorizationReady()).isTrue();
        assertThat(configured.authorize(Operation.FEED_READ, SCOPE, TARGET).status())
                .isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(evaluations).hasValue(0);
        assertThat(new PostgresqlMediaNativeLifecyclePolicy(engine).ready()).isFalse();
    }

    @Test
    void workspaceAuthorizationMustNotEvaluateWithoutRequestWorkspaceForAnyOperation() {
        for (Operation operation : Operation.values()) {
            AtomicReference<PolicyEvaluationRequest> observed = new AtomicReference<>();
            FakePolicyEngine engine = new FakePolicyEngine(request -> {
                observed.set(request);
                return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
            });
            PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(
                    engine, "media-lifecycle-policy-v1", true);

            AuthorizationDecision authorization = policy.authorize(operation, SCOPE, TARGET);

            assertThat(policy.ready()).isTrue();
            assertThat(policy.workspaceAuthorizationReady()).isTrue();
            assertThat(authorization.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
            assertThat(observed).hasValue(null);
            assertThat(engine.evaluations()).isZero();
        }
    }

    @Test
    void currentVerifiedMembershipIsBoundToTheExactServerOperationAndTarget() {
        for (Operation operation : Operation.values()) {
            AtomicReference<PolicyEvaluationRequest> observed = new AtomicReference<>();
            FakePolicyEngine engine = new FakePolicyEngine(request -> {
                observed.set(request);
                return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
            });
            PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(
                    engine, "media-lifecycle-policy-v1", true);

            AuthorizationDecision authorization = policy.authorize(operation, trustedScope(operation), TARGET);

            assertThat(authorization.status()).isEqualTo(AuthorizationStatus.ALLOW);
            PolicyEvaluationRequest request = observed.get();
            assertThat(request).isNotNull();
            assertThat(request.attributes()).containsEntry("actorPrincipalId", PRINCIPAL)
                    .containsEntry("identityEpoch", "8")
                    .containsEntry("workspaceId", "workspace-policy-test")
                    .containsEntry("operationScope", operation.membershipScope())
                    .containsEntry("membershipRevision", "membership-revision-4")
                    .containsEntry("operation", operation.operationId())
                    .containsEntry("policyTargetId", TARGET);
            assertThat(request.attributes().get("checkedAt")).isNotBlank();
            assertThat(request.attributes().get("membershipExpiresAt")).isNotBlank();
            assertThat(engine.evaluations()).isEqualTo(1);
        }
    }

    @Test
    void projectionEffectUsesItsOwnCurrentScopeAndReversiblePolicyTarget() {
        AtomicReference<PolicyEvaluationRequest> observed = new AtomicReference<>();
        FakePolicyEngine engine = new FakePolicyEngine(request -> {
            observed.set(request);
            return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
        });
        PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(
                engine, "media-lifecycle-policy-v1", true);
        var redactor = new HmacMediaLifecycleIdentifierRedactor(new byte[32]);
        MediaPublicLifecycleEvent event = MediaNativeLifecycleFeedRecord.fromInternal(new MediaLifecycleEvent(
                "event-projection-1", "media.job.accepted", TENANT, PRINCIPAL, "correlation-1", "",
                "processing-job", "job-1", 1, "INTERNAL", Instant.now(),
                Map.of("jobId", "job-1", "operationRef", "media.operation-slice.submit-job",
                        "admissionState", "ACCEPTED")), redactor).event();

        assertThat(policy.mayApplyProjection(
                trustedScope(Operation.PROJECTION_APPLY), "media.lifecycle.v1", event)).isTrue();
        PolicyEvaluationRequest request = observed.get();
        assertThat(request).isNotNull();
        assertThat(request.actionClass()).isEqualTo("WRITE_REVERSIBLE");
        assertThat(request.targetType()).isEqualTo("MEDIA_LIFECYCLE_PROJECTION");
        assertThat(request.targetId()).isEqualTo("media.lifecycle.v1");
        assertThat(request.attributes()).containsEntry("operationScope", Operation.PROJECTION_APPLY.membershipScope())
                .containsEntry("operation", Operation.PROJECTION_APPLY.operationId())
                .containsEntry("policyTargetId", "media.lifecycle.v1")
                .containsEntry("subscriptionId", "media.lifecycle.v1")
                .containsEntry("eventRef", event.eventRef());
    }

    @Test
    void projectionPolicyAllowsOnlyTheStableSubscriptionAndConfiguredWorkspaceIdentity() {
        String subscriptionId = "media.lifecycle.v1";
        String workspaceId = "workspace-policy-test";
        AtomicReference<PolicyEvaluationRequest> observedRequest = new AtomicReference<>();
        AtomicReference<PolicyDecisionRecord> observedDecision = new AtomicReference<>();
        FakePolicyEngine engine = new FakePolicyEngine(request -> {
            observedRequest.set(request);
            Map<String, String> attributes = request.attributes();
            boolean exactSubscription = subscriptionId.equals(request.targetId())
                    && subscriptionId.equals(attributes.get("policyTargetId"))
                    && subscriptionId.equals(attributes.get("targetScope"))
                    && subscriptionId.equals(attributes.get("subscriptionId"));
            boolean exactIdentity = TENANT.equals(request.tenantId()) && PRINCIPAL.equals(request.principalId())
                    && PRINCIPAL.equals(attributes.get("actorPrincipalId"))
                    && workspaceId.equals(attributes.get("workspaceId"));
            PolicyDecisionRecord result = decision(request,
                    exactSubscription && exactIdentity ? PolicyDecisionOutcome.ALLOW : PolicyDecisionOutcome.DENY,
                    requestContext(request), null);
            observedDecision.set(result);
            return result;
        });
        PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(
                engine, "media-lifecycle-policy-v1", true);
        var redactor = new HmacMediaLifecycleIdentifierRedactor(new byte[32]);
        MediaPublicLifecycleEvent event = MediaNativeLifecycleFeedRecord.fromInternal(new MediaLifecycleEvent(
                "event-projection-policy-target", "media.job.accepted", TENANT, PRINCIPAL,
                "correlation-projection-policy-target", "", "processing-job", "job-policy-target", 1,
                "INTERNAL", Instant.now(), Map.of("jobId", "job-policy-target",
                        "operationRef", "media.operation-slice.submit-job", "admissionState", "ACCEPTED")),
                redactor).event();

        assertThat(policy.mayApplyProjection(
                trustedScope(Operation.PROJECTION_APPLY), subscriptionId, event)).isTrue();
        PolicyEvaluationRequest allowed = observedRequest.get();
        assertThat(allowed.targetId()).isEqualTo(subscriptionId);
        assertThat(allowed.tenantId()).isEqualTo(TENANT);
        assertThat(allowed.principalId()).isEqualTo(PRINCIPAL);
        assertThat(allowed.attributes()).containsEntry("actorPrincipalId", PRINCIPAL)
                .containsEntry("workspaceId", workspaceId)
                .containsEntry("policyTargetId", subscriptionId)
                .containsEntry("subscriptionId", subscriptionId)
                .containsEntry("eventRef", event.eventRef());
        assertThat(observedDecision.get().context().attributes().get("eventRef")).isEqualTo(event.eventRef());

        assertThat(policy.mayApplyProjection(
                trustedScope(Operation.PROJECTION_APPLY), "media.lifecycle.other", event)).isFalse();
        assertThat(observedRequest.get().targetId()).isEqualTo("media.lifecycle.other");

        assertThat(policy.mayApplyProjection(
                trustedScope("tenant-other", PRINCIPAL, Operation.PROJECTION_APPLY), subscriptionId, event)).isFalse();
        assertThat(observedRequest.get().tenantId()).isEqualTo("tenant-other");

        assertThat(policy.mayApplyProjection(
                trustedScope(TENANT, "principal-other", Operation.PROJECTION_APPLY), subscriptionId, event)).isFalse();
        assertThat(observedRequest.get().principalId()).isEqualTo("principal-other");
        assertThat(engine.evaluations()).isEqualTo(4);
    }

    @Test
    void staleOrCrossOperationMembershipFailsBeforePolicyEvaluation() {
        AtomicInteger evaluations = new AtomicInteger();
        FakePolicyEngine engine = new FakePolicyEngine(request -> {
            evaluations.incrementAndGet();
            return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
        });
        PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(
                engine, "media-lifecycle-policy-v1", true);
        Instant now = Instant.now();
        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, now,
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
        Scope stale = new Scope(principal, 8L, "workspace-policy-test",
                Operation.FEED_READ.membershipScope(), "membership-revision-4",
                now.minusSeconds(31), now.plusSeconds(120));
        Scope crossOperation = new Scope(principal, 8L, "workspace-policy-test",
                Operation.CHECKPOINT_READ.membershipScope(), "membership-revision-4",
                now.minusSeconds(1), now.plusSeconds(120));

        assertThat(policy.authorize(Operation.FEED_READ, stale, TARGET).status())
                .isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(policy.authorize(Operation.FEED_READ, crossOperation, TARGET).status())
                .isEqualTo(AuthorizationStatus.DENY);
        assertThat(evaluations).hasValue(0);
    }

    @Test
    void missingRequestWorkspaceTakesPrecedenceOverPolicyEvaluation() {
        FakePolicyEngine engine = new FakePolicyEngine(request ->
                decision(request, PolicyDecisionOutcome.DENY, requestContext(request), null));
        PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(engine, null, true);

        AuthorizationDecision authorization = policy.authorize(Operation.FEED_READ, SCOPE, TARGET);

        assertThat(authorization).isEqualTo(new AuthorizationDecision(AuthorizationStatus.UNAVAILABLE, ""));
        assertThat(engine.evaluations()).isZero();
    }

    @Test
    void staleOrRequestMismatchedAllowFailsClosed() {
        FakePolicyEngine staleEngine = new FakePolicyEngine(request -> {
            Instant expired = Instant.now().minusSeconds(1);
            return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request),
                    expired.minusSeconds(60), expired);
        });
        AuthorizationDecision stale = new PostgresqlMediaNativeLifecyclePolicy(staleEngine, null, true)
                .authorize(Operation.CHECKPOINT_ACK, trustedScope(Operation.CHECKPOINT_ACK), TARGET);
        assertThat(stale.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(stale.decisionId()).isEmpty();
        assertThat(staleEngine.evaluations()).isEqualTo(1);

        FakePolicyEngine mismatchedEngine = new FakePolicyEngine(request ->
                decision(request, PolicyDecisionOutcome.ALLOW, contextWithTarget(request, "other-target"), null));
        AuthorizationDecision mismatched = new PostgresqlMediaNativeLifecyclePolicy(mismatchedEngine, null, true)
                .authorize(Operation.TERMINAL_JOB_READBACK, trustedScope(Operation.TERMINAL_JOB_READBACK), TARGET);
        assertThat(mismatched.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(mismatched.decisionId()).isEmpty();
        assertThat(mismatchedEngine.evaluations()).isEqualTo(1);

        FakePolicyEngine wrongVersionEngine = new FakePolicyEngine(request ->
                decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null, "other-policy-v2"));
        AuthorizationDecision wrongVersion = new PostgresqlMediaNativeLifecyclePolicy(
                wrongVersionEngine, "media-lifecycle-policy-v1", true)
                .authorize(Operation.TERMINAL_JOB_READBACK,
                        trustedScope(Operation.TERMINAL_JOB_READBACK), TARGET);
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
        Scope scope = trustedScope(operation);
        PrincipalIdentity identity = new PrincipalIdentity(
                TENANT, PRINCIPAL, null, Set.of(), scope.principal().authenticatedAt());
        Map<String, String> attributes = Map.ofEntries(
                Map.entry("actorPrincipalId", PRINCIPAL),
                Map.entry("identityEpoch", Long.toString(scope.identityEpoch())),
                Map.entry("workspaceId", scope.workspaceId()),
                Map.entry("operationScope", scope.operationScope()),
                Map.entry("membershipRevision", scope.membershipRevision()),
                Map.entry("checkedAt", scope.checkedAt().toString()),
                Map.entry("membershipExpiresAt", scope.membershipExpiresAt().toString()),
                Map.entry("operation", operation.operationId()),
                Map.entry("policyTargetType", targetType(operation)),
                Map.entry("policyTargetId", target),
                Map.entry("targetScope", target));
        return PolicyEvaluationRequest.builder()
                .principalId(PRINCIPAL)
                .tenantId(TENANT)
                .actionClass(operation == Operation.CHECKPOINT_ACK || operation == Operation.PROJECTION_APPLY
                        ? "WRITE_REVERSIBLE" : "READ")
                .targetType(targetType(operation))
                .targetId(target)
                .criticality("HIGH")
                .reversibility("REVERSIBLE")
                .attributes(attributes)
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(identity, correlationId))
                .build();
    }

    private static Scope trustedScope(Operation operation) {
        return trustedScope(TENANT, PRINCIPAL, operation);
    }

    private static Scope trustedScope(String tenant, String principal, Operation operation) {
        Instant now = Instant.now();
        return new Scope(
                new AuthenticatedPrincipal(tenant, principal, now,
                        com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED),
                8L, "workspace-policy-test", operation.membershipScope(), "membership-revision-4",
                now.minusSeconds(1), now.plusSeconds(120));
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
            case PROJECTION_APPLY -> "MEDIA_LIFECYCLE_PROJECTION";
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
