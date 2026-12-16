package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Packaging rules that need no process: determinism, digests, script-safe embedding and truth/caption classification. */
class MediaDevInteractiveDemoPackageTest {
    @Test
    void publicationRechecksExactSourceAndRejectsRevokedOrChangedDecisions() {
        var video = mock(MediaDevVideoRuntime.class);
        var runtime = new MediaDevInteractiveDemoRuntime(mock(MediaRuntime.class), video);
        var source = artifact("scene", "video/webm", "a".repeat(64), Map.of());
        var admitted = new Resolution(Verdict.ADMITTED, Set.of(), List.of("a", "b"), "fixture");
        var revoked = new MediaDevVideoRuntime.VideoRightsNotAdmittedException("RIGHTS_DENIED",
                new Resolution(Verdict.DENIED, Set.of(), List.of(), "fixture"), source.artifactId());
        when(video.source("tenant", "principal", source.artifactId(), source.versionId())).thenReturn(source);
        when(video.admit("tenant", source, MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_PURPOSE))
                .thenReturn(admitted).thenThrow(revoked);
        assertThat(runtime.currentSource("tenant", "principal", source, "nodes[0].video")).isEqualTo(admitted);
        assertThatThrownBy(() -> runtime.currentSource("tenant", "principal", source, "nodes[0].video"))
                .isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("RIGHTS_DENIED"));
        assertThat(MediaDevInteractiveDemoRuntime.sameDecisions(List.of(admitted),
                List.of(new Resolution(Verdict.ADMITTED, Set.of(), List.of("b", "a"), "fixture")))).isTrue();
        assertThat(MediaDevInteractiveDemoRuntime.sameDecisions(List.of(admitted),
                List.of(new Resolution(Verdict.ADMITTED, Set.of(), List.of("c"), "fixture")))).isFalse();
        assertThat(MediaDevInteractiveDemoRuntime.sameDecisions(List.of(admitted), List.of())).isFalse();
    }
    private static MediaArtifact artifact(String id, String contentType, String sha, Map<String, Object> metadata) {
        return new MediaArtifact("tenant", "principal", id, "f.bin", contentType, 4, sha, "local://x", "INTERNAL",
                Instant.now(), Instant.now().plusSeconds(60), metadata);
    }

    private static Map<String, byte[]> files() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("index.html", "<!doctype html>".getBytes(StandardCharsets.UTF_8));
        files.put("assets/" + "a".repeat(64) + ".webm", new byte[] {0x1a, 0x45, (byte) 0xdf, (byte) 0xa3, 0, (byte) 0xff});
        files.put("captions/" + "b".repeat(64) + ".vtt", "WEBVTT\n".getBytes(StandardCharsets.UTF_8));
        return files;
    }

    @Test
    void theZipIsDeterministicAndIndependentOfInsertionOrder() throws Exception {
        Map<String, byte[]> reversed = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
        reversed.putAll(files());
        assertThat(MediaDevInteractiveDemoRuntime.zip(files())).isEqualTo(MediaDevInteractiveDemoRuntime.zip(reversed));
        try (ZipInputStream in = new ZipInputStream(new java.io.ByteArrayInputStream(MediaDevInteractiveDemoRuntime.zip(files())))) {
            ZipEntry entry = in.getNextEntry();
            assertThat(entry.getName()).isEqualTo("assets/" + "a".repeat(64) + ".webm");
            assertThat(entry.getTimeLocal()).isEqualTo(java.time.LocalDateTime.of(1980, 1, 1, 0, 0, 0));
        }
    }

    @Test
    void theStoredBundleRoundTripsAndATamperedFileIsRefused() {
        byte[] bundle = MediaDevInteractiveDemoRuntime.bundle(files());
        Map<String, byte[]> back = MediaDevInteractiveDemoRuntime.unbundle(bundle);
        assertThat(back.keySet()).containsExactlyElementsOf(new java.util.TreeSet<>(files().keySet()));
        files().forEach((path, bytes) -> assertThat(back.get(path)).isEqualTo(bytes));
        String tampered = new String(bundle, StandardCharsets.UTF_8).replace("<!doctype html>", "<!doctype html><b>");
        assertThatThrownBy(() -> MediaDevInteractiveDemoRuntime.unbundle(tampered.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("DEMO_PACKAGE_DIGEST_MISMATCH"));
        assertThatThrownBy(() -> MediaDevInteractiveDemoRuntime.unbundle("{\"schema\":\"other\"}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(MediaDevVideoRuntime.VideoRefusedException.class);
    }

    @Test
    void rebuiltDownloadMustMatchTheRegisteredZipByteSizeAndDigest() throws Exception {
        byte[] storedBundle = MediaDevInteractiveDemoRuntime.bundle(files());
        byte[] expected = MediaDevInteractiveDemoRuntime.zip(files());
        String sha256 = MediaDevProjectRenderRuntime.sha256Hex(expected);
        assertThat(MediaDevInteractiveDemoRuntime.verifiedZip(storedBundle,
                Map.of("zipSha256", sha256, "zipSizeBytes", expected.length))).containsExactly(expected);

        for (Map<String, Object> wrong : List.<Map<String, Object>>of(
                Map.of("zipSha256", "0".repeat(64), "zipSizeBytes", expected.length),
                Map.of("zipSha256", sha256, "zipSizeBytes", expected.length + 1))) {
            assertThatThrownBy(() -> MediaDevInteractiveDemoRuntime.verifiedZip(storedBundle, wrong))
                    .isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class,
                            failure -> assertThat(failure.code()).isEqualTo("DEMO_PACKAGE_DIGEST_MISMATCH"));
        }
        assertThatThrownBy(() -> MediaDevInteractiveDemoRuntime.verifiedZip(storedBundle, Map.of()))
                .isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class,
                        failure -> assertThat(failure.code()).isEqualTo("DEMO_PACKAGE_INVALID"));
    }

    @Test
    void reopenAndZipRequireEveryAuthoredSourceAndItsExactStoredDigest() {
        MediaRuntime runtime = mock(MediaRuntime.class);
        MediaDevVideoRuntime video = mock(MediaDevVideoRuntime.class);
        var packages = new MediaDevInteractiveDemoRuntime(runtime, video);
        MediaArtifact scene = artifact("scene", "video/webm", "a".repeat(64), Map.of());
        MediaArtifact captions = artifact("captions", "text/vtt", "b".repeat(64), Map.of());
        var admitted = new Resolution(Verdict.ADMITTED, Set.of(), List.of("attestation"), "fixture");
        for (MediaArtifact source : List.of(scene, captions)) {
            when(video.source("tenant", "principal", source.artifactId(), source.versionId())).thenReturn(source);
            when(video.admit("tenant", source, MediaSourceAuthorizationContracts.INTERACTIVE_DEMO_PURPOSE)).thenReturn(admitted);
        }
        Map<String, Object> sceneRef = storedSource("nodes[0].video", scene);
        Map<String, Object> captionRef = storedSource("nodes[0].captions", captions);
        String digest = "c".repeat(64);
        Map<String, Object> valid = Map.of("videoSchema", MediaDevInteractiveDemoRuntime.SCHEMA,
                "demo", Map.of("nodes", List.of(Map.of("video", sceneRef, "captions", captionRef))),
                "sources", List.of(sceneRef, captionRef), "parent", sceneRef, "resultSha256", digest);
        when(runtime.artifact("tenant", "principal", "package"))
                .thenReturn(Optional.of(artifact("package", "application/json", digest, valid)));
        assertThat(packages.reopen("tenant", "principal", "package").orElseThrow().admission()).isEqualTo(admitted);

        Map<String, Object> wrongCaptionDigest = new LinkedHashMap<>(captionRef);
        wrongCaptionDigest.put("sha256", "d".repeat(64));
        for (Map<String, Object> change : List.<Map<String, Object>>of(
                Map.of("sources", List.of()),
                Map.of("sources", List.of(sceneRef)),
                Map.of("sources", List.of(sceneRef, Map.of("path", "nodes[0].captions"))),
                Map.of("sources", List.of(sceneRef, wrongCaptionDigest)),
                Map.of("parent", captionRef),
                Map.of("resultSha256", "e".repeat(64)))) {
            Map<String, Object> changed = new LinkedHashMap<>(valid);
            changed.putAll(change);
            when(runtime.artifact("tenant", "principal", "package"))
                    .thenReturn(Optional.of(artifact("package", "application/json", digest, changed)));
            assertInvalidLineage(() -> packages.reopen("tenant", "principal", "package"));
            assertInvalidLineage(() -> packages.packageZip("tenant", "principal", "package"));
        }
    }

    private static Map<String, Object> storedSource(String path, MediaArtifact artifact) {
        Map<String, Object> source = new LinkedHashMap<>(MediaDevVideoRuntime.sourceRef(artifact));
        source.put("path", path);
        return source;
    }

    private static void assertInvalidLineage(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class,
                failure -> assertThat(failure.code()).isEqualTo("DEMO_PACKAGE_LINEAGE_INVALID"));
    }

    @Test
    void embeddedManifestCannotCloseTheScriptElementOrInjectMarkup() {
        String json = "{\"label\":\"</script><script>alert(1)</script> &  \"}";
        String safe = MediaDevInteractiveDemoRuntime.escapeJsonForScript(json);
        assertThat(safe).doesNotContain("<").doesNotContain(">").doesNotContain("&").doesNotContain(" ");
        assertThat(MediaDevInteractiveDemoRuntime.escapeHtml("<b a=\"x\">&")).isEqualTo("&lt;b a=&quot;x&quot;&gt;&amp;");
    }

    @Test
    void aSceneIsLiveOnlyWhenItIsARegisteredRuntimeOutput() {
        assertThat(MediaDevInteractiveDemoRuntime.isLive(artifact("a", "video/webm", "a".repeat(64),
                Map.of("scope", "DEV_ONLY", "fixture", "synthetic-journey-source")))).isFalse();
        assertThat(MediaDevInteractiveDemoRuntime.isLive(artifact("b", "video/mp4", "b".repeat(64),
                Map.of("scope", "DEV_ONLY", "videoSchema", "media.dev.spatial-export.v1")))).isTrue();
        assertThat(MediaDevInteractiveDemoRuntime.isLive(artifact("c", "video/mp4", "c".repeat(64),
                Map.of("videoSchema", "not-a-runtime-schema")))).isFalse();
    }

    @Test
    void aCaptionWrittenForAnotherVideoVersionIsRefusedAndAnUnboundOneIsNot() {
        MediaArtifact scene = artifact("video-1", "video/webm", "d".repeat(64), Map.of());
        MediaArtifact bound = artifact("cap-1", "text/vtt", "e".repeat(64), Map.of("source",
                Map.of("artifactId", "video-1", "artifactVersionId", scene.versionId())));
        MediaArtifact otherVersion = artifact("cap-2", "text/vtt", "f".repeat(64), Map.of("source",
                Map.of("artifactId", "video-1", "artifactVersionId", "sha256:" + "0".repeat(64))));
        MediaArtifact otherVideo = artifact("cap-3", "text/vtt", "1".repeat(64), Map.of("source",
                Map.of("artifactId", "video-9", "artifactVersionId", scene.versionId())));
        MediaArtifact unbound = artifact("cap-4", "text/vtt", "2".repeat(64), Map.of());
        MediaDevInteractiveDemoRuntime.requireCaptionBinding(bound, scene, "nodes[0].captions");
        MediaDevInteractiveDemoRuntime.requireCaptionBinding(unbound, scene, "nodes[0].captions");
        for (MediaArtifact stale : new MediaArtifact[] {otherVersion, otherVideo}) {
            assertThatThrownBy(() -> MediaDevInteractiveDemoRuntime.requireCaptionBinding(stale, scene, "nodes[2].captions"))
                    .isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class, failure -> {
                        assertThat(failure.status()).isEqualTo(422);
                        assertThat(failure.code()).isEqualTo("CAPTION_VERSION_MISMATCH");
                        assertThat(failure.details()).containsEntry("path", "nodes[2].captions");
                        assertThat(failure.details()).containsEntry("sceneVideo",
                                Map.of("artifactId", scene.artifactId(), "artifactVersionId", scene.versionId()));
                    });
        }
    }
}
