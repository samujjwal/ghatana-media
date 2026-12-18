package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.*;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.ChildOperationSpec;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.audio.video.multimodal.grpc.MediaCanonicalOperationExecutor;
import com.ghatana.tools.testing.EventloopTestBase;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator;
import io.activej.promise.Promise;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.KeyGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

final class MediaToolMultimodalBridgeTest extends EventloopTestBase {
    private final Instant now = Instant.now();
    private final String digest = "b".repeat(64);
    private final AuthenticatedPrincipal actor = new AuthenticatedPrincipal("tenant", "owner", now);
    private final MediaProcessingRuntimePort runtime = mock(MediaProcessingRuntimePort.class);
    private final MediaToolMultimodalBridge.ChildPlanAuthority authority =
            mock(MediaToolMultimodalBridge.ChildPlanAuthority.class);
    private final MediaArtifact source = artifact("source", "av1_source", Map.of(
            "sourceClockMappingEvidenceRef", "clock-evidence", "sourceClockTicksPerSecond", 1000,
            "sourceClockId", "source-clock", "sourceDurationTicks", 2000));
    private final ToolExecutionEnvelope envelope = new ToolExecutionEnvelope("invocation", "av.multimodal-inference",
            "1.0.0", "agent", null, "tenant", ToolActionClass.CALL_EXTERNAL, "1.0",
            Map.of("input1", Map.of("artifactType", "authorized-media-artifacts", "payload",
                            Map.of("artifactId", "source", "versionId", "av1_source")),
                    "input2", Map.of("artifactType", "analysis-request", "payload", Map.of(
                            "dimensions", List.of("speech", "vision"), "criteria", Map.of(
                                    "subjectRefs", List.of("subject"), "analysisMethodRef", "method",
                                    "profileRef", "profile", "configurationDigest", "sha256:" + "a".repeat(64),
                                    "purposeRef", "analysis")))), now);
    private final ToolContract contract = new ToolContract(envelope.toolId(), envelope.toolVersion(), "test", "test",
            envelope.actionClass(), false, true, Map.of(), Map.of(), Set.of(), ToolTransport.IN_PROCESS, null, Map.of());

    private MediaArtifact artifact(String id, String version, Map<String, Object> metadata) {
        return new MediaArtifact("tenant", "owner", id, version, id + ".mp4", "video/mp4", 10, digest,
                "ref-" + id, "INTERNAL", now, now.plusSeconds(300), metadata);
    }

    private List<ChildOperationSpec> children() {
        return List.of(new ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT, "source", "sha256:" + digest,
                        digest, "", Map.of()),
                new ChildOperationSpec("vision", JobType.VISION, "source", "sha256:" + digest, digest, "", Map.of()));
    }

    private MediaToolMultimodalBridge bridge() {
        return new MediaToolMultimodalBridge(runtime, authority, 1024, Duration.ZERO);
    }

    private ToolExecutionResult call() {
        return runPromise(() -> bridge().execute(envelope, contract, actor,
                new MediaJobSubmissionContext("workspace", "test-bearer"), now));
    }

    @Test void submitsOnlyTheOwnedClockBoundCanonicalRequestWithHostContext() {
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        when(authority.resolve(eq(actor), eq(source), any())).thenReturn(Optional.of(children()));
        when(runtime.submit(any(), eq(actor), eq("workspace"), eq("test-bearer"))).thenAnswer(call -> {
            ProcessingJobRequest request = call.getArgument(0);
            var spec = MultimodalOperationSpec.from(request);
            assertThat(spec.sourceClock().clockId()).isEqualTo("source-clock");
            assertThat(spec.children()).isEqualTo(children());
            assertThat(request.canonicalTargetOperationRef()).isEqualTo(
                    "media.operation.capability.media-multimodal-analyze-cross-modal");
            return new ProcessingJob("job", request.requestId(), "tenant", "owner", "source", JobType.MULTIMODAL,
                    "provider", JobStatus.ACCEPTED, now, now, null, Map.of(), "", 1,
                    request.expectedArtifactVersion(), "sha256:" + "c".repeat(64),
                    request.canonicalTargetOperationRef(), 1L);
        });
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.OUTCOME_UNKNOWN);
        verify(runtime, times(1)).submit(any(), eq(actor), eq("workspace"), eq("test-bearer"));
    }

    @Test void missingAuthorityOrClockCannotSubmit() {
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.FAILED);
        when(authority.resolve(eq(actor), any(), any())).thenReturn(Optional.of(children()));
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source)))
                .thenReturn(Optional.of(artifact("source", "av1_source", Map.of())));
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.FAILED);
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
    }

    @Test void unavailablePlanAuthorityIsRefusedBeforeSubmission() {
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        when(authority.resolve(eq(actor), eq(source), any())).thenThrow(new IllegalStateException("unavailable"));
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.FAILED);
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
    }

    @Test void mismatchedSourceVersionAndRevokedReplayFailClosed() {
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source)))
                .thenReturn(Optional.of(artifact("source", "av1_other", Map.of())));
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.FAILED);
        assertThat(bridge().current(envelope, actor)).isFalse();
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
    }

    @Test void replayRejectsJobsFromAnotherInvocationOwnerOrOperationBeforeCheckingAuthority() {
        String requestId = MediaToolJobBridge.requestIdFor(envelope.invocationId());
        String operation = "media.operation.capability.media-multimodal-analyze-cross-modal";
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        record Identity(String request, String tenant, String owner, String operation, long version) { }
        for (var identity : List.of(
                new Identity("other-request", "tenant", "owner", operation, 1),
                new Identity(requestId, "other-tenant", "owner", operation, 1),
                new Identity(requestId, "tenant", "other-owner", operation, 1),
                new Identity(requestId, "tenant", "owner", "other-operation", 1),
                new Identity(requestId, "tenant", "owner", operation, 2))) {
            var job = new ProcessingJob("job", identity.request(), identity.tenant(), identity.owner(),
                    "source", JobType.MULTIMODAL, "provider", JobStatus.COMPLETED, now, now, now,
                    Map.of(), "", 1, source.version().value(), "sha256:" + "c".repeat(64),
                    identity.operation(), identity.version());
            when(runtime.jobByRequestId(requestId, actor)).thenReturn(Optional.of(job));
            assertThat(bridge().current(envelope, actor)).isFalse();
        }
        verify(authority, never()).current(any(), any(), any(), any());
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
    }

    @Test void revokedAuthorityPreventsReadingCompletedResult() throws Exception {
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        when(authority.resolve(eq(actor), eq(source), any())).thenReturn(Optional.of(children()));
        when(runtime.submit(any(), eq(actor), eq("workspace"), eq("test-bearer"))).thenAnswer(call -> {
            ProcessingJobRequest request = call.getArgument(0);
            return new ProcessingJob("job", request.requestId(), "tenant", "owner", "source", JobType.MULTIMODAL,
                    "provider", JobStatus.COMPLETED, now, now, now, Map.of(), "", 1,
                    request.expectedArtifactVersion(), "sha256:" + "c".repeat(64),
                    request.canonicalTargetOperationRef(), request.canonicalTargetOperationVersion());
        });
        when(authority.current(eq(actor), eq(source), any(), any())).thenReturn(false);
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.OUTCOME_UNKNOWN);
        verify(runtime, never()).job(anyString(), anyString(), anyString());
        verify(runtime, never()).copyArtifactContent(anyString(), anyString(), anyString(), any(), any(), anyLong());
    }

    @Test void realToolsHostUsesDurableClaimAndRechecksFourthResult(@TempDir Path directory) throws Exception {
        var sourceRef = MediaArtifactVersionReference.from(source).canonicalRef();
        byte[] bytes = ("{\"resultDisposition\":\"UNKNOWN\",\"sourceRefs\":[\"" + sourceRef
                + "\"],\"claims\":[],\"reasonRefs\":[\"reason.unresolved\"]}").getBytes(StandardCharsets.UTF_8);
        String outputDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String fingerprint = "c".repeat(64);
        var output = new MediaArtifact("tenant", "owner", "result", "av1_result", "result.json", "application/json",
                bytes.length, outputDigest, "result-ref", "INTERNAL", now, now.plusSeconds(300),
                Map.of("parentJobId", "job", "requestFingerprint", fingerprint, "sourceRef", sourceRef,
                        "requestedDimensions", List.of("speech", "vision"),
                        "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF));
        var pointer = Map.of("artifactType", SourceGroundedCrossModalResultValidator.ARTIFACT_TYPE,
                "payload", Map.of("artifactId", "result", "versionId", "av1_result",
                        "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF,
                        "sourceRef", sourceRef));
        var job = new ProcessingJob("job", MediaToolJobBridge.requestIdFor(envelope.invocationId()), "tenant", "owner",
                "source", JobType.MULTIMODAL, "provider", JobStatus.COMPLETED, now, now, now,
                Map.of("outputs", List.of(pointer), "outputVersionRefs",
                        List.of(MediaArtifactVersionReference.from(output).canonicalRef())), "", 1,
                source.version().value(), fingerprint, "media.operation.capability.media-multimodal-analyze-cross-modal", 1L);
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(source))).thenReturn(Optional.of(source));
        when(runtime.artifact("tenant", "owner", MediaArtifactVersionReference.from(output))).thenReturn(Optional.of(output));
        when(runtime.job("tenant", "owner", "job")).thenReturn(Optional.of(job));
        when(runtime.jobByRequestId(job.requestId(), actor)).thenReturn(Optional.of(job));
        var allowed = new AtomicBoolean(true);
        var revokeDuringRead = new AtomicBoolean();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(runtime.copyArtifactContent(eq("tenant"), eq("owner"), eq("result"), eq(output.version()),
                any(java.io.OutputStream.class), eq((long) bytes.length))).thenAnswer(call -> {
                    reads.incrementAndGet();
                    call.getArgument(4, java.io.OutputStream.class).write(bytes);
                    if (revokeDuringRead.get()) allowed.set(false);
                    return Optional.of(new ArtifactContentReadReceipt(output.version(), outputDigest, bytes.length));
                });
        when(runtime.resolveSourceAuthorization(eq("tenant"), eq("owner"), eq("source"), eq(source.version()),
                any(), eq("analysis"), eq(actor))).thenAnswer(call -> {
                    if (!allowed.get()) return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.REVOKED, null);
                    JobType type = call.getArgument(4);
                    String provider = switch (type) {
                        case MULTIMODAL -> "provider";
                        case SPEECH_TO_TEXT -> "stt-provider";
                        case VISION -> "vision-provider";
                        default -> throw new AssertionError(type);
                    };
                    var evidence = new MediaSourceAuthorizationContracts.Evidence("authority", "decision", "tenant",
                            "owner", "owner", "source", source.version(), digest, type.name(), "analysis", provider,
                            "v1", ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE,
                            Set.of(type.name().toLowerCase(java.util.Locale.ROOT)), Set.of("local"),
                            Set.of(ProviderDataRetention.NONE), "rights", "policy", "policy-v1",
                            MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                            MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                            "", "clock-evidence", 0, now.minusSeconds(1), now.plusSeconds(300), source.versionId());
                    return new MediaSourceAuthorizationContracts.Decision(MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
                });
        var binding = MultimodalCanonicalRequestAdapter.map(envelope, envelope.input()).binding();
        var plan = new MediaOwnedChildPlanAuthority.Plan(binding.getAnalysisRequest(), "provider", "v1", List.of(
                new MediaOwnedChildPlanAuthority.Child("stt", JobType.SPEECH_TO_TEXT, "stt-provider", "v1", Map.of()),
                new MediaOwnedChildPlanAuthority.Child("vision", JobType.VISION, "vision-provider", "v1", Map.of())),
                Map.of("speech", Set.of(JobType.SPEECH_TO_TEXT), "vision", Set.of(JobType.VISION)));
        assertThatThrownBy(() -> new MediaOwnedChildPlanAuthority.Plan(binding.getAnalysisRequest(), "provider", "v1",
                plan.children(), Map.of("speech", Set.of(JobType.SPEECH_TO_TEXT),
                        "vision", Set.of(JobType.SPEECH_TO_TEXT)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaOwnedChildPlanAuthority.Plan(binding.getAnalysisRequest(), "provider", "v1",
                plan.children(), Map.of("speech", Set.of(JobType.SPEECH_TO_TEXT))))
                .isInstanceOf(IllegalArgumentException.class);
        var ownedAuthority = new MediaOwnedChildPlanAuthority(runtime, plan);
        var selected = ownedAuthority.resolve(actor, source, binding).orElseThrow();
        assertThat(selected).extracting(ChildOperationSpec::providerVersion).containsExactly("v1", "v1");
        var prepared = new MediaCanonicalOperationExecutor(runtime).prepareExistingCrossModal(
                binding, actor, selected, ownedAuthority.parentProvider());
        var spec = MultimodalOperationSpec.from(prepared);
        assertThat(spec.parentProvider()).contains(new MultimodalOperationSpec.ProviderBinding("provider", "v1"));
        var snapshot = new MultimodalOperationSnapshot(MultimodalOperationSnapshot.AUTHORIZED_VERSION,
                spec.toParametersValue(), "rights", "policy", "policy-v1", "NOT_APPLICABLE_HUMAN_CONSENT",
                "clock-evidence", 0L);
        when(runtime.multimodalSnapshot("tenant", "owner", "job")).thenReturn(Optional.of(snapshot));
        var ownedBridge = new MediaToolMultimodalBridge(runtime, ownedAuthority, 1024, Duration.ZERO);
        when(runtime.submit(any(), eq(actor), eq("workspace"), eq("test-bearer"))).thenReturn(job);
        var approval = mock(ApprovalGateway.class);
        var monitor = mock(ToolExecutionMonitor.class);
        var policy = mock(ToolPolicyEvaluator.class);
        when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean())).thenReturn(Promise.complete());
        when(policy.evaluateTyped(any(), any())).thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        when(approval.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));
        var key = KeyGenerator.getInstance("AES").generateKey();
        var jobs = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "dev")
                .withOwnedMultimodal(plan, 1024, Duration.ZERO);
        var context = new MediaJobSubmissionContext("workspace", "test-bearer");
        var observed = ownedBridge.reconcile(envelope, actor).orElseThrow();
        assertThat(reads.get()).as("one bounded read for read-only reconciliation").isOne();
        assertThat(jobs.replayRevalidator().revalidateResult(envelope, contract, actor, observed)).isEmpty();
        var changed = ToolExecutionResult.succeeded(envelope.invocationId(), Map.of("operationId", "another-job"),
                observed.sideEffectSummary(), envelope.invocationId(), now, Duration.ZERO);
        assertThat(jobs.replayRevalidator().revalidateResult(envelope, contract, actor, changed)
                .orElseThrow().status()).isEqualTo(ToolExecutionStatus.DENIED);
        var changedSummary = ToolExecutionResult.succeeded(envelope.invocationId(), observed.output(),
                Map.of("mediaJobId", "another-job"), envelope.invocationId(), now, Duration.ZERO);
        assertThat(jobs.replayRevalidator().revalidateResult(envelope, contract, actor, changedSummary)
                .orElseThrow().status()).isEqualTo(ToolExecutionStatus.DENIED);
        revokeDuringRead.set(true);
        assertThat(ownedBridge.current(envelope, actor)).as("revoked during artifact read").isFalse();
        assertThat(allowed.get()).isFalse();
        revokeDuringRead.set(false);
        allowed.set(true);
        when(runtime.jobByRequestId(job.requestId(), actor)).thenReturn(Optional.of(job), Optional.empty());
        assertThat(ownedBridge.reconcile(envelope, actor)).as("request binding lost during readback").isEmpty();
        when(runtime.jobByRequestId(job.requestId(), actor)).thenReturn(Optional.of(job));
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
        // Recompose Tools and the durable ledger between calls so the Media replay fence is exercised
        // independently of the Tools runtime's own in-process duplicate suppression.
        for (int invocation = 0; invocation < 3; invocation++) {
            if (invocation == 2) allowed.set(false);
            var ledger = new FileInvocationLedger(directory.resolve("claims"), key, Duration.ofMinutes(5), Clock.systemUTC());
            if (invocation > 0) {
                assertThat(ledger.find(envelope.invocationId())).as("durable claim before replay").isPresent();
                assertThat(ledger.find(envelope.invocationId()).orElseThrow().outcome())
                        .as("durable outcome before replay").isEqualTo(MediaToolExecutionBinder.LogicalOutcome.SUCCESS);
                assertThat(ownedBridge.current(envelope, actor)).as("current authority before replay").isEqualTo(invocation != 2);
            }
            try (var tools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
                var binder = new MediaToolExecutionBinder(ledger, jobs.readback(), (principal, identity) -> actor.equals(principal),
                        null, jobs.replayRevalidator());
                var host = new MediaAgentToolHost(tools, binder, jobs, MediaAgentToolHostTest.contracts());
                var response = runPromise(() -> host.execute(envelope, actor, context));
                assertThat(response.status())
                        .as("host invocation %s", invocation)
                        .isEqualTo(invocation == 2 ? ToolExecutionStatus.DENIED : ToolExecutionStatus.SUCCESS);
                if (invocation == 1) {
                    assertThat(response.sideEffectSummary()).containsKey("mediaReplayObservation");
                    assertThat(response.sideEffectSummary().get("mediaReplayObservation"))
                            .isEqualTo(Map.of("originalCompletedAt", ledger.find(envelope.invocationId())
                                            .orElseThrow().result().completedAt().toString(),
                                    "observedAt", response.completedAt().toString()));
                }
            }
        }
        allowed.set(true);
        when(runtime.multimodalSnapshot("tenant", "owner", "job")).thenReturn(Optional.empty());
        assertThat(ownedBridge.current(envelope, actor)).as("missing durable plan denies replay").isFalse();
        when(runtime.multimodalSnapshot("tenant", "owner", "job"))
                .thenReturn(Optional.of(new MultimodalOperationSnapshot(MultimodalOperationSnapshot.AUTHORIZED_VERSION,
                        new MultimodalOperationSpec(spec.specVersion(), spec.capabilityRef(), spec.operationRef(),
                                spec.operationVersion(), spec.sourceArtifactId(), spec.sourceVersion(), spec.sourceSha256(),
                                spec.children(), spec.sourceClock(), Map.of("changed", true)).toParametersValue(),
                        "rights", "policy", "policy-v1", "NOT_APPLICABLE_HUMAN_CONSENT", "clock-evidence", 0L)));
        assertThat(ownedBridge.current(envelope, actor)).as("changed durable plan denies replay").isFalse();
        verify(runtime, times(1)).submit(any(), eq(actor), eq("workspace"), eq("test-bearer"));
    }
}
