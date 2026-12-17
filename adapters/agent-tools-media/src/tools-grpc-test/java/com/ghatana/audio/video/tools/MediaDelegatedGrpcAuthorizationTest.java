/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import com.ghatana.toolruntime.grpc.GrpcServerAuthorization;
import com.ghatana.toolruntime.grpc.GrpcToolTransportPolicy;
import com.ghatana.toolruntime.grpc.proto.ToolInvokeRequest;
import com.ghatana.toolruntime.grpc.proto.ToolTransportServiceGrpc;
import com.ghatana.testing.activej.EventloopTestBase;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import io.activej.promise.Promise;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaDelegatedGrpcAuthorizationTest extends EventloopTestBase {
    @Override protected boolean breakOnFatalError() { return false; }

    /** Test-only canonical job and rights port. The network, Tools executor and invocation ledger are real. */
    private static final class CompletedPort implements MediaJobSubmissionPort {
        final List<ProcessingJobRequest> requests = new CopyOnWriteArrayList<>();
        final List<AuthenticatedPrincipal> principals = new CopyOnWriteArrayList<>();
        final List<MediaJobSubmissionContext> contexts = new CopyOnWriteArrayList<>();
        volatile ProcessingJob job;

        @Override public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal principal) {
            throw new AssertionError("delegated context required");
        }

        @Override public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal principal,
                MediaJobSubmissionContext context) {
            requests.add(request);
            principals.add(principal);
            contexts.add(context);
            Instant now = Instant.now();
            job = new ProcessingJob("job", request.requestId(), request.tenantId(), request.principalId(),
                    request.artifactId(), request.jobType(), "provider", JobStatus.COMPLETED, now, now, now,
                    Map.of("transcript", "hello"), "", 1, request.expectedArtifactVersion(), "sha256:" + "b".repeat(64));
            return job;
        }

        @Override public Optional<ProcessingJob> findByRequestId(AuthenticatedPrincipal principal, String id) {
            ProcessingJob current = job;
            return current != null && current.requestId().equals(id) && current.tenantId().equals(principal.tenantId())
                    && current.principalId().equals(principal.principalId()) ? Optional.of(current) : Optional.empty();
        }

        @Override public MediaSourceAuthorizationContracts.Decision resolveSourceAuthorization(
                AuthenticatedPrincipal actor, String source, ArtifactVersion version, JobType type, String purpose) {
            Instant now = Instant.now();
            var evidence = new MediaSourceAuthorizationContracts.Evidence("authority", "decision", actor.tenantId(),
                    actor.principalId(), "owner", source, version, version.value().substring(7), type.name(), purpose,
                    "provider", "v1", ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE,
                    Set.of(type.name().toLowerCase(java.util.Locale.ROOT)), Set.of("local"),
                    Set.of(ProviderDataRetention.NONE), "rights", "policy", "policy-v1",
                    MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", "clock", 0, now.minusSeconds(1), now.plusSeconds(60), "version-id");
            return new MediaSourceAuthorizationContracts.Decision(MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
        }
    }

    @Test void crossModalGrantRequiresExactVersionOperationAndWorkspace(@TempDir Path dir) {
        var clock = Clock.systemUTC();
        var actor = new VerifiedIdentity("issuer", "subject", "tenant", clock.instant(), AssuranceSource.OIDC_VERIFIED)
                .toAuthenticatedPrincipal();
        var store = new FileMediaDelegationGrantStore(dir.resolve("grants"));
        var grant = new MediaDelegationGrant("grant", "tenant", actor.principalId(), "agent",
                AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL,
                Set.of("media.operation.capability.media-multimodal-analyze-cross-modal"), Set.of("source"),
                Map.of("source", "av1_source"), "workspace", clock.instant().minusSeconds(1),
                clock.instant().plusSeconds(60), null);
        store.issue(grant);
        var identities = new MediaVerifiedSubmissionAuthority(token -> Optional.empty(),
                mock(IdentityContinuationGateway.class), (identity, invocation, agent, tool) -> Optional.empty(), clock);
        var authorization = new MediaDelegatedGrpcAuthorization(Map.of("a".repeat(64),
                new MediaDelegatedGrpcAuthorization.AgentBinding("agent", "release")), identities,
                (envelope, metadata) -> new GrpcServerAuthorization.Denied("DENIED"), store, clock);
        var input = Map.<String, Object>of("input1", Map.of("artifactType", "authorized-media-artifacts",
                        "payload", Map.of("artifactId", "source", "versionId", "av1_source")),
                "input2", Map.of("artifactType", "analysis-request", "payload", Map.of(
                        "dimensions", List.of("speech", "vision"), "criteria", Map.of(
                                "subjectRefs", List.of("subject"), "analysisMethodRef", "method",
                                "profileRef", "profile", "configurationDigest", "sha256:" + "a".repeat(64),
                                "purposeRef", "analysis"))));
        var envelope = new ToolExecutionEnvelope("call", AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL,
                "1.0.0", "agent", "release", "tenant", ToolActionClass.CALL_EXTERNAL, "1.0", input, clock.instant());
        assertThat(authorization.current(envelope, actor, "workspace")).isTrue();
        assertThat(authorization.current(envelope, actor, "other-workspace")).isFalse();
        var otherInput = Map.<String, Object>of("input1", Map.of("artifactType", "authorized-media-artifacts",
                        "payload", Map.of("artifactId", "source", "versionId", "av1_other")),
                "input2", input.get("input2"));
        var other = new ToolExecutionEnvelope("call", envelope.toolId(), "1.0.0", "agent", "release", "tenant",
                ToolActionClass.CALL_EXTERNAL, "1.0", otherInput, clock.instant());
        assertThat(authorization.current(other, actor, "workspace")).isFalse();
        assertThat(store.find("grant").orElseThrow()).isEqualTo(grant);
        assertThat(store.revoke("grant", clock.instant())).isTrue();
        assertThat(store.find("grant").orElseThrow().sourceArtifactVersionIds()).isEqualTo(grant.sourceArtifactVersionIds());
        assertThat(authorization.current(envelope, actor, "workspace")).isFalse();
    }

    @Test void mutualTlsUserMembershipToolsDecisionAndLiveGrantAreAllRequired(@TempDir Path dir) throws Exception {
        Path fixtures = Path.of(System.getProperty("media.test.tls"));
        var cert = fixtures.resolve("rotation-a-cert.pem").toFile();
        var key = fixtures.resolve("rotation-a-key.pem").toFile();
        String pin;
        try (var input = Files.newInputStream(cert.toPath())) {
            var certificate = CertificateFactory.getInstance("X.509").generateCertificate(input);
            pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
        }
        var clock = Clock.systemUTC();
        var identity = new VerifiedIdentity("issuer", "subject", "tenant", clock.instant(), AssuranceSource.OIDC_VERIFIED);
        var gateway = mock(IdentityContinuationGateway.class);
        when(gateway.isEnabled()).thenReturn(true);
        when(gateway.resolveMembership(any(), eq("user-token"), eq("tenant"))).thenAnswer(call ->
                Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        AuthGatewayClient.MembershipDecision.ALLOWED, "revision",
                        List.of("media.operation.job.submit.v1"), clock.instant(), clock.instant().plusSeconds(60))));
        var verifier = new MediaVerifiedSubmissionAuthority(token -> "user-token".equals(token)
                ? Optional.of(identity) : Optional.empty(), gateway,
                MediaVerifiedSubmissionAuthority.WorkspaceSelection.exactBindings(Map.of(
                        new MediaVerifiedSubmissionAuthority.WorkspaceBinding("tenant", identity.principalId(), "agent",
                                AudioVideoToolHandlerFactory.TOOL_ID_STT), "workspace")), clock);
        var grants = new FileMediaDelegationGrantStore(dir.resolve("grants"));
        grants.issue(new MediaDelegationGrant("grant", "tenant", identity.principalId(), "agent",
                AudioVideoToolHandlerFactory.TOOL_ID_STT, java.util.Set.of("speech.transcribe"),
                java.util.Set.of("audio-source"), clock.instant().minusSeconds(1), clock.instant().plusSeconds(60), null));
        var allowed = new AtomicBoolean(true);
        GrpcServerAuthorization toolsAuthorization = (envelope, metadata) -> allowed.get()
                ? new GrpcServerAuthorization.Allowed(identity.principalId(), "decision-1",
                        "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64))
                : new GrpcServerAuthorization.Denied("TOOLS_DENIED");
        var approval = mock(ApprovalGateway.class);
        var monitor = mock(ToolExecutionMonitor.class);
        var policy = mock(ToolPolicyEvaluator.class);
        var revokeDuringPolicy = new AtomicBoolean(false);
        when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean())).thenReturn(Promise.complete());
        when(policy.evaluateTyped(any(), any())).thenAnswer(call -> {
            if (revokeDuringPolicy.getAndSet(false)) grants.revoke("grant", clock.instant());
            return Promise.of(new ToolPolicyDecision.Allowed("tool.execution"));
        });
        when(approval.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));
        var port = new CompletedPort();
        var jobs = new MediaToolJobBridge(port, "dev");
        var ledger = new FileInvocationLedger(dir.resolve("claims"), KeyGenerator.getInstance("AES").generateKey(),
                Duration.ofMinutes(5), clock);
        try (var tools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
            var service = MediaAgentGrpcService.installDelegatedVerified(tools, MediaAgentToolHostTest.contracts(),
                    jobs, ledger, (principal, request) -> true,
                    (e, c, p) -> Optional.empty(), jobs.replayRevalidator(), toolsAuthorization,
                    token -> "user-token".equals(token) ? Optional.of(identity) : Optional.empty(),
                    verifier, Map.of(pin, new MediaDelegatedGrpcAuthorization.AgentBinding("agent", "release")),
                    grants, clock, GrpcToolTransportPolicy.secureDefaults());
            var tls = TlsServerCredentials.newBuilder().keyManager(cert, key).trustManager(cert)
                    .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE).build();
            var server = Grpc.newServerBuilderForPort(0, tls).executor(eventloop()::execute).addService(service).build().start();
            var channel = Grpc.newChannelBuilderForAddress("localhost", server.getPort(),
                    TlsChannelCredentials.newBuilder().trustManager(cert).keyManager(cert, key).build()).build();
            try {
                var headers = new Metadata();
                headers.put(key("protocol-version"), GrpcToolTransportPolicy.PROTOCOL_V2);
                headers.put(key("invocation-id"), "call-1");
                headers.put(key("tenant-id"), "tenant");
                headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer user-token");
                var client = ToolTransportServiceGrpc.newBlockingStub(channel)
                        .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                        .withDeadlineAfter(15, TimeUnit.SECONDS);
                var request = ToolInvokeRequest.newBuilder().setProtocolVersion(GrpcToolTransportPolicy.PROTOCOL_V2)
                        .setInvocationId("call-1").setTenantId("tenant").setCallerAgentId("agent")
                        .setCallerReleaseId("release").setToolId(AudioVideoToolHandlerFactory.TOOL_ID_STT)
                        .setActionClass("CALL_EXTERNAL").setToolVersion("1.0.0").setRequestSchemaVersion("1.0")
                        .setRequestedAt(Timestamp.newBuilder().setSeconds(clock.instant().getEpochSecond()))
                        .setInputJson(ByteString.copyFromUtf8("{\"audioSource\":{\"mediaArtifactId\":\"audio-source\"},"
                                + "\"sourceArtifactVersion\":\"sha256:" + "a".repeat(64) + "\"}")).build();
                {
                    var first = client.invoke(request);
                    var replay = client.invoke(request);
                    assertThat(first.getStatusValue()).isEqualTo(1);
                    assertThat(replay.getStatusValue()).isEqualTo(1);
                    assertThat(replay.getOutputJson()).isEqualTo(first.getOutputJson());
                    assertThat(port.requests).hasSize(1);
                    assertThat(port.principals).containsExactly(identity.toAuthenticatedPrincipal());
                    assertThat(port.contexts.getFirst().workspaceId()).isEqualTo("workspace");
                    assertThatThrownBy(() -> client.invoke(request.toBuilder().setCallerReleaseId("other").build()))
                            .isInstanceOf(StatusRuntimeException.class).hasMessageContaining("PERMISSION_DENIED");
                    assertThatThrownBy(() -> client.invoke(request.toBuilder()
                            .setInputJson(ByteString.copyFromUtf8("{\"audioSource\":{\"mediaArtifactId\":\"other\"},"
                                    + "\"sourceArtifactVersion\":\"sha256:" + "a".repeat(64) + "\"}")).build()))
                            .isInstanceOf(StatusRuntimeException.class).hasMessageContaining("PERMISSION_DENIED");
                    allowed.set(false);
                    assertThatThrownBy(() -> client.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining("PERMISSION_DENIED");
                    allowed.set(true);
                    // Authorization succeeds, then the grant is revoked while Tools evaluates policy.
                    revokeDuringPolicy.set(true);
                    assertThat(client.invoke(request).getFailureCode()).isEqualTo("MEDIA_DELEGATION_NOT_CURRENT");
                    assertThat(revokeDuringPolicy).isFalse();
                    assertThatThrownBy(() -> client.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining("PERMISSION_DENIED");
                    assertThat(port.requests).hasSize(1);
                }
            } finally {
                channel.shutdownNow();
                server.shutdownNow();
                server.awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    private static Metadata.Key<String> key(String name) {
        return Metadata.Key.of("x-ghatana-" + name, Metadata.ASCII_STRING_MARSHALLER);
    }
}
