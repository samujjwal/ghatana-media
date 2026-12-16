package com.ghatana.audio.video.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import com.ghatana.toolruntime.grpc.GrpcServerAuthorization;
import com.ghatana.toolruntime.grpc.GrpcToolTransportPolicy;
import com.ghatana.toolruntime.grpc.proto.ToolInvokeRequest;
import com.ghatana.toolruntime.grpc.proto.ToolTransportServiceGrpc;
import com.ghatana.tools.testing.EventloopTestBase;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import io.activej.promise.Promise;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaAgentGrpcServiceTest extends EventloopTestBase {
    @Override protected boolean breakOnFatalError() { return false; }

    @Test void verifiedDecisionBindsWorkspaceAndBearerOnRealToolsPath(@TempDir Path dir) throws Exception {
        exercise(dir, false);
    }

    @Test void sharedMembershipAndVerifiedBearerBindRealToolsSubmission(@TempDir Path dir) throws Exception {
        exercise(dir, true);
    }

    private void exercise(Path dir, boolean sharedAuthority) throws Exception {
        var approval = mock(ApprovalGateway.class);
        var monitor = mock(ToolExecutionMonitor.class);
        var policy = mock(ToolPolicyEvaluator.class);
        when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean())).thenReturn(Promise.complete());
        when(policy.evaluateTyped(any(), any())).thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        when(approval.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));

        var identity = new VerifiedIdentity("issuer", "subject", "tenant", Instant.now(), AssuranceSource.OIDC_VERIFIED);
        var allowed = new GrpcServerAuthorization.Allowed(identity.principalId(), "decision-1",
                "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64));
        var decision = new AtomicReference<GrpcServerAuthorization.Decision>(allowed);
        var submission = new AtomicReference<>(new MediaJobSubmissionContext("trusted-workspace", "verified-token"));
        var port = new MediaAgentToolHostTest.RefusingPort();
        var ledger = new FileInvocationLedger(dir.resolve("claims"), KeyGenerator.getInstance("AES").generateKey(),
                Duration.ofMinutes(5), Clock.systemUTC());
        try (var tools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
            var gateway = mock(IdentityContinuationGateway.class);
            when(gateway.isEnabled()).thenReturn(true);
            var now = Instant.now();
            when(gateway.resolveMembership(any(), eq("verified-token"), eq("tenant"))).thenReturn(Optional.of(
                    new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                            AuthGatewayClient.MembershipDecision.ALLOWED, "revision",
                            List.of("media.operation.job.submit.v1"), now, now.plusSeconds(60))));
            var verifiedAuthority = new MediaVerifiedSubmissionAuthority(
                    token -> "verified-token".equals(token) && "verified-token".equals(submission.get().userBearerToken())
                            ? Optional.of(identity) : Optional.empty(), gateway,
                    MediaVerifiedSubmissionAuthority.WorkspaceSelection.exactBindings(Map.of(
                            new MediaVerifiedSubmissionAuthority.WorkspaceBinding("tenant", identity.principalId(), "agent",
                                    AudioVideoToolHandlerFactory.TOOL_ID_STT), "trusted-workspace")), Clock.systemUTC());
            var service = sharedAuthority
                    ? MediaAgentGrpcService.installVerified(tools, MediaAgentToolHostTest.contracts(),
                            new MediaToolJobBridge(port, "dev"), ledger, (principal, req) -> req.callerAgentId().equals("agent"),
                            (e, c, p) -> Optional.empty(), (e, c, p) -> Optional.empty(),
                            (envelope, metadata) -> decision.get(),
                            token -> "verified-token".equals(token) ? Optional.of(identity) : Optional.empty(),
                            verifiedAuthority, GrpcToolTransportPolicy.secureDefaults())
                    : MediaAgentGrpcService.install(tools, MediaAgentToolHostTest.contracts(),
                    new MediaToolJobBridge(port, "dev"), ledger, (principal, req) -> req.callerAgentId().equals("agent"),
                    (e, c, p) -> Optional.empty(), (e, c, p) -> Optional.empty(),
                    (envelope, metadata) -> decision.get(),
                    token -> "verified-token".equals(token) ? Optional.of(identity) : Optional.empty(),
                    (verified, tenant, invocation, agent, tool) -> {
                        assertThat(verified).isEqualTo(decision.get());
                        assertThat(tenant).isEqualTo("tenant");
                        assertThat(invocation).isEqualTo("call-1");
                        return Optional.of(submission.get());
                    }, GrpcToolTransportPolicy.secureDefaults());
            String name = InProcessServerBuilder.generateName();
            var server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
            var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
            try {
                var headers = new Metadata();
                headers.put(key("protocol-version"), GrpcToolTransportPolicy.PROTOCOL_V2);
                headers.put(key("invocation-id"), "call-1");
                headers.put(key("tenant-id"), "tenant");
                headers.put(key("workspace-id"), "untrusted-workspace");
                if (sharedAuthority) headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                        "Bearer verified-token");
                var client = ToolTransportServiceGrpc.newBlockingStub(channel)
                        .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                        .withDeadlineAfter(8, TimeUnit.SECONDS);
                var request = ToolInvokeRequest.newBuilder()
                        .setProtocolVersion(GrpcToolTransportPolicy.PROTOCOL_V2)
                        .setInvocationId("call-1").setTenantId("tenant").setCallerAgentId("agent")
                        .setCallerReleaseId("release").setToolId(AudioVideoToolHandlerFactory.TOOL_ID_STT)
                        .setActionClass("CALL_EXTERNAL").setToolVersion("1.0.0").setRequestSchemaVersion("1.0")
                        .setRequestedAt(Timestamp.newBuilder().setSeconds(Instant.now().getEpochSecond()))
                        .setInputJson(ByteString.copyFromUtf8("{\"audioSource\":{\"mediaArtifactId\":\"audio-source\"},"
                                + "\"sourceArtifactVersion\":\"sha256:" + "a".repeat(64) + "\"}")).build();
                runPromise(() -> {
                    var first = client.invoke(request);
                    assertThat(first.getFailureCode()).isNotEmpty();
                    assertThat(port.principals).containsExactly(identity.toAuthenticatedPrincipal());
                    assertThat(port.contexts).hasSize(1);
                    assertThat(port.contexts.getFirst().workspaceId()).isEqualTo(submission.get().workspaceId());
                    assertThat(port.contexts.getFirst().userBearerToken()).isEqualTo("verified-token");
                    // A replay may be refused by Tools or the Media ledger, but cannot dispatch again.
                    var replay = client.invoke(request);
                    assertThat(replay.getStatusValue()).isNotEqualTo(1);
                    assertThat(replay.getFailureCode()).isNotEmpty();
                    submission.set(new MediaJobSubmissionContext("trusted-workspace", "invalid-token"));
                    assertThatThrownBy(() -> client.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining(sharedAuthority ? "UNAUTHENTICATED" : "PERMISSION_DENIED");
                    submission.set(new MediaJobSubmissionContext("trusted-workspace", "verified-token"));
                    decision.set(new GrpcServerAuthorization.Allowed("different", "decision-2",
                            allowed.policyFingerprint(), allowed.authorizationContextFingerprint()));
                    assertThatThrownBy(() -> client.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining("PERMISSION_DENIED");
                    decision.set(new GrpcServerAuthorization.Denied("REVOKED"));
                    assertThatThrownBy(() -> client.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining("PERMISSION_DENIED");
                    assertThat(port.requests).hasSize(1);
                    return Promise.complete();
                });
            } finally {
                channel.shutdownNow();
                server.shutdownNow();
            }
        }
    }

    private static Metadata.Key<String> key(String name) {
        return Metadata.Key.of("x-ghatana-" + name, Metadata.ASCII_STRING_MARSHALLER);
    }
}
