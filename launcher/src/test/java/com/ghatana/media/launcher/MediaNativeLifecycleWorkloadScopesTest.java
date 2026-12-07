package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.launcher.oidc.OidcConfig;
import com.ghatana.media.launcher.oidc.OidcJwksCache;
import com.ghatana.media.launcher.oidc.OidcTestSupport;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleWorkloadScopesTest {
    private static final String TENANT = "tenant-a";
    private static final String WORKSPACE = "workspace-a";
    private static final Instant NOW = OidcTestSupport.NOW;
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private RSAKey signingKey;
    private OidcAccessTokenVerifier verifier;
    private String accessToken;
    private MembershipGateway gateway;
    private MediaNativeLifecycleWorkloadScopes workloadScopes;

    @BeforeEach
    void setUp() {
        signingKey = OidcTestSupport.rsa("workload-key");
        var config = OidcConfig.of(OidcTestSupport.ISSUER, OidcTestSupport.AUDIENCE, null);
        var idp = new OidcTestSupport.FakeIdp(OidcTestSupport.jwks(signingKey.toPublicJWK()));
        verifier = new OidcAccessTokenVerifier(config, new OidcJwksCache(config, idp, CLOCK), CLOCK);
        accessToken = token("media-lifecycle-worker", TENANT, NOW);
        gateway = new MembershipGateway();
        workloadScopes = new MediaNativeLifecycleWorkloadScopes(gateway, verifier, CLOCK);
    }

    @Test
    void resolvesOneExactScopePerOperationForTheVerifiedWorkload() {
        List<Operation> operations = List.of(Operation.FEED_READ, Operation.CHECKPOINT_READ,
                Operation.PROJECTION_APPLY, Operation.CHECKPOINT_ACK, Operation.TERMINAL_JOB_READBACK);
        String principalId = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                OidcTestSupport.ISSUER, "media-lifecycle-worker");

        for (Operation operation : operations) {
            MediaNativeLifecycleWorkloadScopes.ResolvedScope resolved =
                    workloadScopes.resolve(accessToken, WORKSPACE, operation);
            Scope scope = resolved.scope();

            assertThat(gateway.requests.getLast().workspaceId()).isEqualTo(WORKSPACE);
            assertThat(gateway.requests.getLast().requestedScopes())
                    .containsExactly(operation.membershipScope());
            assertThat(resolved.identity().tenantId()).isEqualTo(TENANT);
            assertThat(resolved.identity().principalId()).isEqualTo(principalId);
            assertThat(scope.tenantId()).isEqualTo(TENANT);
            assertThat(scope.principalId()).isEqualTo(principalId);
            assertThat(scope.workspaceId()).isEqualTo(WORKSPACE);
            assertThat(scope.identityEpoch()).isEqualTo(NOW.getEpochSecond());
            assertThat(scope.membershipRevision()).isEqualTo("revision-7");
            assertThat(scope.checkedAt()).isEqualTo(NOW);
            assertThat(scope.membershipExpiresAt()).isEqualTo(NOW.plusSeconds(120));
            assertThat(scope.operationScope()).isEqualTo(operation.membershipScope());
            assertThat(resolved.toString()).doesNotContain(accessToken, "media-lifecycle-worker", TENANT, WORKSPACE);
        }
        assertThat(gateway.requests).hasSize(operations.size());
        assertThat(gateway.bearerTokens).containsOnly(accessToken);
        assertThat(gateway.tenantIds).containsOnly(TENANT);
    }

    @Test
    void rejectedWorkloadTokenDoesNotCallShared() {
        assertFailure(Failure.FORBIDDEN,
                () -> workloadScopes.resolve("not-a-jwt", WORKSPACE, Operation.FEED_READ));

        assertThat(gateway.requests).isEmpty();
    }

    @Test
    void identityWithoutIssueTimeCannotProduceAWorkspaceScope() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(OidcTestSupport.ISSUER)
                .audience(OidcTestSupport.AUDIENCE)
                .subject("media-lifecycle-worker")
                .expirationTime(java.util.Date.from(NOW.plusSeconds(120)))
                .claim("typ", "Bearer")
                .claim("tenant_id", TENANT)
                .build();
        String tokenWithoutIssueTime = OidcTestSupport.signRs256(signingKey, claims);

        assertFailure(Failure.UNAVAILABLE,
                () -> workloadScopes.resolve(tokenWithoutIssueTime, WORKSPACE, Operation.FEED_READ));

        assertThat(gateway.requests).isEmpty();
    }

    @Test
    void disabledGatewayStopsBeforeTokenVerificationOrLookup() {
        gateway.enabled = false;

        assertFailure(Failure.UNAVAILABLE,
                () -> workloadScopes.resolve(accessToken, WORKSPACE, Operation.FEED_READ));

        assertThat(gateway.requests).isEmpty();
    }

    @Test
    void deniedUnknownAndUnavailableSharedResultsNeverProduceScopes() {
        gateway.outcome = outcome(AuthGatewayClient.MembershipDecision.DENIED, List.of(), NOW, NOW, null);
        assertFailure(Failure.FORBIDDEN,
                () -> workloadScopes.resolve(accessToken, WORKSPACE, Operation.FEED_READ));

        gateway.outcome = outcome(AuthGatewayClient.MembershipDecision.UNKNOWN, List.of(), NOW, NOW, null);
        assertFailure(Failure.UNAVAILABLE,
                () -> workloadScopes.resolve(accessToken, WORKSPACE, Operation.FEED_READ));

        gateway.outcome = outcome(AuthGatewayClient.MembershipDecision.UNAVAILABLE, List.of(), NOW, NOW, null);
        assertFailure(Failure.UNAVAILABLE,
                () -> workloadScopes.resolve(accessToken, WORKSPACE, Operation.FEED_READ));
    }

    @Test
    void staleOrMismatchedAllowedMembershipNeverProducesScopes() {
        String checkpointScope = Operation.CHECKPOINT_READ.membershipScope();
        gateway.outcome = outcome(AuthGatewayClient.MembershipDecision.ALLOWED,
                List.of(checkpointScope), NOW.minusSeconds(31), NOW.plusSeconds(60), "revision-7");
        assertFailure(Failure.UNAVAILABLE,
                () -> workloadScopes.resolve(accessToken, WORKSPACE, Operation.CHECKPOINT_READ));

        gateway.outcome = outcome(AuthGatewayClient.MembershipDecision.ALLOWED,
                List.of(Operation.FEED_READ.membershipScope()), NOW, NOW.plusSeconds(60), "revision-7");
        assertFailure(Failure.UNAVAILABLE,
                () -> workloadScopes.resolve(accessToken, WORKSPACE, Operation.CHECKPOINT_READ));

        gateway.outcome = outcome(AuthGatewayClient.MembershipDecision.ALLOWED,
                List.of(checkpointScope), NOW.minusSeconds(10), NOW, "revision-7");
        assertFailure(Failure.UNAVAILABLE,
                () -> workloadScopes.resolve(accessToken, WORKSPACE, Operation.CHECKPOINT_READ));
    }

    @Test
    void extraSharedGrantsAreIgnoredAndOnlyTheRequestedOperationIsReturned() {
        MediaNativeLifecycleWorkloadScopes.ResolvedScope resolved =
                workloadScopes.resolve(accessToken, WORKSPACE, Operation.TERMINAL_JOB_READBACK);

        assertThat(gateway.requests.getFirst().requestedScopes())
                .containsExactly(Operation.TERMINAL_JOB_READBACK.membershipScope());
        assertThat(resolved.scope().operationScope())
                .isEqualTo(Operation.TERMINAL_JOB_READBACK.membershipScope());
    }

    @Test
    void nullOperationCannotProduceAWorkspaceScope() {
        assertFailure(Failure.INVALID_REQUEST, () -> workloadScopes.resolve(accessToken, WORKSPACE, null));
        assertThat(gateway.requests).isEmpty();
    }

    private String token(String subject, String tenant, Instant issuedAt) {
        return OidcTestSupport.signRs256(signingKey, OidcTestSupport.claims(issuedAt)
                .subject(subject)
                .claim("tenant_id", tenant)
                .build());
    }

    private void assertFailure(Failure expected, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(expected));
    }

    private static List<String> requiredScopes() {
        return List.of(Operation.FEED_READ.membershipScope(), Operation.CHECKPOINT_READ.membershipScope(),
                Operation.PROJECTION_APPLY.membershipScope(), Operation.CHECKPOINT_ACK.membershipScope(),
                Operation.TERMINAL_JOB_READBACK.membershipScope());
    }

    private static AuthGatewayClient.WorkspaceMembershipResolutionOutcome outcome(
            AuthGatewayClient.MembershipDecision decision,
            List<String> scopes,
            Instant checkedAt,
            Instant expiresAt,
            String revision) {
        if (decision != AuthGatewayClient.MembershipDecision.ALLOWED) {
            return new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                    decision, null, List.of(), null, null);
        }
        return new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(decision, revision, scopes, checkedAt, expiresAt);
    }

    private static final class MembershipGateway implements IdentityContinuationGateway {
        private boolean enabled = true;
        private final java.util.ArrayList<AuthGatewayClient.WorkspaceMembershipResolveRequest> requests =
                new java.util.ArrayList<>();
        private final java.util.ArrayList<String> bearerTokens = new java.util.ArrayList<>();
        private final java.util.ArrayList<String> tenantIds = new java.util.ArrayList<>();
        private AuthGatewayClient.WorkspaceMembershipResolutionOutcome outcome = outcome(
                AuthGatewayClient.MembershipDecision.ALLOWED, requiredScopes(), NOW, NOW.plusSeconds(120), "revision-7");

        @Override public boolean isEnabled() { return enabled; }

        @Override
        public Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
                AuthGatewayClient.WorkspaceMembershipResolveRequest request,
                String bearerToken,
                String tenantId) {
            requests.add(request);
            bearerTokens.add(bearerToken);
            tenantIds.add(tenantId);
            return Optional.ofNullable(outcome);
        }

        @Override public Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
                AuthGatewayClient.ContinuationCreateRequest request) { return Optional.empty(); }

        @Override public Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
                String continuationId, String requestId, String nonce, String bearerToken, String tenantId) {
            return Optional.empty();
        }

        @Override public Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
                String continuationId, String bearerToken, String tenantId) { return Optional.empty(); }
    }
}
