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
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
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
    void serviceDiscoveryRequiresOneHealthyProvider(@TempDir Path directory) throws Exception {
        Path registrations = directory.resolve("META-INF/services").resolve(PolicyEngine.class.getName());
        Files.createDirectories(registrations.getParent());
        Thread caller = Thread.currentThread();
        ClassLoader original = caller.getContextClassLoader();
        try (var installed = new URLClassLoader(new URL[]{directory.toUri().toURL()}, original)) {
            caller.setContextClassLoader(installed);
            Files.writeString(registrations, InstalledEngine.class.getName());
            assertThat(PostgresqlMediaNativeLifecyclePolicy.discoverPolicyEngine()).isInstanceOf(InstalledEngine.class);
            Files.writeString(registrations, InstalledEngine.class.getName() + "\n" + BrokenEngine.class.getName());
            assertThat(PostgresqlMediaNativeLifecyclePolicy.discoverPolicyEngine()).isNull();
            Files.writeString(registrations, BrokenEngine.class.getName());
            assertThat(PostgresqlMediaNativeLifecyclePolicy.discoverPolicyEngine()).isNull();
        } finally {
            caller.setContextClassLoader(original);
        }
    }

    @Test
    void authoritativeAllowBindsEveryOperationToVerifiedScopeAndExactTarget() {
        for (Operation operation : Operation.values()) {
            AtomicReference<PolicyEvaluationRequest> observed = new AtomicReference<>();
            FakePolicyEngine engine = new FakePolicyEngine(request -> {
                observed.set(request);
                return decision(request, PolicyDecisionOutcome.ALLOW, requestContext(request), null);
            });
            PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(engine);

            AuthorizationDecision authorization = policy.authorize(operation, SCOPE, TARGET);

            assertThat(authorization.status()).isEqualTo(AuthorizationStatus.ALLOW);
            assertThat(authorization.decisionId()).isEqualTo("decision-fixture");
            PolicyEvaluationRequest request = observed.get();
            assertThat(request).isNotNull();
            assertThat(request.tenantId()).isEqualTo(TENANT);
            assertThat(request.principalId()).isEqualTo(PRINCIPAL);
            assertThat(request.targetId()).isEqualTo(TARGET);
            assertThat(request.actionClass()).isEqualTo(
                    operation == Operation.CHECKPOINT_ACK ? "WRITE_REVERSIBLE" : "READ");
            assertThat(request.targetType()).isEqualTo(targetType(operation));
            assertThat(request.attributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operation", operation.operationId(),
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
        PostgresqlMediaNativeLifecyclePolicy policy = new PostgresqlMediaNativeLifecyclePolicy(engine);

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
        AuthorizationDecision stale = new PostgresqlMediaNativeLifecyclePolicy(staleEngine)
                .authorize(Operation.CHECKPOINT_ACK, SCOPE, TARGET);
        assertThat(stale.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(stale.decisionId()).isEmpty();

        FakePolicyEngine mismatchedEngine = new FakePolicyEngine(request ->
                decision(request, PolicyDecisionOutcome.ALLOW, contextWithTarget(request, "other-target"), null));
        AuthorizationDecision mismatched = new PostgresqlMediaNativeLifecyclePolicy(mismatchedEngine)
                .authorize(Operation.TERMINAL_JOB_READBACK, SCOPE, TARGET);
        assertThat(mismatched.status()).isEqualTo(AuthorizationStatus.UNAVAILABLE);
        assertThat(mismatched.decisionId()).isEmpty();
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
            Instant decidedAt,
            Instant expiresAt) {
        boolean allowed = outcome == PolicyDecisionOutcome.ALLOW;
        return new PolicyDecisionRecord(
                "decision-fixture", outcome,
                List.of("media-lifecycle-policy:v1"),
                List.of(allowed ? "allow-exact-operation" : "deny-exact-operation"),
                List.of("source-bound test policy decision"), context, decidedAt, expiresAt,
                "media-lifecycle-policy-v1",
                List.of(allowed ? PolicyReasonCode.POLICY_ALLOWED : PolicyReasonCode.POLICY_DENIED));
    }

    private static String targetType(Operation operation) {
        return switch (operation) {
            case FEED_READ -> "MEDIA_LIFECYCLE_FEED";
            case CHECKPOINT_READ, CHECKPOINT_ACK -> "MEDIA_LIFECYCLE_CHECKPOINT";
            case TERMINAL_JOB_READBACK -> "MEDIA_JOB";
        };
    }

    public static final class InstalledEngine extends FakePolicyEngine {
        public InstalledEngine() { super(request -> { throw new AssertionError("discovery must not evaluate policies"); }); }
    }

    public static final class BrokenEngine extends FakePolicyEngine {
        public BrokenEngine() {
            super(request -> { throw new AssertionError("discovery must not evaluate policies"); });
            throw new IllegalStateException("fixture provider could not initialize");
        }
    }

    private static class FakePolicyEngine implements PolicyEngine {
        private final Function<PolicyEvaluationRequest, PolicyDecisionRecord> evaluator;
        private FakePolicyEngine(Function<PolicyEvaluationRequest, PolicyDecisionRecord> evaluator) {
            this.evaluator = evaluator;
        }
        @Override public CompletionStage<PolicyDecisionRecord> evaluate(PolicyEvaluationRequest request) {
            return CompletableFuture.completedFuture(evaluator.apply(request));
        }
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
