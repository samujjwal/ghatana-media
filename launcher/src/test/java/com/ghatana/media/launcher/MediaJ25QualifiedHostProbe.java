package com.ghatana.media.launcher;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolContract;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.agent.framework.tools.ToolExecutionStatus;
import com.ghatana.agent.framework.tools.ToolTransport;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisCriteria;
import com.ghatana.audio.video.multimodal.grpc.proto.CanonicalAnalysisRequest;
import com.ghatana.audio.video.tools.AudioVideoToolHandlerFactory;
import com.ghatana.audio.video.tools.FileInvocationLedger;
import com.ghatana.audio.video.tools.FileMediaDelegationGrantStore;
import com.ghatana.audio.video.tools.MediaCanonicalDelegatedToolHost;
import com.ghatana.audio.video.tools.MediaDelegationGrant;
import com.ghatana.audio.video.tools.MediaJobSubmissionContext;
import com.ghatana.audio.video.tools.MediaOwnedChildPlanAuthority;
import com.ghatana.audio.video.tools.MediaToolJobBridge;
import com.ghatana.audio.video.tools.RuntimeMediaJobSubmissionPort;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.tools.testing.EventloopTestBase;
import com.ghatana.toolruntime.DefaultToolExecutor;
import com.ghatana.toolruntime.ToolExecutionMonitor;
import com.ghatana.toolruntime.ToolPolicyDecision;
import com.ghatana.toolruntime.ToolPolicyEvaluator;
import com.ghatana.toolruntime.approval.ApprovalGateway;
import io.activej.promise.Promise;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import javax.crypto.KeyGenerator;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Test-only Tools host over the same isolated, explicitly qualified Media runtime as the typed-result probe. */
final class MediaJ25QualifiedHostProbe extends EventloopTestBase {
    void verify(MediaRuntime runtime, AuthenticatedPrincipal actor, MediaArtifact source, Path root,
                Map<String, Object> sttParameters, java.util.concurrent.atomic.AtomicInteger resolutions,
                java.util.concurrent.atomic.AtomicInteger checks, MediaSourceRightsAdministration rights) throws Exception {
        String digest = "sha256:" + "a".repeat(64);
        var criteria = CanonicalAnalysisCriteria.newBuilder().addSubjectRefs("fixture-subject")
                .setAnalysisMethodRef("fixture-method").setProfileRef("fixture-profile")
                .setConfigurationDigest(digest).setPurposeRef("mm-observe").build();
        var analysis = CanonicalAnalysisRequest.newBuilder().addDimensions("speech").addDimensions("vision")
                .setCriteria(criteria).build();
        var plan = new MediaOwnedChildPlanAuthority.Plan(analysis, "media-multimodal-delegating",
                "multimodal-delegating-v1", List.of(
                new MediaOwnedChildPlanAuthority.Child("speech", JobType.SPEECH_TO_TEXT, "test-stt", "v1", sttParameters),
                new MediaOwnedChildPlanAuthority.Child("vision", JobType.VISION, "test-vision", "v1", Map.of())),
                Map.of("speech", Set.of(JobType.SPEECH_TO_TEXT), "vision", Set.of(JobType.VISION)));
        var jobs = new MediaToolJobBridge(new RuntimeMediaJobSubmissionPort(runtime), "dev")
                .withOwnedMultimodal(plan, 4096, Duration.ofSeconds(30));
        var input = Map.<String, Object>of(
                "input1", Map.of("artifactType", "authorized-media-artifacts", "payload",
                        Map.of("artifactId", source.artifactId(), "versionId", source.versionId())),
                "input2", Map.of("artifactType", "analysis-request", "payload", Map.of(
                        "dimensions", List.of("speech", "vision"), "criteria", Map.of(
                                "subjectRefs", List.of("fixture-subject"), "analysisMethodRef", "fixture-method",
                                "profileRef", "fixture-profile", "configurationDigest", digest, "purposeRef", "mm-observe"))));
        var envelope = new ToolExecutionEnvelope("j25-qualified-host", AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL,
                "1.0.0", "fixture-agent", "fixture-release", actor.tenantId(),
                ToolActionClass.CALL_EXTERNAL, "1.0", input, Instant.now());
        var contracts = new LinkedHashMap<String, ToolContract>();
        for (String id : List.of(AudioVideoToolHandlerFactory.TOOL_ID_STT, AudioVideoToolHandlerFactory.TOOL_ID_TTS,
                AudioVideoToolHandlerFactory.TOOL_ID_VISION, AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL)) {
            contracts.put(id, new ToolContract(id, "1.0.0", id, "fixture tool", ToolActionClass.CALL_EXTERNAL,
                    false, true, Map.of(), Map.of(), Set.of(), ToolTransport.IN_PROCESS, null, Map.of()));
        }
        var approval = mock(ApprovalGateway.class);
        var monitor = mock(ToolExecutionMonitor.class);
        var policy = mock(ToolPolicyEvaluator.class);
        when(approval.requiresApproval(any(), any(), any())).thenReturn(Promise.of(false));
        when(monitor.record(any(), any(), any(), any(), anyLong(), anyBoolean())).thenReturn(Promise.complete());
        when(policy.evaluateTyped(any(), any())).thenReturn(Promise.of(new ToolPolicyDecision.Allowed("tool.execution")));
        var key = KeyGenerator.getInstance("AES").generateKey();
        var context = new MediaJobSubmissionContext("workspace-a", "fixture-user-bearer");
        var grants = new FileMediaDelegationGrantStore(root.resolve("j25-host-grants"));
        Instant issued = Instant.now();
        grants.issue(new MediaDelegationGrant("j25-multimodal-grant", actor.tenantId(), actor.principalId(),
                "fixture-agent", AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL,
                Set.of(MediaCanonicalDelegatedToolHost.MULTIMODAL_OPERATION), Set.of(source.artifactId()),
                Map.of(source.artifactId(), source.versionId()), context.workspaceId(), issued,
                issued.plusSeconds(300), null));
        int before = runtime.jobs(actor.tenantId(), actor.principalId(), 100).size();
        int previousResolutions = resolutions.get(), previousChecks = checks.get();
        Object firstOutput = null;
        // Reopen the encrypted ledger and recreate the Tools host for the replay.
        for (int i = 0; i < 2; i++) {
            var ledger = new FileInvocationLedger(root.resolve("j25-host-ledger"), key, Duration.ofMinutes(5), Clock.systemUTC());
            try (var tools = new DefaultToolExecutor(approval, monitor, policy, null, new SimpleMeterRegistry())) {
                var host = new MediaCanonicalDelegatedToolHost(tools, ledger, jobs, grants, contracts, Clock.systemUTC());
                var result = runPromise(() -> host.execute(envelope, actor, context), Duration.ofSeconds(45));
                assertThat(result.status()).as("qualified Tools host: %s; publication resolutions=%s checks=%s; jobs=%s",
                        result.failure(), resolutions.get() - previousResolutions, checks.get() - previousChecks,
                        runtime.jobs(actor.tenantId(), actor.principalId(), 100).stream()
                                .filter(j -> j.requestId().startsWith("agtool-"))
                                .map(j -> j.jobType() + ":" + j.status() + ":" + j.failureCode()).toList())
                        .isEqualTo(ToolExecutionStatus.SUCCESS);
                assertThat(result.output()).isInstanceOf(Map.class);
                assertThat(((Map<?, ?>) result.output()).containsKey("canonicalResult")).isTrue();
                if (i == 0) firstOutput = result.output();
                if (i == 1) {
                    assertThat(result.output()).isEqualTo(firstOutput);
                    assertThat(result.sideEffectSummary()).containsKey("mediaReplayObservation");
                    var otherWorkspace = new MediaJobSubmissionContext("workspace-b", "fixture-user-bearer");
                    var workspaceDenied = runPromise(() -> host.execute(envelope, actor, otherWorkspace), Duration.ofSeconds(45));
                    assertThat(workspaceDenied.status()).isEqualTo(ToolExecutionStatus.DENIED);
                    assertThat(workspaceDenied.output()).isNull();
                    var otherActor = new AuthenticatedPrincipal(actor.tenantId(), "other-principal", Instant.now());
                    var denied = runPromise(() -> host.execute(envelope, otherActor, context), Duration.ofSeconds(45));
                    assertThat(denied.status()).isEqualTo(ToolExecutionStatus.DENIED);
                    assertThat(denied.output()).isNull();
                    assertThat(grants.revoke("j25-multimodal-grant", Instant.now())).isTrue();
                    var revokedGrant = runPromise(() -> host.execute(envelope, actor, context), Duration.ofSeconds(45));
                    assertThat(revokedGrant.status()).isEqualTo(ToolExecutionStatus.DENIED);
                    assertThat(revokedGrant.output()).isNull();
                    Instant renewed = Instant.now();
                    grants.issue(new MediaDelegationGrant("j25-multimodal-renewed-grant", actor.tenantId(), actor.principalId(),
                            "fixture-agent", AudioVideoToolHandlerFactory.TOOL_ID_MULTIMODAL,
                            Set.of(MediaCanonicalDelegatedToolHost.MULTIMODAL_OPERATION), Set.of(source.artifactId()),
                            Map.of(source.artifactId(), source.versionId()), context.workspaceId(), renewed,
                            renewed.plusSeconds(300), null));
                    var renewedReplay = runPromise(() -> host.execute(envelope, actor, context), Duration.ofSeconds(45));
                    assertThat(renewedReplay.status()).isEqualTo(ToolExecutionStatus.SUCCESS);
                    assertThat(renewedReplay.output()).isEqualTo(firstOutput);
                    // Revocation is issued by the persisted source-rights administration authority.
                    assertThat(rights.revoke(actor.tenantId(), source.artifactId(), source.versionId(), actor,
                            "fixture-revoke-j25-host")).isPresent();
                    var revoked = runPromise(() -> host.execute(envelope, actor, context), Duration.ofSeconds(45));
                    assertThat(revoked.status()).isEqualTo(ToolExecutionStatus.DENIED);
                    assertThat(revoked.output()).isNull();
                }
            }
        }
        assertThat(runtime.jobs(actor.tenantId(), actor.principalId(), 100)).as("one parent and two children, no replay effects")
                .hasSize(before + 3);
    }
}
