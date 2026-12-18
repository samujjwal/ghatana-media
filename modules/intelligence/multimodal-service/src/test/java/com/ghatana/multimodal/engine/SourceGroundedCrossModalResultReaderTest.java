package com.ghatana.multimodal.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SourceGroundedCrossModalResultReaderTest {
    private static final AuthenticatedPrincipal ACTOR = new AuthenticatedPrincipal("tenant-a", "owner", Instant.now());
    private static final Set<String> DIMENSIONS = Set.of("dim.stt", "dim.vision");
    private static final String RESULT = """
            {"resultDisposition":"UNKNOWN","sourceRefs":["source-version-1"],"claims":[],"reasonRefs":["reason.unresolved"]}
            """;

    @Test
    void decodesOnlyTheExactOwnerObservedStoredBytes() throws Exception {
        byte[] bytes = RESULT.getBytes(StandardCharsets.UTF_8);
        MediaArtifact owned = artifact("owner", "result-version-7", bytes);
        var port = mock(MediaProcessingRuntimePort.class);
        when(port.artifact(ACTOR.tenantId(), ACTOR.principalId(), MediaArtifactVersionReference.from(owned))).thenReturn(Optional.of(owned));
        copy(port, owned, bytes);

        var reader = new SourceGroundedCrossModalResultReader(port, 1024);
        var read = reader.read(ACTOR, pointer(owned.versionId(), bytes.length), DIMENSIONS).orElseThrow();

        assertThat(read.pointer().versionId()).isEqualTo(owned.versionId());
        assertThat(read.pointer().sourceRef()).contains("source-version-1");
        assertThat(read.content().sourceRefs()).containsExactly("source-version-1");
        assertThat(read.content().reasonRefs()).containsExactly("reason.unresolved");
        verify(port).copyArtifactContent(eq(ACTOR.tenantId()), eq(ACTOR.principalId()), eq(owned.artifactId()),
                eq(owned.version()), any(OutputStream.class), eq((long) bytes.length));
    }

    @Test
    void withholdsReadbackWhenPointerAndStoredSourceDisagree() throws Exception {
        byte[] bytes = RESULT.getBytes(StandardCharsets.UTF_8);
        var owned = artifact("owner", "result-version-7", bytes);
        var port = mock(MediaProcessingRuntimePort.class);
        when(port.artifact(ACTOR.tenantId(), ACTOR.principalId(), MediaArtifactVersionReference.from(owned)))
                .thenReturn(Optional.of(owned));
        copy(port, owned, bytes);
        var pointer = new java.util.HashMap<>(pointer(owned.versionId(), bytes.length));
        var payload = new java.util.HashMap<Object, Object>((Map<?, ?>) pointer.get("payload"));
        payload.put("sourceRef", "foreign-source-version");
        pointer.put("payload", payload);
        assertThat(new SourceGroundedCrossModalResultReader(port, 1024).read(ACTOR, pointer, DIMENSIONS)).isEmpty();
    }

    @Test
    void rejectsUnownedStaleOrOversizedArtifactsBeforeContentRead() throws Exception {
        byte[] bytes = RESULT.getBytes(StandardCharsets.UTF_8);
        var port = mock(MediaProcessingRuntimePort.class);
        when(port.artifact(ACTOR.tenantId(), ACTOR.principalId(), new MediaArtifactVersionReference("result-artifact", "result-version-7")))
                .thenReturn(Optional.of(artifact("other", "result-version-7", bytes)),
                        Optional.of(artifact("owner", "result-version-other", bytes)),
                        Optional.of(artifact("owner", "result-version-7", bytes)));

        var pointer = pointer("result-version-7", bytes.length);
        var reader = new SourceGroundedCrossModalResultReader(port, 1024);
        assertThat(reader.read(ACTOR, pointer, DIMENSIONS)).isEmpty();
        assertThat(reader.read(ACTOR, pointer, DIMENSIONS)).isEmpty();
        assertThat(new SourceGroundedCrossModalResultReader(port, 30).read(ACTOR, pointer, DIMENSIONS)).isEmpty();
        verify(port, never()).copyArtifactContent(anyString(), anyString(), anyString(), any(), any(), anyLong());
    }

    @Test
    void withholdsTamperedDuplicateKeyAndReplacedResults() throws Exception {
        byte[] bytes = RESULT.getBytes(StandardCharsets.UTF_8);
        var owned = artifact("owner", "result-version-7", bytes);
        var port = mock(MediaProcessingRuntimePort.class);
        when(port.artifact(ACTOR.tenantId(), ACTOR.principalId(), MediaArtifactVersionReference.from(owned))).thenReturn(Optional.of(owned));
        byte[] changed = RESULT.replace("reason.unresolved", "reason.conflicted").getBytes(StandardCharsets.UTF_8);
        assertThat(changed.length).isEqualTo(bytes.length);
        copy(port, owned, changed);
        var reader = new SourceGroundedCrossModalResultReader(port, 1024);
        assertThat(reader.read(ACTOR, pointer(owned.versionId(), bytes.length), DIMENSIONS)).isEmpty();

        copy(port, owned, bytes);
        when(port.artifact(ACTOR.tenantId(), ACTOR.principalId(), MediaArtifactVersionReference.from(owned))).thenReturn(Optional.of(owned),
                Optional.of(artifact("owner", "result-version-next", bytes)));
        assertThat(reader.read(ACTOR, pointer(owned.versionId(), bytes.length), DIMENSIONS)).isEmpty();

        byte[] duplicated = RESULT.replace("\"resultDisposition\":\"UNKNOWN\",",
                "\"resultDisposition\":\"UNKNOWN\",\"resultDisposition\":\"UNKNOWN\",")
                .getBytes(StandardCharsets.UTF_8);
        var invalidJson = artifact("owner", "result-version-7", duplicated);
        when(port.artifact(ACTOR.tenantId(), ACTOR.principalId(), MediaArtifactVersionReference.from(invalidJson)))
                .thenReturn(Optional.of(invalidJson));
        copy(port, invalidJson, duplicated);
        assertThat(reader.read(ACTOR, pointer(invalidJson.versionId(), duplicated.length), DIMENSIONS)).isEmpty();
    }

    private static void copy(MediaProcessingRuntimePort port, MediaArtifact artifact, byte[] bytes) throws Exception {
        when(port.copyArtifactContent(eq(ACTOR.tenantId()), eq(ACTOR.principalId()), eq(artifact.artifactId()),
                eq(artifact.version()), any(OutputStream.class), eq(artifact.sizeBytes())))
                .thenAnswer(call -> {
                    call.getArgument(4, OutputStream.class).write(bytes);
                    return Optional.of(new ArtifactContentReadReceipt(
                            artifact.version(), artifact.sha256(), artifact.sizeBytes()));
                });
    }

    private static MediaArtifact artifact(String principal, String version, byte[] bytes) throws Exception {
        return new MediaArtifact("tenant-a", principal, "result-artifact", version,
                "result.json", "application/json", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "object-ref", "INTERNAL", Instant.now(), Instant.now().plusSeconds(120), Map.of());
    }

    private static Map<String, Object> pointer(String version, long size) {
        return Map.of("artifactType", SourceGroundedCrossModalResultValidator.ARTIFACT_TYPE,
                "payload", Map.of("artifactId", "result-artifact", "versionId", version,
                        "contentSchemaRef", SourceGroundedCrossModalResultValidator.CONTENT_SCHEMA_REF,
                        "sourceRef", "source-version-1", "declaredMediaType", "application/json",
                        "declaredByteLength", size));
    }
}
