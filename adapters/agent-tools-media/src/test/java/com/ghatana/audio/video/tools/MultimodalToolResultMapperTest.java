package com.ghatana.audio.video.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.ghatana.agent.framework.tools.ToolActionClass;
import com.ghatana.agent.framework.tools.ToolExecutionEnvelope;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MultimodalToolResultMapperTest {
    @Test
    void projectsOnlyTheExactCompletedOwnerReadback() throws Exception {
        Instant now = Instant.now();
        var actor = new AuthenticatedPrincipal("tenant", "owner", now);
        String sourceVersion = "av1_source";
        String outputVersion = "av1_result";
        var source = new MediaArtifactVersionReference("source", sourceVersion);
        var envelope = new ToolExecutionEnvelope("invocation", MultimodalInferenceToolHandler.TOOL_ID,
                "1.0", "agent", "release", "tenant", ToolActionClass.CALL_EXTERNAL, "1.0",
                Map.of("input1", Map.of("artifactType", "authorized-media-artifacts",
                                "payload", Map.of("artifactId", "source", "versionId", sourceVersion)),
                        "input2", Map.of("artifactType", "analysis-request", "payload", Map.of(
                                "dimensions", List.of("dim.stt", "dim.vision"), "criteria", Map.of(
                                        "subjectRefs", List.of("subject-1"), "analysisMethodRef", "method-1",
                                        "profileRef", "profile-1", "configurationDigest", "sha256:" + "a".repeat(64),
                                        "purposeRef", "purpose-1")))), now);
        String fingerprint = "sha256:" + "a".repeat(64);
        String operation = "media.operation.capability.media-multimodal-analyze-cross-modal";
        String request = MediaToolJobBridge.requestIdFor(envelope.invocationId());
        String sourceRef = source.canonicalRef();
        byte[] bytes = ("{\"resultDisposition\":\"UNKNOWN\",\"sourceRefs\":[\"" + sourceRef
                + "\"],\"claims\":[],\"reasonRefs\":[\"reason.unresolved\"]}").getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var input = new MediaArtifact("tenant", "owner", "source", sourceVersion, "source.mp4", "video/mp4", 1,
                "b".repeat(64), "input-ref", "INTERNAL", now, now.plusSeconds(300), Map.of());
        var output = new MediaArtifact("tenant", "owner", "result", outputVersion, "result.json", "application/json",
                bytes.length, digest, "output-ref", "INTERNAL", now, now.plusSeconds(300),
                Map.of("parentJobId", "job", "requestFingerprint", "a".repeat(64), "sourceRef", sourceRef,
                        "requestedDimensions", List.of("dim.stt", "dim.vision"),
                        "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF));
        var pointer = Map.of("artifactType", SourceGroundedCrossModalResultValidator.ARTIFACT_TYPE,
                "payload", Map.of("artifactId", "result", "versionId", outputVersion,
                        "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF,
                        "sourceRef", sourceRef));
        var job = new ProcessingJob("job", request, "tenant", "owner", "source", JobType.MULTIMODAL,
                "provider", JobStatus.COMPLETED, now, now, now,
                Map.of("outputs", List.of(pointer), "outputVersionRefs",
                        List.of(new MediaArtifactVersionReference("result", outputVersion).canonicalRef())),
                "", 1, "sha256:" + "b".repeat(64), "a".repeat(64), operation, 1L);
        var port = mock(MediaProcessingRuntimePort.class);
        when(port.job("tenant", "owner", "job")).thenReturn(Optional.of(job));
        when(port.artifact("tenant", "owner", MediaArtifactVersionReference.from(input))).thenReturn(Optional.of(input));
        when(port.artifact("tenant", "owner", MediaArtifactVersionReference.from(output))).thenReturn(Optional.of(output));
        when(port.copyArtifactContent(eq("tenant"), eq("owner"), eq("result"), eq(output.version()),
                any(OutputStream.class), eq(output.sizeBytes()))).thenAnswer(call -> {
                    call.getArgument(4, OutputStream.class).write(bytes);
                    return Optional.of(new ArtifactContentReadReceipt(output.version(), digest, bytes.length));
                });
        var mapper = new MultimodalToolResultMapper(port, 1024);
        var dims = Set.of("dim.stt", "dim.vision");
        var result = mapper.completed(envelope, actor, "job", fingerprint, source, dims).orElseThrow();
        assertThat(result).containsEntry("operationId", "job").containsEntry("requestId", request)
                .containsEntry("outcome", "SUCCEEDED");
        assertThat(mapper.completed(envelope, actor, "job", "sha256:" + "c".repeat(64), source, dims)).isEmpty();
        assertThat(mapper.completed(envelope, actor, "job", fingerprint, source, Set.of("other"))).isEmpty();
        assertThat(mapper.completed(envelope, new AuthenticatedPrincipal("other", "owner", now),
                "job", fingerprint, source, dims)).isEmpty();
        assertThat(mapper.completed(envelope, actor, "job", fingerprint,
                new MediaArtifactVersionReference("source", "other-version"), dims)).isEmpty();
    }
}
