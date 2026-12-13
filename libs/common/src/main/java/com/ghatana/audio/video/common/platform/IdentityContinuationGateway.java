package com.ghatana.audio.video.common.platform;

import java.util.Optional;
import java.time.Duration;

/** Narrow port for current Shared identity-continuation operations. */
public interface IdentityContinuationGateway {
    boolean isEnabled();

    Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
            AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearerToken, String tenantId);

    /** Deadline-specific membership check; implementations that cannot honor the timeout fail closed. */
    default Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> resolveMembership(
            AuthGatewayClient.WorkspaceMembershipResolveRequest request, String bearerToken, String tenantId,
            Duration timeout) {
        return Optional.empty();
    }

    Optional<AuthGatewayClient.ContinuationChallenge> createContinuation(
            AuthGatewayClient.ContinuationCreateRequest request);

    Optional<AuthGatewayClient.ContinuationOutcome> completeContinuation(
            String continuationId, String requestId, String nonce, String bearerToken, String tenantId);

    Optional<AuthGatewayClient.ContinuationOutcome> readContinuation(
            String continuationId, String bearerToken, String tenantId);
}
