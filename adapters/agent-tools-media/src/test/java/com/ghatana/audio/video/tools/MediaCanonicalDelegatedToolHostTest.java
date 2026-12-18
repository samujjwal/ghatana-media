package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionStatus;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.tools.testing.EventloopTestBase;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import io.activej.promise.Promise;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.KeyGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

final class MediaCanonicalDelegatedToolHostTest extends EventloopTestBase {
    @TempDir Path directory;
    private final Instant now = Instant.now();
    private final AuthenticatedPrincipal actor = new AuthenticatedPrincipal("tenant", "owner", now);
    private final String digest = "a".repeat(64);
    private final MediaProcessingRuntimePort runtime = mock(MediaProcessingRuntimePort.class);
    private final MediaArtifact source = new MediaArtifact("tenant", "owner", "source", "av1_source", "source.mp4",
            "video/mp4", 10, digest, "local://source", "INTERNAL", now, now.plusSeconds(600), Map.of());
    private final MediaJobSubmissionContext context = new MediaJobSubmissionContext("workspace", "user-bearer");

    private ToolExecutionEnvelope envelope(String tool, Map<String, Object> input) {
        return new ToolExecutionEnvelope("invocation-" + tool, tool, "1.0.0", "agent", null, "tenant",
                ToolActionClass.CALL_EXTERNAL, "1.0", input, now);
    }

    private void issue(FileMediaDelegationGrantStore grants, String tool, String operation, String version) {
        grants.issue(new MediaDelegationGrant("grant-" + tool, "tenant", "owner", "agent", tool,
                Set.of(operation), Set.of("source"), Map.of("source", version), "workspace",
                now.minusSeconds(30), now.plusSeconds(300), null));
    }

    private MediaToolJobBridge jobs() {
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        return new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "dev", null, Duration.ZERO);
    }

    @Test void exactVersionWorkspaceOperationAndRevocationAreRequiredForAllFourTools() {
        var grants = new FileMediaDelegationGrantStore(directory.resolve("grants"));
        var host = new MediaCanonicalDelegatedToolHost(mock(com.ghatana.toolruntime.ToolExecutor.class),
                mock(MediaToolExecutionBinder.InvocationLedger.class), jobs(), grants, MediaAgentToolHostTest.contracts(),
                Clock.systemUTC());
        var inputs = Map.of(
                AudioVideoToolHandlerFactory.TOOL_ID_STT, Map.<String, Object>of("audioSource", Map.of("mediaArtifactId", "source"), "sourceArtifactVersion", "sha256:" + digest),
                AudioVideoToolHandlerFactory.TOOL_ID_TTS, Map.<String, Object>of("sourceArtifactId", "source", "sourceArtifactVersion", "sha256:" + digest),
                AudioVideoToolHandlerFactory.TOOL_ID_VISION, Map.<String, Object>of("mediaSource", Map.of("mediaArtifactId", "source"), "sourceArtifactVersion", "sha256:" + digest),
                AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL, Map.<String, Object>of(
                        "input1", Map.of("artifactType", "authorized-media-artifacts", "payload", Map.of("artifactId", "source", "versionId", "av1_source")),
                        "input2", Map.of("artifactType", "analysis-request", "payload", Map.of("dimensions", List.of("speech", "vision"),
                                "criteria", Map.of("subjectRefs", List.of("subject"), "analysisMethodRef", "method", "profileRef", "profile",
                                        "configurationDigest", "sha256:" + "b".repeat(64), "purposeRef", "analysis")))));
        var operations = Map.of(AudioVideoToolHandlerFactory.TOOL_ID_STT, "speech.transcribe",
                AudioVideoToolHandlerFactory.TOOL_ID_TTS, "speech.synthesize",
                AudioVideoToolHandlerFactory.TOOL_ID_VISION, "vision.analyze",
                AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL, MediaCanonicalDelegatedToolHost.MULTIMODAL_OPERATION);
        inputs.forEach((tool, input) -> {
            var request = envelope(tool, input);
            assertThat(host.authorized(request, actor, context)).isEmpty();
            issue(grants, tool, operations.get(tool), "av1_source");
            assertThat(host.authorized(request, actor, context)).isPresent();
            assertThat(host.authorized(request, actor, new MediaJobSubmissionContext("other", "bearer"))).isEmpty();
            assertThat(host.authorized(request, new AuthenticatedPrincipal("tenant", "other", now), context)).isEmpty();
            assertThat(grants.revoke("grant-" + tool, now)).isTrue();
            assertThat(host.authorized(request, actor, context)).isEmpty();
        });
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
    }

    @Test void revocationAfterTheDurableClaimPreventsCanonicalSubmission() {
        var grants = new FileMediaDelegationGrantStore(directory.resolve("grants"));
        String tool = AudioVideoToolHandlerFactory.TOOL_ID_STT;
        issue(grants, tool, "speech.transcribe", "av1_source");
        var ledger = mock(MediaToolExecutionBinder.InvocationLedger.class);
        when(ledger.claim(any())).thenAnswer(call -> {
            grants.revoke("grant-" + tool, Instant.now());
            return MediaToolExecutionBinder.ClaimResult.CLAIMED;
        });
        when(ledger.complete(any())).thenReturn(true);
        var approval = mock(ApprovalGateway.class);
        var monitor = mock(ToolExecutionMonitor.class);
        var policy = mock(ToolPolicyEvaluator.class);
        when(approval.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));
        when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean())).thenReturn(Promise.complete());
        when(policy.evaluateTyped(any(), any())).thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        try (var tools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
            var host = new MediaCanonicalDelegatedToolHost(tools, ledger, jobs(), grants, MediaAgentToolHostTest.contracts(),
                    Clock.systemUTC());
            var request = envelope(tool, Map.of("audioSource", Map.of("mediaArtifactId", "source"),
                    "sourceArtifactVersion", "sha256:" + digest));
            var result = runPromise(() -> host.execute(request, actor, context), Duration.ofSeconds(10));
            assertThat(result.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(result.output()).isNull();
            verify(runtime, never()).submit(any(), any(), anyString(), anyString());
        }
    }

    @Test void liveGrantDispatchesOnceAndRevocationWithholdsTheRecordedResult() throws Exception {
        var grants = new FileMediaDelegationGrantStore(directory.resolve("grants"));
        String tool = AudioVideoToolHandlerFactory.TOOL_ID_STT;
        issue(grants, tool, "speech.transcribe", "av1_source");
        var completedJobs = new ConcurrentHashMap<String, ProcessingJob>();
        var rightsRevoked = new AtomicBoolean();
        when(runtime.submit(any(), eq(actor), eq("workspace"), eq("user-bearer"))).thenAnswer(call -> {
            ProcessingJobRequest request = call.getArgument(0);
            if (!completedJobs.isEmpty()) rightsRevoked.set(true);
            var job = new ProcessingJob("job", request.requestId(), "tenant", "owner", "source", request.jobType(),
                    "test-provider", JobStatus.COMPLETED, now, now, now, Map.of("text", "fixture transcript"),
                    null, 1, request.expectedArtifactVersion(), "sha256:" + "b".repeat(64));
            completedJobs.put(request.requestId(), job);
            return job;
        });
        when(runtime.jobByRequestId(anyString(), eq(actor))).thenAnswer(call ->
                Optional.ofNullable(completedJobs.get(call.getArgument(0))));
        when(runtime.resolveSourceAuthorization(eq("tenant"), eq("owner"), eq("source"), any(), any(), anyString(), eq(actor)))
                .thenAnswer(call -> {
                    if (rightsRevoked.get()) return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.REVOKED, null);
                    var version = (com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion) call.getArgument(3);
                    var type = (com.ghatana.media.runtime.MediaRuntimeContracts.JobType) call.getArgument(4);
                    var purpose = (String) call.getArgument(5);
                    var evidence = new MediaSourceAuthorizationContracts.Evidence("authority", "decision", "tenant",
                            "owner", "owner", "source", version, digest, type.name(), purpose, "test-provider", "v1",
                            ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, Set.of(type.name().toLowerCase(java.util.Locale.ROOT)),
                            Set.of("local"), Set.of(ProviderDataRetention.NONE), "rights", "policy", "policy-v1",
                            MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                            MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                            "", "clock", 0, now.minusSeconds(1), now.plusSeconds(600), "av1_source");
                    return new MediaSourceAuthorizationContracts.Decision(MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
                });
        var approval = mock(ApprovalGateway.class);
        var monitor = mock(ToolExecutionMonitor.class);
        var policy = mock(ToolPolicyEvaluator.class);
        when(approval.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));
        when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean())).thenReturn(Promise.complete());
        when(policy.evaluateTyped(any(), any())).thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        var key = KeyGenerator.getInstance("AES").generateKey();
        var ledger = new FileInvocationLedger(directory.resolve("ledger"), key, Duration.ofMinutes(5), Clock.systemUTC());
        try (var tools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
            var host = new MediaCanonicalDelegatedToolHost(tools, ledger, jobs(), grants, MediaAgentToolHostTest.contracts(),
                    Clock.systemUTC());
            var request = envelope(tool, Map.of("audioSource", Map.of("mediaArtifactId", "source"),
                    "sourceArtifactVersion", "sha256:" + digest));
            var completed = runPromise(() -> host.execute(request, actor, context), Duration.ofSeconds(10));
            assertThat(completed.status()).as("%s", completed.failure()).isEqualTo(ToolExecutionStatus.SUCCESS);
            var second = new ToolExecutionEnvelope("second-invocation", request.toolId(), request.toolVersion(),
                    request.callerAgentId(), request.callerReleaseId(), request.tenantId(), request.actionClass(),
                    request.requestSchemaVersion(), request.input(), now);
            var withheld = runPromise(() -> host.execute(second, actor, context), Duration.ofSeconds(10));
            assertThat(withheld.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(withheld.output()).isNull();
            assertThat(grants.revoke("grant-" + tool, Instant.now())).isTrue();
            var denied = runPromise(() -> host.execute(request, actor, context), Duration.ofSeconds(10));
            assertThat(denied.status()).isEqualTo(ToolExecutionStatus.DENIED);
            assertThat(denied.output()).isNull();
            verify(runtime, times(2)).submit(any(), eq(actor), eq("workspace"), eq("user-bearer"));
        }
    }
}
