package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaDevRigManifestIntegrityTest {
    @Test
    void reopenedRigRequiresMatchingRegisteredSiblingDigestsAndGlbByteLength() throws Exception {
        MediaRuntime runtime = mock(MediaRuntime.class);
        var rig = new MediaDevRigRuntime(runtime, Path.of("/fixture-ffmpeg"), Path.of("/fixture-ffprobe"), null,
                mock(MediaDevProjectRenderRuntime.OutputRegistrar.class), MediaDevRequestLedger.inMemory());
        var glbExport = Map.<String, Object>of("bytes", 64);
        MediaArtifact glb = artifact("glb", "model/gltf-binary", 64, "a".repeat(64), MediaDevRigRuntime.KIND_GLB,
                Map.of("resultSha256", "a".repeat(64), "glb", glbExport));
        MediaArtifact video = artifact("video", "video/mp4", 512, "b".repeat(64), MediaDevRigRuntime.KIND_VIDEO,
                Map.of("resultSha256", "b".repeat(64)));
        when(runtime.artifact("tenant", "owner", new MediaArtifactVersionReference("video", video.versionId())))
                .thenReturn(Optional.of(video));
        when(runtime.artifact("tenant", "owner", new MediaArtifactVersionReference("glb", glb.versionId())))
                .thenReturn(Optional.of(glb));
        var document = Map.<String, Object>of("schema", MediaDevRigRuntime.MANIFEST_SCHEMA, "requestId", "render",
                "specSha256", "spec-digest", "frameSetSha256", "frames-digest", "video", ref(video),
                "glb", ref(glb), "glbExport", glbExport);
        byte[] bytes = JsonMapper.builder().build().writeValueAsBytes(document);
        stubManifest(runtime, bytes, ref(video), ref(glb));
        assertThat(rig.reopen("tenant", "owner", "manifest").orElseThrow().glb()).isEqualTo(glb);

        var wrongSibling = new LinkedHashMap<>(ref(glb));
        wrongSibling.put("sha256", "c".repeat(64));
        stubManifest(runtime, bytes, ref(video), wrongSibling);
        assertInvalidManifest(rig);

        stubManifest(runtime, bytes, ref(video), ref(glb));
        MediaArtifact wrongGlbLength = artifact("glb", "model/gltf-binary", 65, glb.sha256(),
                MediaDevRigRuntime.KIND_GLB, Map.of("resultSha256", glb.sha256(), "glb", glbExport));
        when(runtime.artifact("tenant", "owner", new MediaArtifactVersionReference("glb", glb.versionId())))
                .thenReturn(Optional.of(wrongGlbLength));
        assertInvalidManifest(rig);
    }

    private static void assertInvalidManifest(MediaDevRigRuntime rig) {
        assertThatThrownBy(() -> rig.reopen("tenant", "owner", "manifest"))
                .isInstanceOfSatisfying(MediaDevRigRuntime.RigRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("RIG_MANIFEST_INVALID"));
    }

    private static Map<String, Object> ref(MediaArtifact artifact) {
        return Map.of("artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId(),
                "sha256", artifact.sha256());
    }

    private static MediaArtifact artifact(String id, String type, long size, String digest, String kind,
                                          Map<String, Object> extraMetadata) {
        var metadata = new LinkedHashMap<String, Object>(Map.of("rigSchema", MediaDevRigRuntime.SCHEMA, "kind", kind,
                "requestId", "render", "specSha256", "spec-digest", "frameSetSha256", "frames-digest"));
        metadata.putAll(extraMetadata);
        return new MediaArtifact("tenant", "owner", id, id + "-version", id, type, size, digest,
                "fixture:" + id, "INTERNAL", Instant.EPOCH, Instant.EPOCH.plusSeconds(300), metadata);
    }

    private static void stubManifest(MediaRuntime runtime, byte[] bytes, Map<String, Object> videoRef,
                                     Map<String, Object> glbRef) throws Exception {
        var manifest = artifact("manifest", "application/json", bytes.length, MediaDevProjectRenderRuntime.sha256Hex(bytes),
                MediaDevRigRuntime.KIND_MANIFEST, Map.of("siblings", Map.of("video", videoRef, "glb", glbRef)));
        when(runtime.artifact("tenant", "owner", "manifest")).thenReturn(Optional.of(manifest));
        doAnswer(call -> {
            call.<OutputStream>getArgument(4).write(bytes);
            return Optional.of(new ArtifactContentReadReceipt(manifest.version(), manifest.sha256(), bytes.length));
        }).when(runtime).copyArtifactContent(any(), any(), any(), any(), any(), anyLong());
    }
}
