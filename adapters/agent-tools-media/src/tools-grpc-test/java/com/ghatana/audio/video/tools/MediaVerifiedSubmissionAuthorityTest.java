package com.ghatana.audio.video.tools;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.toolruntime.grpc.GrpcServerAuthorization;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.Status;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaVerifiedSubmissionAuthorityTest {
    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
    private static final String SCOPE = "media.operation.job.submit.v1";
    private static final VerifiedIdentity ID = new VerifiedIdentity("issuer", "subject", "tenant", NOW,
            AssuranceSource.OIDC_VERIFIED);
    private static final GrpcServerAuthorization.Allowed ALLOWED = new GrpcServerAuthorization.Allowed(
            ID.principalId(), "decision", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64));

    @Test void currentMembershipAndExactVerifiedDecisionAreRequired() {
        var gateway = mock(IdentityContinuationGateway.class);
        when(gateway.isEnabled()).thenReturn(true);
        var granted = new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                AuthGatewayClient.MembershipDecision.ALLOWED, "revision", List.of(SCOPE), NOW, NOW.plusSeconds(60));
        when(gateway.resolveMembership(any(), eq("user-token"), eq("tenant"))).thenReturn(Optional.of(granted));
        var authority = new MediaVerifiedSubmissionAuthority(token -> "user-token".equals(token)
                ? Optional.of(ID) : Optional.empty(), gateway, (identity, invocation, agent, tool) -> {
                    assertThat(identity).isEqualTo(ID);
                    assertThat(List.of(invocation, agent, tool)).containsExactly("call", "agent", "tool");
                    return Optional.of("server-workspace");
                }, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(authority.current(ALLOWED, "tenant", "call", "agent", "tool")).isEmpty();
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer user-token");
        var result = new AtomicReference<Optional<MediaJobSubmissionContext>>();
        @SuppressWarnings("unchecked") var call = (ServerCall<Object, Object>) mock(ServerCall.class);
        authority.interceptCall(call, headers, (ignored, ignoredHeaders) -> {
            result.set(authority.current(ALLOWED, "tenant", "call", "agent", "tool"));
            assertThat(authority.current(ALLOWED, "other-tenant", "call", "agent", "tool")).isEmpty();
            var other = new GrpcServerAuthorization.Allowed("other", "decision", ALLOWED.policyFingerprint(),
                    ALLOWED.authorizationContextFingerprint());
            assertThat(authority.current(other, "tenant", "call", "agent", "tool")).isEmpty();
            when(gateway.resolveMembership(any(), eq("user-token"), eq("tenant"))).thenReturn(Optional.of(
                    new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                            AuthGatewayClient.MembershipDecision.DENIED, null, List.of(), null, null)));
            assertThat(authority.current(ALLOWED, "tenant", "call", "agent", "tool")).isEmpty();
            when(gateway.resolveMembership(any(), eq("user-token"), eq("tenant"))).thenReturn(Optional.of(
                    new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                            AuthGatewayClient.MembershipDecision.ALLOWED, "revision", List.of("other.scope"),
                            NOW, NOW.plusSeconds(60))));
            assertThat(authority.current(ALLOWED, "tenant", "call", "agent", "tool")).isEmpty();
            when(gateway.resolveMembership(any(), eq("user-token"), eq("tenant"))).thenReturn(Optional.of(
                    new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                            AuthGatewayClient.MembershipDecision.ALLOWED, "revision", List.of(SCOPE),
                            NOW.minusSeconds(60), NOW.plusSeconds(60))));
            assertThat(authority.current(ALLOWED, "tenant", "call", "agent", "tool")).isEmpty();
            return new ServerCall.Listener<>() { };
        });
        assertThat(result.get()).isPresent();
        assertThat(result.get().orElseThrow().workspaceId()).isEqualTo("server-workspace");
        assertThat(result.get().orElseThrow().userBearerToken()).isEqualTo("user-token");
        verify(gateway, times(4)).resolveMembership(
                new AuthGatewayClient.WorkspaceMembershipResolveRequest("server-workspace", List.of(SCOPE)),
                "user-token", "tenant");
        verify(call, never()).close(any(), any());
        assertThat(authority.current(ALLOWED, "tenant", "call", "agent", "tool")).isEmpty();
    }

    @Test void missingDuplicateAndUnverifiedBearerNeverReachWorkspaceAuthority() {
        var gateway = mock(IdentityContinuationGateway.class);
        var authority = new MediaVerifiedSubmissionAuthority(token -> Optional.empty(), gateway,
                (identity, invocation, agent, tool) -> { throw new AssertionError("unexpected selection"); },
                Clock.fixed(NOW, ZoneOffset.UTC));
        @SuppressWarnings("unchecked") var call = (ServerCall<Object, Object>) mock(ServerCall.class);
        var key = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
        var missing = new Metadata();
        authority.interceptCall(call, missing, (c, h) -> { throw new AssertionError(); });
        var duplicate = new Metadata();
        duplicate.put(key, "Bearer first");
        duplicate.put(key, "Bearer second");
        authority.interceptCall(call, duplicate, (c, h) -> { throw new AssertionError(); });
        var invalid = new Metadata();
        invalid.put(key, "Bearer invalid");
        authority.interceptCall(call, invalid, (c, h) -> { throw new AssertionError(); });
        verify(call, times(3)).close(argThat(status -> status.getCode() == Status.Code.UNAUTHENTICATED), any());
        verifyNoInteractions(gateway);
    }
}
