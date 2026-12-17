/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentityPort;
import com.ghatana.toolruntime.grpc.GrpcServerAuthorization;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Authenticates the invoking user and checks the selected workspace with Shared for each RPC. */
public final class MediaVerifiedSubmissionAuthority implements ServerInterceptor,
        MediaAgentGrpcService.SubmissionAuthority {
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final String SUBMIT_SCOPE = "media.operation.job.submit.v1";
    private static final Duration MAX_AGE = Duration.ofSeconds(30);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(5);

    /** Server-owned workspace selection. Implementations must not trust tool input or workspace headers. */
    @FunctionalInterface
    public interface WorkspaceSelection {
        Optional<String> select(VerifiedIdentity identity, String invocationId, String callerAgentId, String toolId);

        /** Exact server configuration for deployments with a fixed workspace per user, agent and tool. */
        static WorkspaceSelection exactBindings(Map<WorkspaceBinding, String> configured) {
            Map<WorkspaceBinding, String> bindings = Map.copyOf(configured);
            return (identity, invocation, agent, tool) -> Optional.ofNullable(bindings.get(
                    new WorkspaceBinding(identity.tenantId(), identity.principalId(), agent, tool)));
        }
    }

    /** Server-owned selection key. A binding selects a workspace and never grants membership. */
    public record WorkspaceBinding(String tenantId, String principalId, String callerAgentId, String toolId) {
        public WorkspaceBinding {
            for (String value : List.of(tenantId, principalId, callerAgentId, toolId)) {
                if (value.isBlank() || !value.equals(value.strip()) || value.length() > 512
                        || value.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("invalid workspace binding");
                }
            }
        }
    }

    private record Caller(VerifiedIdentity identity, String bearer) {
        @Override public String toString() { return "Caller[redacted]"; }
    }

    private final Context.Key<Caller> callerKey = Context.key("media-verified-submission-caller");
    private final VerifiedIdentityPort identities;
    private final IdentityContinuationGateway memberships;
    private final WorkspaceSelection workspaces;
    private final Clock clock;

    // The bearer is verified by the outer interceptor. No request header supplies this identity.
    Optional<VerifiedIdentity> currentIdentity() {
        Caller caller = callerKey.get();
        return caller == null ? Optional.empty() : Optional.of(caller.identity());
    }

    public MediaVerifiedSubmissionAuthority(VerifiedIdentityPort identities, IdentityContinuationGateway memberships,
            WorkspaceSelection workspaces, Clock clock) {
        this.identities = Objects.requireNonNull(identities);
        this.memberships = Objects.requireNonNull(memberships);
        this.workspaces = Objects.requireNonNull(workspaces);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        Iterable<String> values = headers.getAll(AUTHORIZATION);
        String authorization = null;
        if (values != null) {
            for (String value : values) {
                if (authorization != null) return reject(call);
                authorization = value;
            }
        }
        if (authorization == null || !authorization.startsWith("Bearer ")) return reject(call);
        String bearer = authorization.substring(7);
        if (bearer.isEmpty() || bearer.length() > 16_384
                || bearer.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) return reject(call);
        final VerifiedIdentity identity;
        try {
            identity = identities.verify(bearer).orElse(null);
        } catch (RuntimeException unavailable) {
            call.close(Status.UNAVAILABLE.withDescription("MEDIA_IDENTITY_UNAVAILABLE"), new Metadata());
            return new ServerCall.Listener<>() { };
        }
        if (identity == null || !identity.idpVerified()) return reject(call);
        return Contexts.interceptCall(Context.current().withValue(callerKey, new Caller(identity, bearer)), call, headers, next);
    }

    @Override
    public Optional<MediaJobSubmissionContext> current(GrpcServerAuthorization.Allowed decision, String tenant,
            String invocation, String callerAgent, String toolId) {
        Caller caller = callerKey.get();
        if (caller == null || decision == null || !caller.identity().tenantId().equals(tenant)
                || !caller.identity().principalId().equals(decision.principalId()) || !memberships.isEnabled()) {
            return Optional.empty();
        }
        try {
            String workspace = workspaces.select(caller.identity(), invocation, callerAgent, toolId).orElse(null);
            if (workspace == null || workspace.isBlank() || !workspace.equals(workspace.strip())
                    || workspace.length() > 128 || workspace.chars().anyMatch(Character::isISOControl)) return Optional.empty();
            var request = new AuthGatewayClient.WorkspaceMembershipResolveRequest(workspace, List.of(SUBMIT_SCOPE));
            Instant started = clock.instant();
            var result = memberships.resolveMembership(request, caller.bearer(), tenant).orElse(null);
            Instant now = clock.instant();
            if (result == null || result.decision() != AuthGatewayClient.MembershipDecision.ALLOWED
                    || !result.grantedScopes().contains(SUBMIT_SCOPE)
                    || result.membershipRevision() == null || result.membershipRevision().isBlank()
                    || result.checkedAt() == null || result.checkedAt().isBefore(started.minus(CLOCK_SKEW))
                    || result.checkedAt().isAfter(now.plus(CLOCK_SKEW))
                    || result.checkedAt().plus(MAX_AGE).isBefore(now)
                    || result.membershipExpiresAt() == null || !result.membershipExpiresAt().isAfter(now)) {
                return Optional.empty();
            }
            return Optional.of(new MediaJobSubmissionContext(workspace, caller.bearer()));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static <ReqT, RespT> ServerCall.Listener<ReqT> reject(ServerCall<ReqT, RespT> call) {
        call.close(Status.UNAUTHENTICATED.withDescription("MEDIA_VERIFIED_BEARER_REQUIRED"), new Metadata());
        return new ServerCall.Listener<>() { };
    }
}
