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
        final Map<String, ProcessingJob> jobs = new java.util.concurrent.ConcurrentHashMap<>();

        @Override public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal principal) {
            throw new AssertionError("delegated context required");
        }

        @Override public ProcessingJob submit(ProcessingJobRequest request, AuthenticatedPrincipal principal,
                MediaJobSubmissionContext context) {
            requests.add(request);
            principals.add(principal);
            contexts.add(context);
            Instant now = Instant.now();
            var job = new ProcessingJob("job-" + request.requestId(), request.requestId(), request.tenantId(), request.principalId(),
                    request.artifactId(), request.jobType(), "provider", JobStatus.COMPLETED, now, now, now,
                    Map.of("transcript", "hello"), "", 1, request.expectedArtifactVersion(), "sha256:" + "b".repeat(64));
            jobs.put(request.requestId(), job);
            return job;
        }

        @Override public Optional<ProcessingJob> findByRequestId(AuthenticatedPrincipal principal, String id) {
            ProcessingJob current = jobs.get(id);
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

    @Test void directToolGrantsBindOpaqueVersionToTheRequestedDigest(@TempDir Path dir) {
        var clock = Clock.systemUTC();
        var actor = new AuthenticatedPrincipal("tenant", "owner", clock.instant());
        String digest = "sha256:" + "b".repeat(64);
        var source = new MediaArtifact("tenant", "owner", "source", "av1_source", "source.wav", "audio/wav", 10,
                "b".repeat(64), "object", "INTERNAL", clock.instant(), clock.instant().plusSeconds(300), Map.of());
        var runtime = mock(com.ghatana.media.runtime.MediaProcessingRuntimePort.class);
        when(runtime.artifact("tenant", "owner", com.ghatana.media.runtime.MediaArtifactVersionReference.from(source)))
                .thenReturn(Optional.of(source));
        var jobs = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "dev");
        var grants = new FileMediaDelegationGrantStore(dir.resolve("direct-grants"));
        var identities = mock(MediaVerifiedSubmissionAuthority.class);
        var authorization = new MediaDelegatedGrpcAuthorization(Map.of("a".repeat(64),
                new MediaDelegatedGrpcAuthorization.AgentBinding("agent", "release")), identities,
                (envelope, metadata) -> new GrpcServerAuthorization.Denied("DENIED"), grants, clock,
                jobs::matchesDelegatedSourceVersion);
        record Tool(String id, String operation, String sourceField) { }
        for (var tool : List.of(
                new Tool(AudioVideoToolHandlerFactory.TOOL_ID_STT, "speech.transcribe", "audioSource"),
                new Tool(AudioVideoToolHandlerFactory.TOOL_ID_TTS, "speech.synthesize", "sourceArtifactId"),
                new Tool(AudioVideoToolHandlerFactory.TOOL_ID_VISION, "vision.analyze", "mediaSource"))) {
            String grantId = "grant-" + tool.id();
            grants.issue(new MediaDelegationGrant(grantId, "tenant", "owner", "agent", tool.id(),
                    Set.of(tool.operation()), Set.of("source"), Map.of("source", "av1_source"), "workspace",
                    clock.instant().minusSeconds(1), clock.instant().plusSeconds(60), null));
            Object selector = tool.sourceField().equals("sourceArtifactId") ? "source"
                    : Map.of("mediaArtifactId", "source");
            var input = Map.<String, Object>of(tool.sourceField(), selector, "sourceArtifactVersion", digest);
            var envelope = new ToolExecutionEnvelope("call-" + tool.id(), tool.id(), "1.0.0", "agent", "release",
                    "tenant", ToolActionClass.CALL_EXTERNAL, "1.0", input, clock.instant());
            assertThat(authorization.current(envelope, actor, "workspace")).as(tool.id()).isTrue();
            assertThat(authorization.current(envelope, actor, "other-workspace")).isFalse();
            var changed = new ToolExecutionEnvelope(envelope.invocationId(), tool.id(), "1.0.0", "agent", "release",
                    "tenant", ToolActionClass.CALL_EXTERNAL, "1.0", Map.of(tool.sourceField(), selector,
                            "sourceArtifactVersion", "sha256:" + "c".repeat(64)), clock.instant());
            assertThat(authorization.current(changed, actor, "workspace")).isFalse();
            assertThat(grants.revoke(grantId, clock.instant())).isTrue();
            assertThat(authorization.current(envelope, actor, "workspace")).isFalse();
        }
        verify(runtime, never()).artifact("tenant", "owner", "source");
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
        var membershipCurrent = new AtomicBoolean(true);
        when(gateway.isEnabled()).thenReturn(true);
        when(gateway.resolveMembership(any(), eq("user-token"), eq("tenant"))).thenAnswer(call ->
                membershipCurrent.get() ? Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        AuthGatewayClient.MembershipDecision.ALLOWED, "revision",
                        List.of("media.operation.job.submit.v1"), clock.instant(), clock.instant().plusSeconds(60)))
                        : Optional.empty());
        var verifier = new MediaVerifiedSubmissionAuthority(token -> "user-token".equals(token)
                ? Optional.of(identity) : Optional.empty(), gateway,
                MediaVerifiedSubmissionAuthority.WorkspaceSelection.exactBindings(Map.of(
                        new MediaVerifiedSubmissionAuthority.WorkspaceBinding("tenant", identity.principalId(), "agent",
                                AudioVideoToolHandlerFactory.TOOL_ID_STT), "workspace",
                        new MediaVerifiedSubmissionAuthority.WorkspaceBinding("tenant", identity.principalId(), "agent",
                                AudioVideoToolHandlerFactory.TOOL_ID_TTS), "workspace",
                        new MediaVerifiedSubmissionAuthority.WorkspaceBinding("tenant", identity.principalId(), "agent",
                                AudioVideoToolHandlerFactory.TOOL_ID_VISION), "workspace")), clock);
        var grants = new FileMediaDelegationGrantStore(dir.resolve("grants"));
        grants.issue(new MediaDelegationGrant("grant", "tenant", identity.principalId(), "agent",
                AudioVideoToolHandlerFactory.TOOL_ID_STT, Set.of("speech.transcribe"), Set.of("audio-source"),
                Map.of("audio-source", "av1_source"), "workspace", clock.instant().minusSeconds(1),
                clock.instant().plusSeconds(60), null));
        // Synthetic canonical job/rights port; TLS, Tools policy, grant lookup and replay are real.
        record DirectTool(String id, String operation, String source, String version, String mime, String json) { }
        var additionalTools = List.of(
                new DirectTool(AudioVideoToolHandlerFactory.TOOL_ID_TTS, "speech.synthesize", "text-source",
                        "av1_text", "text/plain", "{\"text\":\"Hello\",\"sourceArtifactId\":\"text-source\","
                        + "\"sourceArtifactVersion\":\"sha256:" + "a".repeat(64) + "\"}"),
                new DirectTool(AudioVideoToolHandlerFactory.TOOL_ID_VISION, "vision.analyze", "image-source",
                        "av1_image", "image/png", "{\"mediaSource\":{\"mediaArtifactId\":\"image-source\"},"
                        + "\"sourceArtifactVersion\":\"sha256:" + "a".repeat(64) + "\"}"));
        for (var tool : additionalTools) {
            grants.issue(new MediaDelegationGrant("grant-" + tool.id(), "tenant", identity.principalId(), "agent",
                    tool.id(), Set.of(tool.operation()), Set.of(tool.source()), Map.of(tool.source(), tool.version()),
                    "workspace", clock.instant().minusSeconds(1), clock.instant().plusSeconds(60), null));
        }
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
        var runtime = mock(com.ghatana.media.runtime.MediaProcessingRuntimePort.class);
        var source = new MediaArtifact("tenant", identity.principalId(), "audio-source", "av1_source", "source.wav",
                "audio/wav", 10, "a".repeat(64), "object", "INTERNAL", clock.instant(),
                clock.instant().plusSeconds(300), Map.of());
        when(runtime.artifact("tenant", identity.principalId(),
                com.ghatana.media.runtime.MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        for (var tool : additionalTools) {
            var artifact = new MediaArtifact("tenant", identity.principalId(), tool.source(), tool.version(),
                    tool.source(), tool.mime(), 10, "a".repeat(64), "object", "INTERNAL", clock.instant(),
                    clock.instant().plusSeconds(300), Map.of());
            when(runtime.artifact("tenant", identity.principalId(),
                    com.ghatana.media.runtime.MediaArtifactVersionReference.from(artifact))).thenReturn(Optional.of(artifact));
        }
        when(runtime.submit(any(), any(), eq("workspace"), eq("user-token"))).thenAnswer(call ->
                port.submit(call.getArgument(0), call.getArgument(1),
                        new MediaJobSubmissionContext(call.getArgument(2), call.getArgument(3))));
        when(runtime.jobByRequestId(anyString(), any())).thenAnswer(call ->
                port.findByRequestId(call.getArgument(1), call.getArgument(0)));
        when(runtime.resolveSourceAuthorization(eq("tenant"), eq(identity.principalId()), anyString(),
                any(ArtifactVersion.class), any(JobType.class), anyString(), any())).thenAnswer(call ->
                port.resolveSourceAuthorization(call.getArgument(6), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5)));
        var jobs = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "dev");
        var ledgerKey = KeyGenerator.getInstance("AES").generateKey();
        var ledger = new FileInvocationLedger(dir.resolve("claims"), ledgerKey, Duration.ofMinutes(5), clock);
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
                    // A previously successful invocation cannot disclose its result after membership is lost.
                    membershipCurrent.set(false);
                    assertThatThrownBy(() -> client.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining("PERMISSION_DENIED");
                    membershipCurrent.set(true);
                    var invalidHeaders = new Metadata();
                    invalidHeaders.put(key("protocol-version"), GrpcToolTransportPolicy.PROTOCOL_V2);
                    invalidHeaders.put(key("invocation-id"), "call-1");
                    invalidHeaders.put(key("tenant-id"), "tenant");
                    invalidHeaders.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer invalid");
                    var invalidClient = ToolTransportServiceGrpc.newBlockingStub(channel)
                            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(invalidHeaders))
                            .withDeadlineAfter(15, TimeUnit.SECONDS);
                    assertThatThrownBy(() -> invalidClient.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                            .hasMessageContaining("UNAUTHENTICATED");
                    assertThat(port.requests).hasSize(1);
                    for (var tool : additionalTools) {
                        String invocation = "call-" + tool.id();
                        var toolHeaders = new Metadata();
                        toolHeaders.put(key("protocol-version"), GrpcToolTransportPolicy.PROTOCOL_V2);
                        toolHeaders.put(key("invocation-id"), invocation);
                        toolHeaders.put(key("tenant-id"), "tenant");
                        toolHeaders.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer user-token");
                        var toolClient = ToolTransportServiceGrpc.newBlockingStub(channel)
                                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(toolHeaders))
                                .withDeadlineAfter(15, TimeUnit.SECONDS);
                        var toolRequest = request.toBuilder().setInvocationId(invocation).setToolId(tool.id())
                                .setInputJson(ByteString.copyFromUtf8(tool.json())).build();
                        int before = port.requests.size();
                        var response = toolClient.invoke(toolRequest);
                        assertThat(response.getStatusValue()).as("%s: %s", tool.id(), response.getFailureCode()).isEqualTo(1);
                        assertThat(port.requests).hasSize(before + 1);
                        var submitted = port.requests.getLast();
                        assertThat(submitted.artifactId()).isEqualTo(tool.source());
                        assertThat(submitted.requestId()).isEqualTo(MediaToolJobBridge.requestIdFor(invocation));
                        assertThat(submitted.expectedArtifactVersion()).isEqualTo("sha256:" + "a".repeat(64));
                        assertThat(port.principals.getLast()).isEqualTo(identity.toAuthenticatedPrincipal());
                        assertThat(port.contexts.getLast().workspaceId()).isEqualTo("workspace");
                        assertThat(toolClient.invoke(toolRequest).getOutputJson()).isEqualTo(response.getOutputJson());
                        var changed = toolRequest.toBuilder().setInputJson(ByteString.copyFromUtf8(
                                tool.json().replace("a".repeat(64), "b".repeat(64)))).build();
                        assertThatThrownBy(() -> toolClient.invoke(changed)).isInstanceOf(StatusRuntimeException.class)
                                .hasMessageContaining("PERMISSION_DENIED");
                        assertThat(grants.revoke("grant-" + tool.id(), clock.instant())).isTrue();
                        assertThatThrownBy(() -> toolClient.invoke(toolRequest)).isInstanceOf(StatusRuntimeException.class)
                                .hasMessageContaining("PERMISSION_DENIED");
                        assertThat(port.requests).hasSize(before + 1);
                    }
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
                    // Stop the listener and reopen the encrypted on-disk claim ledger in a fresh host.
                    // The canonical job port remains the test's independent readback authority.
                    channel.shutdownNow();
                    server.shutdownNow();
                    server.awaitTermination(5, TimeUnit.SECONDS);
                    var reopenedLedger = new FileInvocationLedger(dir.resolve("claims"), ledgerKey,
                            Duration.ofMinutes(5), clock);
                    try (var restartedTools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
                        var restartedService = MediaAgentGrpcService.installDelegatedVerified(restartedTools,
                                MediaAgentToolHostTest.contracts(), jobs, reopenedLedger, (principal, call) -> true,
                                (e, c, p) -> Optional.empty(), jobs.replayRevalidator(), toolsAuthorization,
                                token -> "user-token".equals(token) ? Optional.of(identity) : Optional.empty(),
                                verifier, Map.of(pin, new MediaDelegatedGrpcAuthorization.AgentBinding("agent", "release")),
                                grants, clock, GrpcToolTransportPolicy.secureDefaults());
                        var restartedServer = Grpc.newServerBuilderForPort(0, tls).executor(eventloop()::execute)
                                .addService(restartedService).build().start();
                        var restartedChannel = Grpc.newChannelBuilderForAddress("localhost", restartedServer.getPort(),
                                TlsChannelCredentials.newBuilder().trustManager(cert).keyManager(cert, key).build()).build();
                        try {
                            var restartedClient = ToolTransportServiceGrpc.newBlockingStub(restartedChannel)
                                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                                    .withDeadlineAfter(15, TimeUnit.SECONDS);
                            assertThat(restartedClient.invoke(request).getOutputJson()).isEqualTo(first.getOutputJson());
                            assertThat(port.requests).hasSize(3);
                            // Authorization succeeds, then the grant is revoked while Tools evaluates policy.
                            revokeDuringPolicy.set(true);
                            assertThat(restartedClient.invoke(request).getFailureCode())
                                    .isEqualTo("MEDIA_DELEGATION_NOT_CURRENT");
                            assertThat(revokeDuringPolicy).isFalse();
                            assertThatThrownBy(() -> restartedClient.invoke(request))
                                    .isInstanceOf(StatusRuntimeException.class).hasMessageContaining("PERMISSION_DENIED");
                            assertThat(port.requests).hasSize(3);
                        } finally {
                            restartedChannel.shutdownNow();
                            restartedServer.shutdownNow();
                            restartedServer.awaitTermination(5, TimeUnit.SECONDS);
                        }
                    }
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
