package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisCriteria;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisRequest;
import com.ghatana.audio.video.tools.AudioVideoToolHandlerFactory;
import com.ghatana.audio.video.tools.FileInvocationLedger;
import com.ghatana.audio.video.tools.FileMediaDelegationGrantStore;
import com.ghatana.audio.video.tools.MediaAgentGrpcService;
import com.ghatana.audio.video.tools.MediaDelegatedGrpcAuthorization;
import com.ghatana.audio.video.tools.MediaDelegationGrant;
import com.ghatana.audio.video.tools.MediaOwnedChildPlanAuthority;
import com.ghatana.audio.video.tools.MediaToolExecutionBinder;
import com.ghatana.audio.video.tools.MediaToolJobBridge;
import com.ghatana.audio.video.tools.MediaVerifiedSubmissionAuthority;
import com.ghatana.audio.video.tools.RuntimeMediaJobSubmissionPort;
import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolTransport;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.testing.activej.EventloopTestBase;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import com.ghatana.toolruntime.grpc.GrpcServerAuthorization;
import com.ghatana.toolruntime.grpc.GrpcToolTransportPolicy;
import com.ghatana.toolruntime.grpc.proto.ToolInvokeRequest;
import com.ghatana.toolruntime.grpc.proto.ToolTransportServiceGrpc;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.crypto.KeyGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Runs inside the isolated PostgreSQL/S3 test worker. The transport, Tools executor, ledger,
 * source rights, Media runtime and typed result store are real. Identity, policy and child
 * providers are test fixtures and do not establish model or production qualification.
 */
public final class MediaJ25DelegatedTransportWorker extends EventloopTestBase {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        var worker = new MediaJ25DelegatedTransportWorker();
        worker.setUpEventloop();
        try {
            var identity = new VerifiedIdentity("test-issuer", "principal-a", "tenant-a", Instant.now(),
                    AssuranceSource.OIDC_VERIFIED);
            MediaRuntimeMultimodalAdmissionTest.explicitlyQualifiedCrossModalRunsThroughCanonicalRuntimeAndReadsTypedResult(
                    root, identity.toAuthenticatedPrincipal(),
                    (runtime, actor, source, directory, stt, resolutions, checks, rights) ->
                            worker.verify(identity, runtime, actor, source, directory, stt, rights));
            Files.writeString(root.resolve("j25-transport-passed"), "CANONICAL_TRANSPORT_READBACK");
        } finally {
            worker.tearDownEventloop();
        }
    }

    private void verify(VerifiedIdentity identity, MediaRuntime runtime,
            com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source, Path root,
            Map<String, Object> stt, com.ghatana.media.runtime.MediaSourceRightsAdministration rights) throws Exception {
        var clock = Clock.systemUTC();
        var cert = root.resolve("test-cert.pem");
        var key = root.resolve("test-key.pem");
        for (var entry : Map.of(cert, "/speech-grpc-tls/rotation-a-cert.pem",
                key, "/speech-grpc-tls/rotation-a-key.pem").entrySet()) {
            try (var input = getClass().getResourceAsStream(entry.getValue())) {
                Files.copy(java.util.Objects.requireNonNull(input), entry.getKey());
            }
        }
        String pin;
        try (var input = Files.newInputStream(cert)) {
            pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    CertificateFactory.getInstance("X.509").generateCertificate(input).getEncoded()));
        }
        String digest = "sha256:" + "a".repeat(64);
        var criteria = CanonicalAnalysisCriteria.newBuilder().addSubjectRefs("fixture-subject")
                .setAnalysisMethodRef("fixture-method").setProfileRef("fixture-profile")
                .setConfigurationDigest(digest).setPurposeRef("mm-observe").build();
        var analysis = CanonicalAnalysisRequest.newBuilder().addDimensions("speech").addDimensions("vision")
                .setCriteria(criteria).build();
        var plan = new MediaOwnedChildPlanAuthority.Plan(analysis, "media-multimodal-delegating",
                "multimodal-delegating-v1", List.of(
                new MediaOwnedChildPlanAuthority.Child("speech", JobType.SPEECH_TO_TEXT, "test-stt", "v1", stt),
                new MediaOwnedChildPlanAuthority.Child("vision", JobType.VISION, "test-vision", "v1", Map.of())),
                Map.of("speech", Set.of(JobType.SPEECH_TO_TEXT), "vision", Set.of(JobType.VISION)));
        var jobs = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "dev")
                .withOwnedMultimodal(plan, 4096, Duration.ofSeconds(30));
        var contracts = new LinkedHashMap<String, ToolContract>();
        for (String id : List.of(AudioVideoToolHandlerFactory.TOOL_ID_STT, AudioVideoToolHandlerFactory.TOOL_ID_TTS,
                AudioVideoToolHandlerFactory.TOOL_ID_VISION, AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL)) {
            contracts.put(id, new ToolContract(id, "1.0.0", id, "test tool", ToolActionClass.CALL_EXTERNAL,
                    false, true, Map.of(), Map.of(), Set.of(), ToolTransport.IN_PROCESS, null, Map.of()));
        }
        String tool = AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL;
        var grants = new FileMediaDelegationGrantStore(root.resolve("transport-grants"));
        grants.issue(new MediaDelegationGrant("j25-grant", actor.tenantId(), actor.principalId(), "fixture-agent", tool,
                Set.of("media.operation.capability.media-multimodal-analyze-cross-modal"),
                Set.of(source.artifactId()), Map.of(source.artifactId(), source.versionId()), "workspace-a",
                clock.instant().minusSeconds(1), clock.instant().plusSeconds(120), null));
        var gateway = mock(IdentityContinuationGateway.class);
        when(gateway.isEnabled()).thenReturn(true);
        when(gateway.resolveMembership(any(), eq("fixture-token"), eq(actor.tenantId()))).thenAnswer(call ->
                Optional.of(new AuthGatewayClient.WorkspaceMembershipResolutionOutcome(
                        AuthGatewayClient.MembershipDecision.ALLOWED, "fixture-revision",
                        List.of("media.operation.job.submit.v1"), clock.instant(), clock.instant().plusSeconds(60))));
        var submissions = new MediaVerifiedSubmissionAuthority(token -> "fixture-token".equals(token)
                ? Optional.of(identity) : Optional.empty(), gateway,
                MediaVerifiedSubmissionAuthority.WorkspaceSelection.exactBindings(Map.of(
                        new MediaVerifiedSubmissionAuthority.WorkspaceBinding(actor.tenantId(), actor.principalId(),
                                "fixture-agent", tool), "workspace-a")), clock);
        GrpcServerAuthorization authorization = (envelope, metadata) -> new GrpcServerAuthorization.Allowed(
                actor.principalId(), "fixture-decision", digest, digest);
        var approval = mock(ApprovalGateway.class);
        var monitor = mock(ToolExecutionMonitor.class);
        var policy = mock(ToolPolicyEvaluator.class);
        when(approval.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));
        when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean())).thenReturn(Promise.complete());
        when(policy.evaluateTyped(any(), any())).thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        var ledger = new FileInvocationLedger(root.resolve("transport-ledger"), KeyGenerator.getInstance("AES").generateKey(),
                Duration.ofMinutes(5), clock);
        try (var tools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
            var service = MediaAgentGrpcService.installDelegatedVerified(tools, contracts, jobs, ledger,
                    (principal, request) -> principal.equals(actor) && request.callerAgentId().equals("fixture-agent"),
                    jobs.reconciler(), jobs.replayRevalidator(), authorization,
                    token -> "fixture-token".equals(token) ? Optional.of(identity) : Optional.empty(),
                    submissions, Map.of(pin, new MediaDelegatedGrpcAuthorization.AgentBinding("fixture-agent", "fixture-release")),
                    grants, clock, GrpcToolTransportPolicy.secureDefaults());
            var tls = TlsServerCredentials.newBuilder().keyManager(cert.toFile(), key.toFile())
                    .trustManager(cert.toFile()).clientAuth(TlsServerCredentials.ClientAuth.REQUIRE).build();
            var server = Grpc.newServerBuilderForPort(0, tls).executor(eventloop()::execute).addService(service).build().start();
            var channel = Grpc.newChannelBuilderForAddress("localhost", server.getPort(),
                    TlsChannelCredentials.newBuilder().trustManager(cert.toFile()).keyManager(cert.toFile(), key.toFile()).build()).build();
            try {
                var metadata = new Metadata();
                metadata.put(key("protocol-version"), GrpcToolTransportPolicy.PROTOCOL_V2);
                metadata.put(key("invocation-id"), "j25-transport");
                metadata.put(key("tenant-id"), actor.tenantId());
                metadata.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer fixture-token");
                var client = ToolTransportServiceGrpc.newBlockingStub(channel)
                        .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata)).withDeadlineAfter(45, TimeUnit.SECONDS);
                String json = """
                        {"input1":{"artifactType":"authorized-media-artifacts","payload":{"artifactId":"%s","versionId":"%s"}},
                         "input2":{"artifactType":"analysis-request","payload":{"dimensions":["speech","vision"],"criteria":{
                         "subjectRefs":["fixture-subject"],"analysisMethodRef":"fixture-method","profileRef":"fixture-profile",
                         "configurationDigest":"%s","purposeRef":"mm-observe"}}}}
                        """.formatted(source.artifactId(), source.versionId(), digest);
                var request = ToolInvokeRequest.newBuilder().setProtocolVersion(GrpcToolTransportPolicy.PROTOCOL_V2)
                        .setInvocationId("j25-transport").setTenantId(actor.tenantId()).setCallerAgentId("fixture-agent")
                        .setCallerReleaseId("fixture-release").setToolId(tool).setActionClass("CALL_EXTERNAL")
                        .setToolVersion("1.0.0").setRequestSchemaVersion("1.0")
                        .setRequestedAt(Timestamp.newBuilder().setSeconds(clock.instant().getEpochSecond()))
                        .setInputJson(ByteString.copyFromUtf8(json)).build();
                int before = runtime.jobs(actor.tenantId(), actor.principalId(), 100).size();
                var first = client.invoke(request);
                assertThat(first.getStatusValue()).as("canonical tool: %s", first.getFailureCode()).isEqualTo(1);
                assertThat(first.getOutputJson().toStringUtf8()).contains("canonicalResult");
                var replay = client.invoke(request);
                assertThat(replay.getStatusValue()).isEqualTo(1);
                assertThat(replay.getOutputJson()).isEqualTo(first.getOutputJson());
                assertThat(runtime.jobs(actor.tenantId(), actor.principalId(), 100)).hasSize(before + 3);
                assertThat(grants.revoke("j25-grant", clock.instant())).isTrue();
                assertThatThrownBy(() -> client.invoke(request)).isInstanceOf(StatusRuntimeException.class)
                        .hasMessageContaining("PERMISSION_DENIED");
                assertThat(runtime.jobs(actor.tenantId(), actor.principalId(), 100)).hasSize(before + 3);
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
