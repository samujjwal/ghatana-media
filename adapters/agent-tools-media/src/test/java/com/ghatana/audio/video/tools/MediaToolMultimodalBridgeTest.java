package com.ghatana.audio.video.tools;

import com.ghatana.agent.framework.tools.*;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec.ChildOperationSpec;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.tools.testing.EventloopTestBase;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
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
        when(runtime.artifact("tenant", "owner", "source")).thenReturn(Optional.of(source));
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
        when(runtime.artifact("tenant", "owner", "source")).thenReturn(Optional.of(source));
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.FAILED);
        when(authority.resolve(eq(actor), any(), any())).thenReturn(Optional.of(children()));
        when(runtime.artifact("tenant", "owner", "source"))
                .thenReturn(Optional.of(artifact("source", "av1_source", Map.of())));
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.FAILED);
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
    }

    @Test void mismatchedSourceVersionAndRevokedReplayFailClosed() {
        when(runtime.artifact("tenant", "owner", "source"))
                .thenReturn(Optional.of(artifact("source", "av1_other", Map.of())));
        assertThat(call().status()).isEqualTo(ToolExecutionStatus.FAILED);
        assertThat(bridge().current(envelope, actor)).isFalse();
        verify(runtime, never()).submit(any(), any(), anyString(), anyString());
    }
}
