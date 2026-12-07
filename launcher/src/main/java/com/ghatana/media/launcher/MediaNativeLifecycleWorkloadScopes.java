package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.launcher.oidc.OidcAccessTokenVerifier;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Resolves one exact, current Shared membership for one native lifecycle workload operation. */
final class MediaNativeLifecycleWorkloadScopes {
    private static final List<Operation> SUPPORTED_OPERATIONS = List.of(
            Operation.FEED_READ,
            Operation.CHECKPOINT_READ,
            Operation.PROJECTION_APPLY,
            Operation.CHECKPOINT_ACK,
            Operation.TERMINAL_JOB_READBACK);
    private static final Duration MAX_CHECK_AGE = Duration.ofSeconds(30);
    private static final Duration ALLOWED_CLOCK_SKEW = Duration.ofSeconds(5);

    private final IdentityContinuationGateway gateway;
    private final OidcAccessTokenVerifier verifier;
    private final Clock clock;

    MediaNativeLifecycleWorkloadScopes(
            IdentityContinuationGateway gateway,
            OidcAccessTokenVerifier verifier,
            Clock clock) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Availability is configuration state only; this does not cache an identity or a membership decision. */
    boolean ready() {
        try {
            return gateway.isEnabled();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Verifies the supplied bearer and performs one fresh Shared lookup for the exact operation and workspace. */
    ResolvedScope resolve(String bearerToken, String workspaceId, Operation operation) {
        if (!ready()) {
            throw unavailable("Shared workload membership is unavailable");
        }
        if (bearerToken == null || bearerToken.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            throw new FeedException(Failure.INVALID_REQUEST,
                    "workload credential and exact workspace are required");
        }
        if (operation == null || !SUPPORTED_OPERATIONS.contains(operation)) {
            throw new FeedException(Failure.INVALID_REQUEST, "lifecycle workload operation is unsupported");
        }

        final OidcAccessTokenVerifier.Result verified;
        try {
            verified = verifier.verifyToken(bearerToken);
        } catch (RuntimeException unavailable) {
            throw unavailable("workload identity verification is unavailable");
        }
        if (verified == null || verified.status() == OidcAccessTokenVerifier.Status.UNAVAILABLE) {
            throw unavailable("workload identity verification is unavailable");
        }
        if (!verified.verified()) {
            throw new FeedException(Failure.FORBIDDEN, "a verified OIDC workload token is required");
        }

        VerifiedIdentity identity = verified.identity();
        Long identityEpoch = verified.identityEpoch();
        if (identity == null || !identity.idpVerified() || identity.tenantId().isBlank()
                || identity.principalId().isBlank() || identityEpoch == null || identityEpoch < 0) {
            throw unavailable("verified workload identity is incomplete");
        }

        final AuthGatewayClient.WorkspaceMembershipResolveRequest request;
        try {
            request = new AuthGatewayClient.WorkspaceMembershipResolveRequest(
                    workspaceId, List.of(operation.membershipScope()));
        } catch (IllegalArgumentException invalid) {
            throw new FeedException(Failure.INVALID_REQUEST, "exact workload workspace is invalid");
        }

        Instant startedAt = clock.instant();
        final Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> result;
        try {
            result = gateway.resolveMembership(request, bearerToken, identity.tenantId());
        } catch (RuntimeException unavailable) {
            throw unavailable("current Shared workload membership is unavailable");
        }
        if (result == null || result.isEmpty()) {
            throw unavailable("current Shared workload membership is unavailable");
        }

        AuthGatewayClient.WorkspaceMembershipResolutionOutcome membership = result.orElseThrow();
        if (membership.decision() == AuthGatewayClient.MembershipDecision.DENIED) {
            throw new FeedException(Failure.FORBIDDEN, "current workload membership is denied");
        }
        if (membership.decision() != AuthGatewayClient.MembershipDecision.ALLOWED) {
            throw unavailable("current Shared workload membership is indeterminate");
        }
        Instant now = clock.instant();
        if (!membership.grantedScopes().contains(operation.membershipScope())
                || membership.membershipRevision() == null || membership.membershipRevision().isBlank()
                || membership.checkedAt() == null
                || membership.checkedAt().isBefore(startedAt.minus(ALLOWED_CLOCK_SKEW))
                || membership.checkedAt().isAfter(now.plus(ALLOWED_CLOCK_SKEW))
                || membership.checkedAt().plus(MAX_CHECK_AGE).isBefore(now)
                || membership.membershipExpiresAt() == null
                || !membership.membershipExpiresAt().isAfter(now)) {
            throw unavailable("Shared workload membership evidence is stale or mismatched");
        }

        Scope scope = new Scope(identity.toAuthenticatedPrincipal(), identityEpoch, workspaceId,
                operation.membershipScope(), membership.membershipRevision(), membership.checkedAt(),
                membership.membershipExpiresAt());
        return new ResolvedScope(new WorkloadIdentity(identity.tenantId(), identity.principalId()), scope);
    }

    private static FeedException unavailable(String message) {
        return new FeedException(Failure.UNAVAILABLE, message);
    }

    record WorkloadIdentity(String tenantId, String principalId) {
        WorkloadIdentity {
            Objects.requireNonNull(tenantId, "tenantId");
            Objects.requireNonNull(principalId, "principalId");
        }
    }

    /** Immutable, token-free result for one operation-specific current membership lookup. */
    record ResolvedScope(WorkloadIdentity identity, Scope scope) {
        ResolvedScope {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(scope, "scope");
            if (!identity.tenantId().equals(scope.tenantId())
                    || !identity.principalId().equals(scope.principalId())) {
                throw new IllegalArgumentException("resolved scope must bind its verified workload identity");
            }
        }

        @Override public String toString() { return "ResolvedScope[scope=" + scope.operationScope() + "]"; }
    }
}
