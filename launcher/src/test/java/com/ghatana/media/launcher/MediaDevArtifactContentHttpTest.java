package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaJ18RenderContracts;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DEV_ONLY exact-byte artifact content read (full, ranged, version-pinned, bounded) through the real HTTP host. */
class MediaDevArtifactContentHttpTest {
    private static final String TENANT = "tenant-local";
    private static final String PRINCIPAL = "principal-local";
    private static final String OTHER = "principal-other";
    private static final String SECRET = "test-only-dev-project-secret-at-least-32-bytes";
    private static final java.time.Clock CLOCK =
            java.time.Clock.fixed(Instant.parse("2026-11-13T20:00:00Z"), java.time.ZoneOffset.UTC);
    private static final Set<String> ALL = Set.of("media:project:dev:read", "media:artifact:read");
    private static final Set<String> UPLOAD_COMPLETION = Set.of(
            "media:artifact:write", "media:artifact:read");
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    void exactVersionReadsRejectAStoreResultFromAnotherTenant() throws Exception {
        Path root = Files.createTempDirectory("media-dev-content-tenant-");
        var store = mock(com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class);
        when(store.ready()).thenReturn(true);
        var foreign = new MediaArtifact("other-tenant", PRINCIPAL, "artifact-a", "av1_" + "a".repeat(32),
                "source.bin", "application/octet-stream", 1, "b".repeat(64), "object-a", "CONFIDENTIAL",
                Instant.now(), Instant.now().plusSeconds(60), Map.of());
        var reference = MediaArtifactVersionReference.from(foreign);
        when(store.artifact(TENANT, reference)).thenReturn(Optional.of(foreign));
        when(store.artifact(eq(TENANT), eq(reference), any())).thenReturn(Optional.of(foreign));
        try (MediaRuntime runtime = runtime(root, store)) {
            assertThat(runtime.artifact(TENANT, PRINCIPAL, reference)).isEmpty();
            assertThat(runtime.artifact(TENANT, PRINCIPAL, reference, () -> 1_000_000_000L)).isEmpty();
        }
    }

    @Test
    void exactVersionReadDoesNotDependOnTheCurrentArtifactHead() throws Exception {
        Path root = Files.createTempDirectory("media-dev-content-exact-");
        MediaRuntime runtime = org.mockito.Mockito.spy(runtime(root));
        HttpServer server = server(runtime, 1024);
        try {
            byte[] bytes = "immutable source".getBytes(StandardCharsets.UTF_8);
            MediaArtifact artifact = upload(runtime, "exact.bin", "application/octet-stream", bytes);
            doReturn(Optional.empty()).when(runtime).artifact(TENANT, PRINCIPAL, artifact.artifactId());
            var response = get(server, pinnedPath(artifact), PRINCIPAL, ALL, Map.of());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(bytes);
            verify(runtime).artifact(TENANT, PRINCIPAL,
                    new MediaArtifactVersionReference(artifact.artifactId(), artifact.versionId()));
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void servesExactBytesFullAndRangedWithSafeHeaders() throws Exception {
        Path root = Files.createTempDirectory("media-dev-content-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = server(runtime, 1024);
        try {
            byte[] bytes = new byte[300];
            for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 7);
            MediaArtifact png = upload(runtime, "pic.png", "image/png", bytes);
            String path = pinnedPath(png);

            HttpResponse<byte[]> full = get(server, path, PRINCIPAL, ALL, Map.of());
            assertThat(full.statusCode()).isEqualTo(200);
            assertThat(full.body()).isEqualTo(bytes);
            assertThat(full.headers().firstValue("Content-Type")).contains("image/png");
            assertThat(full.headers().firstValue("Content-Length")).contains("300");
            assertThat(full.headers().firstValue("ETag")).contains("\"" + png.version().value() + "\"");
            assertThat(full.headers().firstValue("Cache-Control")).contains("private, no-store");
            assertThat(full.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
            assertThat(full.headers().firstValue("Accept-Ranges")).contains("bytes");
            assertThat(full.headers().firstValue("Content-Disposition")).contains("inline");

            HttpResponse<byte[]> mid = get(server, path, PRINCIPAL, ALL, Map.of("Range", "bytes=10-19"));
            assertThat(mid.statusCode()).isEqualTo(206);
            assertThat(mid.body()).isEqualTo(Arrays.copyOfRange(bytes, 10, 20));
            assertThat(mid.headers().firstValue("Content-Range")).contains("bytes 10-19/300");
            assertThat(mid.headers().firstValue("Content-Length")).contains("10");

            HttpResponse<byte[]> open = get(server, path, PRINCIPAL, ALL, Map.of("Range", "bytes=290-"));
            assertThat(open.statusCode()).isEqualTo(206);
            assertThat(open.body()).isEqualTo(Arrays.copyOfRange(bytes, 290, 300));
            assertThat(open.headers().firstValue("Content-Range")).contains("bytes 290-299/300");

            HttpResponse<byte[]> last = get(server, path, PRINCIPAL, ALL, Map.of("Range", "bytes=299-299"));
            assertThat(last.statusCode()).isEqualTo(206);
            assertThat(last.body()).containsExactly(bytes[299]);

            HttpResponse<byte[]> clipped = get(server, path, PRINCIPAL, ALL, Map.of("Range", "bytes=295-9999"));
            assertThat(clipped.statusCode()).isEqualTo(206);
            assertThat(clipped.headers().firstValue("Content-Range")).contains("bytes 295-299/300");

            HttpResponse<byte[]> suffix = get(server, path, PRINCIPAL, ALL, Map.of("Range", "bytes=-5"));
            assertThat(suffix.statusCode()).isEqualTo(206);
            assertThat(suffix.body()).isEqualTo(Arrays.copyOfRange(bytes, 295, 300));

            for (String bad : List.of("bytes=300-", "bytes=500-600", "bytes=20-10", "bytes=0-1,5-6", "items=0-1")) {
                HttpResponse<byte[]> unsatisfiable = get(server, path, PRINCIPAL, ALL, Map.of("Range", bad));
                assertThat(unsatisfiable.statusCode()).as(bad).isEqualTo(416);
                assertThat(unsatisfiable.headers().firstValue("Content-Range")).contains("bytes */300");
                assertThat(code(unsatisfiable)).isEqualTo("RANGE_NOT_SATISFIABLE");
            }

            // The opaque version ID selects the exact object; If-Match remains the SHA-256 integrity condition.
            String idOnly = "/dev/v1/artifacts/" + png.artifactId() + "/content?versionId="
                    + query(png.versionId());
            assertThat(get(server, idOnly, PRINCIPAL, ALL,
                    Map.of("If-Match", "\"" + png.version().value() + "\"")).body()).isEqualTo(bytes);
            assertThat(get(server, path, PRINCIPAL, ALL, Map.of("If-Match", png.version().value())).statusCode())
                    .isEqualTo(200);
            HttpResponse<byte[]> opaqueIfMatch = get(server, barePath(png), PRINCIPAL, ALL,
                    Map.of("If-Match", png.versionId()));
            assertThat(opaqueIfMatch.statusCode()).isEqualTo(200);
            assertThat(opaqueIfMatch.body()).isEqualTo(bytes);
            assertThat(opaqueIfMatch.headers().firstValue("ETag"))
                    .contains("\"" + png.version().value() + "\"");
            HttpResponse<byte[]> legacyOpaqueVersion = get(server, barePath(png) + "?version=" + query(png.versionId()),
                    PRINCIPAL, ALL, Map.of());
            assertThat(legacyOpaqueVersion.statusCode()).isEqualTo(200);
            assertThat(legacyOpaqueVersion.body()).isEqualTo(bytes);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jobOutputBytesRequireCurrentDelegationAndExactResultBinding() throws Exception {
        Path root = Files.createTempDirectory("media-dev-content-workload-");
        var artifactStore = new LocalMediaRuntimeSupport.FileArtifactStore(root);
        MediaJobStore jobStore = mock(MediaJobStore.class);
        org.mockito.Mockito.doCallRealMethod().when(jobStore)
                .workloadDelegationBinding(any(String.class), any(String.class), anyInt());
        AtomicReference<ProcessingJob> completed = new AtomicReference<>();
        when(jobStore.ready()).thenReturn(true);
        when(jobStore.durable()).thenReturn(false);
        when(jobStore.productionEligible()).thenReturn(false);
        when(jobStore.recoverableAfter(anyInt(), any())).thenReturn(List.of());
        when(jobStore.supportsWorkloadDelegationReferences()).thenReturn(true);
        when(jobStore.workloadDelegationReference(TENANT, "job-content-output", 1))
                .thenReturn(Optional.of("shared-content-delegation-reference"));
        when(jobStore.lifecycleWorkspaceId(TENANT, "job-content-output"))
                .thenReturn(Optional.of("workspace-content-output"));
        when(jobStore.find(TENANT, "job-content-output"))
                .thenAnswer(ignored -> Optional.ofNullable(completed.get()));
        AtomicBoolean current = new AtomicBoolean(true);
        MediaRuntime runtime = runtime(root, artifactStore, jobStore, workloadDelegation(current));
        HttpServer server = server(runtime, 1024);
        try {
            byte[] outputBytes = "delegated-render-output".getBytes(StandardCharsets.UTF_8);
            MediaArtifact output = upload(runtime, "derived.wav", "audio/wav", outputBytes,
                    Map.of("jobId", "job-content-output", "derivation", "TRANSCODE"));
            String exactRef = MediaArtifactVersionReference.from(output).canonicalRef();
            Instant now = Instant.now();
            completed.set(new ProcessingJob("job-content-output", "request-content-output", TENANT, PRINCIPAL,
                    "source-content-output", JobType.TRANSCODE, "local-transcode", JobStatus.COMPLETED,
                    now.minusSeconds(30), now.minusSeconds(29), now,
                    Map.of("outputVersionRefs", List.of(exactRef)), "", 3, "sha256:" + "b".repeat(64),
                    "a".repeat(64), MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                    MediaTranscodeSubmissionSnapshot.OPERATION_VERSION));

            HttpResponse<byte[]> allowed = get(server, pinnedPath(output), PRINCIPAL, ALL, Map.of());
            assertThat(allowed.statusCode()).isEqualTo(200);
            assertThat(allowed.body()).isEqualTo(outputBytes);

            current.set(false);
            HttpResponse<byte[]> revoked = get(server, pinnedPath(output), PRINCIPAL, ALL, Map.of());
            assertThat(revoked.statusCode()).isEqualTo(404);
            assertThat(code(revoked)).isEqualTo("ARTIFACT_NOT_FOUND");
            assertThat(new String(revoked.body(), StandardCharsets.UTF_8)).doesNotContain("delegated-render-output");

            MediaArtifact ordinary = upload(runtime, "owner-upload.wav", "audio/wav", outputBytes);
            HttpResponse<byte[]> ordinaryRead = get(server, pinnedPath(ordinary), PRINCIPAL, ALL, Map.of());
            assertThat(ordinaryRead.statusCode()).isEqualTo(200);
            assertThat(ordinaryRead.body()).isEqualTo(outputBytes);
        } finally {
            server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void refusesMissingStaleOrForeignVersionAndHidesForeignOwners() throws Exception {
        Path root = Files.createTempDirectory("media-dev-content-deny-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = server(runtime, 1024);
        try {
            MediaArtifact art = upload(runtime, "a.bin", "application/octet-stream", "hello world".getBytes(StandardCharsets.UTF_8));
            String bare = "/dev/v1/artifacts/" + art.artifactId() + "/content";
            String version = "?versionId=" + query(art.versionId()) + "&version=" + art.version().value();

            HttpResponse<byte[]> missing = get(server, bare, PRINCIPAL, ALL, Map.of());
            assertThat(missing.statusCode()).isEqualTo(400);
            assertThat(code(missing)).isEqualTo("ARTIFACT_VERSION_ID_REQUIRED");

            HttpResponse<byte[]> missingDigest = get(server, bare + "?versionId=" + query(art.versionId()),
                    PRINCIPAL, ALL, Map.of());
            assertThat(missingDigest.statusCode()).isEqualTo(400);
            assertThat(code(missingDigest)).isEqualTo("ARTIFACT_VERSION_REQUIRED");

            HttpResponse<byte[]> digestOnlyQuery = get(server, bare + "?version=" + art.version().value(),
                    PRINCIPAL, ALL, Map.of());
            assertThat(digestOnlyQuery.statusCode()).isEqualTo(400);
            assertThat(code(digestOnlyQuery)).isEqualTo("ARTIFACT_VERSION_ID_REQUIRED");
            HttpResponse<byte[]> digestOnlyHeader = get(server, bare, PRINCIPAL, ALL,
                    Map.of("If-Match", art.version().value()));
            assertThat(digestOnlyHeader.statusCode()).isEqualTo(400);
            assertThat(code(digestOnlyHeader)).isEqualTo("ARTIFACT_VERSION_ID_REQUIRED");

            HttpResponse<byte[]> malformed = get(server, bare + "?versionId=", PRINCIPAL, ALL, Map.of());
            assertThat(malformed.statusCode()).isEqualTo(400);
            assertThat(code(malformed)).isEqualTo("ARTIFACT_VERSION_ID_INVALID");

            HttpResponse<byte[]> stale = get(server, bare + "?versionId=" + query(art.versionId())
                    + "&version=sha256:" + "0".repeat(64), PRINCIPAL, ALL, Map.of());
            assertThat(stale.statusCode()).isEqualTo(412);
            assertThat(code(stale)).isEqualTo("ARTIFACT_VERSION_MISMATCH");

            // A different valid opaque ID cannot alias the same digest, even when the bytes would hash identically.
            HttpResponse<byte[]> wrongIdSameDigest = get(server, bare + "?versionId=other-owner-version&version="
                            + art.version().value(), PRINCIPAL, ALL, Map.of());
            assertThat(wrongIdSameDigest.statusCode()).isEqualTo(412);
            assertThat(code(wrongIdSameDigest)).isEqualTo("ARTIFACT_VERSION_ID_MISMATCH");
            assertThat(new String(wrongIdSameDigest.body(), StandardCharsets.UTF_8)).doesNotContain("hello world");

            HttpResponse<byte[]> conflictingIds = get(server, bare + "?versionId=" + query(art.versionId())
                    + "&version=other-owner-version", PRINCIPAL, ALL, Map.of());
            assertThat(conflictingIds.statusCode()).isEqualTo(412);
            assertThat(code(conflictingIds)).isEqualTo("ARTIFACT_VERSION_ID_MISMATCH");
            HttpResponse<byte[]> conflictingHeaderId = get(server, bare + "?versionId=" + query(art.versionId()),
                    PRINCIPAL, ALL, Map.of("If-Match", "other-owner-version"));
            assertThat(conflictingHeaderId.statusCode()).isEqualTo(412);
            assertThat(code(conflictingHeaderId)).isEqualTo("ARTIFACT_VERSION_ID_MISMATCH");

            for (String invalidIfMatch : List.of("*", "W/\"" + art.versionId() + "\"",
                    "\"first-version\", \"second-version\"")) {
                HttpResponse<byte[]> invalidConditional = get(server, bare, PRINCIPAL, ALL,
                        Map.of("If-Match", invalidIfMatch));
                assertThat(invalidConditional.statusCode()).as(invalidIfMatch).isEqualTo(400);
                assertThat(code(invalidConditional)).isEqualTo("ARTIFACT_VERSION_INVALID");
            }

            HttpResponse<byte[]> malformedId = get(server, bare + "?versionId=sha256%3A" + "0".repeat(64)
                    + "&version=" + art.version().value(), PRINCIPAL, ALL, Map.of());
            assertThat(malformedId.statusCode()).isEqualTo(400);
            assertThat(code(malformedId)).isEqualTo("ARTIFACT_VERSION_ID_INVALID");

            HttpResponse<byte[]> disagree = get(server, bare + version, PRINCIPAL, ALL,
                    Map.of("If-Match", "sha256:" + "1".repeat(64)));
            assertThat(disagree.statusCode()).isEqualTo(412);

            HttpResponse<byte[]> foreign = get(server, bare + version, OTHER, ALL, Map.of());
            assertThat(foreign.statusCode()).isEqualTo(404);
            HttpResponse<byte[]> unknown = get(server, "/dev/v1/artifacts/does-not-exist/content" + version,
                    PRINCIPAL, ALL, Map.of());
            assertThat(unknown.statusCode()).isEqualTo(404);
            assertThat(new String(foreign.body(), StandardCharsets.UTF_8))
                    .doesNotContain("hello").doesNotContain(art.sha256());

            // Filter permission missing -> 403; handler artifact permission missing -> 403.
            assertThat(get(server, bare + version, PRINCIPAL, Set.of("media:artifact:read"), Map.of()).statusCode())
                    .isEqualTo(403);
            HttpResponse<byte[]> noArtifact = get(server, bare + version, PRINCIPAL,
                    Set.of("media:project:dev:read"), Map.of());
            assertThat(noArtifact.statusCode()).isEqualTo(403);
            assertThat(code(noArtifact)).isEqualTo("ARTIFACT_PERMISSION_REQUIRED");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void enforcesCeilingAndAttachmentDispositionForUnsafeTypes() throws Exception {
        Path root = Files.createTempDirectory("media-dev-content-ceiling-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = server(runtime, 64);
        try {
            byte[] big = new byte[200];
            Arrays.fill(big, (byte) 'x');
            MediaArtifact html = upload(runtime, "evil\"name.html", "text/html", big);
            String path = pinnedPath(html);

            HttpResponse<byte[]> over = get(server, path, PRINCIPAL, ALL, Map.of());
            assertThat(over.statusCode()).isEqualTo(413);
            assertThat(code(over)).isEqualTo("ARTIFACT_CONTENT_TOO_LARGE");
            assertThat(new String(over.body(), StandardCharsets.UTF_8)).doesNotContain("xxxxxxxx");

            HttpResponse<byte[]> bigRange = get(server, path, PRINCIPAL, ALL, Map.of("Range", "bytes=0-99"));
            assertThat(bigRange.statusCode()).isEqualTo(413);

            HttpResponse<byte[]> ok = get(server, path, PRINCIPAL, ALL, Map.of("Range", "bytes=0-63"));
            assertThat(ok.statusCode()).isEqualTo(206);
            assertThat(ok.body()).hasSize(64);
            assertThat(ok.headers().firstValue("Content-Type")).contains("text/html");
            assertThat(ok.headers().firstValue("Content-Disposition").orElseThrow())
                    .startsWith("attachment; filename=\"").doesNotContain("evil\"name");
            assertThat(ok.headers().firstValue("X-Content-Type-Options")).contains("nosniff");

            assertThat(MediaDevArtifactContentRoutes.inlineSafe("video/mp4")).isTrue();
            assertThat(MediaDevArtifactContentRoutes.inlineSafe("audio/wav; charset=x")).isTrue();
            assertThat(MediaDevArtifactContentRoutes.inlineSafe("image/svg+xml")).isFalse();
            assertThat(MediaDevArtifactContentRoutes.inlineSafe("model/gltf-binary")).isFalse();
            assertThat(MediaDevArtifactContentRoutes.inlineSafe("application/pdf")).isFalse();

            HttpResponse<byte[]> post = send(server, "POST", path, PRINCIPAL, ALL, Map.of());
            assertThat(post.statusCode()).isIn(403, 405);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void releasesNoBytesWhenStoredContentFailsVerification() throws Exception {
        Path root = Files.createTempDirectory("media-dev-content-corrupt-");
        var fileStore = new LocalMediaRuntimeSupport.FileArtifactStore(root);
        // Readiness probes would otherwise mask the content-verification path under test.
        com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore alwaysReady =
                (com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore) java.lang.reflect.Proxy
                        .newProxyInstance(getClass().getClassLoader(),
                                new Class<?>[] {com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class},
                                (proxy, method, args) -> {
                                    if ("ready".equals(method.getName())) return true;
                                    try { return method.invoke(fileStore, args); }
                                    catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                                });
        MediaRuntime runtime = runtime(root, alwaysReady);
        HttpServer server = server(runtime, 1024);
        try {
            byte[] bytes = "0123456789".repeat(10).getBytes(StandardCharsets.UTF_8);
            MediaArtifact art = upload(runtime, "c.bin", "application/octet-stream", bytes);
            String path = pinnedPath(art);
            assertThat(get(server, path, PRINCIPAL, ALL, Map.of()).statusCode()).isEqualTo(200);
            // Corrupt every stored object file in place (same length, different bytes).
            try (var files = Files.walk(root.resolve("artifacts"))) {
                for (Path file : files.filter(Files::isRegularFile)
                        .filter(f -> {
                            try { return Files.size(f) == bytes.length; } catch (Exception e) { return false; }
                        }).toList()) {
                    byte[] flipped = Files.readAllBytes(file);
                    flipped[0] ^= 0x55;
                    Files.write(file, flipped);
                }
            }
            for (Map<String, String> headers : List.of(Map.<String, String>of(), Map.of("Range", "bytes=0-9"))) {
                HttpResponse<byte[]> corrupt = get(server, path, PRINCIPAL, ALL, headers);
                assertThat(corrupt.statusCode()).isIn(409, 500);
                assertThat(code(corrupt)).isEqualTo("ARTIFACT_CONTENT_INTEGRITY_FAILED");
                assertThat(new String(corrupt.body(), StandardCharsets.UTF_8)).doesNotContain("0123456789");
                assertThat(corrupt.headers().firstValue("Content-Range")).isEmpty();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void inspectsExactArtifactVersionMetadataWithUnknownDispositionAndScopedDenials() throws Exception {
        Path root = Files.createTempDirectory("media-dev-version-metadata-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = server(runtime, 1024);
        try {
            byte[] bytes = "opaque fixture bytes".getBytes(StandardCharsets.UTF_8);
            MediaArtifact artifact = upload(runtime, "inspection.wav", "audio/wav", bytes);
            String base = "/dev/v1/artifacts/" + artifact.artifactId() + "/metadata?versionId="
                    + query(artifact.versionId());

            HttpResponse<byte[]> success = get(server, base, PRINCIPAL, ALL, Map.of());
            assertThat(success.statusCode()).isEqualTo(200);
            assertThat(success.headers().firstValue("Cache-Control")).contains("private, no-store");
            Map<String, Object> result = JSON.readValue(success.body(), new TypeReference<Map<String, Object>>() { });
            assertThat(result.keySet()).containsExactlyInAnyOrder("operationRef", "outcome", "observedAt", "outputs");
            assertThat(result).containsEntry("operationRef", "media.operation-slice.inspect-artifact-version")
                    .containsEntry("outcome", "SUCCEEDED");
            assertThat(Instant.parse((String) result.get("observedAt"))).isNotNull();
            @SuppressWarnings("unchecked") List<Map<String, Object>> outputs = (List<Map<String, Object>>) result.get("outputs");
            assertThat(outputs).hasSize(2);
            assertThat(outputs.get(0)).containsEntry("artifactType", "authorized-artifact-version-summary");
            @SuppressWarnings("unchecked") Map<String, Object> summary = (Map<String, Object>) outputs.get(0).get("payload");
            assertThat(summary).containsEntry("artifactId", artifact.artifactId())
                    .containsEntry("versionId", artifact.versionId())
                    .containsEntry("declaredMediaType", "audio/wav")
                    .containsEntry("declaredByteLength", bytes.length)
                    .doesNotContainKeys("sha256", "objectReference", "metadata", "fileName");
            assertThat(outputs.get(1)).containsEntry("artifactType", "integrity-and-lifecycle-disposition");
            @SuppressWarnings("unchecked") Map<String, Object> dispositionPayload =
                    (Map<String, Object>) outputs.get(1).get("payload");
            @SuppressWarnings("unchecked") Map<String, Object> disposition =
                    (Map<String, Object>) dispositionPayload.get("value");
            assertThat(disposition).containsEntry("integrityDisposition", "UNKNOWN")
                    .containsEntry("lifecycleDisposition", "UNKNOWN");
            String responseText = new String(success.body(), StandardCharsets.UTF_8);
            assertThat(responseText).doesNotContain(new String(bytes, StandardCharsets.UTF_8), artifact.sha256(),
                    artifact.objectReference());

            HttpResponse<byte[]> stale = get(server, "/dev/v1/artifacts/" + artifact.artifactId()
                    + "/metadata?versionId=av1_stale", PRINCIPAL, ALL, Map.of());
            HttpResponse<byte[]> foreign = get(server, base, OTHER, ALL, Map.of());
            assertThat(stale.statusCode()).isEqualTo(404);
            assertThat(foreign.statusCode()).isEqualTo(404);
            assertThat(code(stale)).isEqualTo("NOT_FOUND_IN_CALLER_SCOPE");
            assertThat(code(foreign)).isEqualTo("NOT_FOUND_IN_CALLER_SCOPE");
            assertThat(errorMessage(stale)).isEqualTo(errorMessage(foreign));

            HttpResponse<byte[]> malformed = get(server, base + "&tenantId=caller", PRINCIPAL, ALL, Map.of());
            assertThat(malformed.statusCode()).isEqualTo(400);
            assertThat(code(malformed)).isEqualTo("INVALID_REQUEST");
            HttpResponse<byte[]> denied = get(server, base, PRINCIPAL, Set.of("media:project:dev:read"), Map.of());
            assertThat(denied.statusCode()).isEqualTo(403);
            assertThat(code(denied)).isEqualTo("ACCESS_DENIED");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void j18MetadataRequiresCurrentReadabilityWhileLegacyMetadataBehaviorIsPreserved() throws Exception {
        Path root = Files.createTempDirectory("media-dev-j18-version-metadata-");
        MediaRuntime runtime = org.mockito.Mockito.spy(runtime(root));
        HttpServer server = server(runtime, 1024);
        try {
            MediaArtifact j18 = recorderMetadataArtifact(
                    "j18-render-output", "j18-output-v1", MediaJ18RenderContracts.J18_MULTITRACK_PROFILE_REF);
            MediaArtifact legacy = recorderMetadataArtifact(
                    "legacy-render-output", "legacy-output-v1", "media.studio.profile.legacy-recorder-render");
            doReturn(Optional.of(j18)).when(runtime).artifact(TENANT, PRINCIPAL,
                    new MediaArtifactVersionReference(j18.artifactId(), j18.versionId()));
            doReturn(Optional.of(legacy)).when(runtime).artifact(TENANT, PRINCIPAL,
                    new MediaArtifactVersionReference(legacy.artifactId(), legacy.versionId()));

            AtomicBoolean j18RightsCurrent = new AtomicBoolean(true);
            doAnswer(invocation -> {
                AuthenticatedPrincipal reader = invocation.getArgument(1);
                return j18RightsCurrent.get() && reader != null
                        && TENANT.equals(reader.tenantId()) && PRINCIPAL.equals(reader.principalId());
            }).when(runtime).recorderOutputReadable(eq(j18), any());
            doReturn(false).when(runtime).recorderOutputReadable(eq(legacy), any());

            String j18Path = metadataPath(j18);
            HttpResponse<byte[]> readable = get(server, j18Path, PRINCIPAL, ALL, Map.of());
            assertThat(readable.statusCode()).isEqualTo(200);
            verify(runtime).recorderOutputReadable(eq(j18), any());

            j18RightsCurrent.set(false);
            HttpResponse<byte[]> revoked = get(server, j18Path, PRINCIPAL, ALL, Map.of());
            assertThat(revoked.statusCode()).isEqualTo(404);
            assertThat(code(revoked)).isEqualTo("NOT_FOUND_IN_CALLER_SCOPE");
            assertThat(new String(revoked.body(), StandardCharsets.UTF_8))
                    .doesNotContain(j18.artifactId(), j18.versionId());
            verify(runtime, org.mockito.Mockito.times(2)).recorderOutputReadable(eq(j18), any());

            // The current-rights recheck is deliberately scoped to the canonical J18 profile.
            HttpResponse<byte[]> legacyMetadata = get(server, metadataPath(legacy), PRINCIPAL, ALL, Map.of());
            assertThat(legacyMetadata.statusCode()).isEqualTo(200);
            verify(runtime, never()).recorderOutputReadable(eq(legacy), any());
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void devOnlyUploadCompletionReturnsExactP1VersionReferenceAndReplaysSameTuple() throws Exception {
        Path root = Files.createTempDirectory("media-dev-upload-completion-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = server(runtime, 1024);
        try {
            byte[] bytes = "J02 completion projection fixture".getBytes(StandardCharsets.UTF_8);
            String digest = HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            var session = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "source.wav", "audio/wav",
                    bytes.length, digest, "INTERNAL", Duration.ofMinutes(10), Map.of()), "j02-completion-projection");
            String path = "/dev/v1/artifacts/uploads/" + session.uploadId() + "/completion";

            HttpResponse<byte[]> incomplete = send(server, "POST", path, PRINCIPAL, UPLOAD_COMPLETION, Map.of());
            assertThat(incomplete.statusCode()).isEqualTo(409);
            Map<String, Object> rejected = JSON.readValue(
                    incomplete.body(), new TypeReference<Map<String, Object>>() { });
            assertThat(rejected).containsEntry("operationRef", "media.operation-slice.complete-upload")
                    .containsEntry("outcome", "REJECTED");
            assertThat(rejected).containsEntry("outputs", List.of());
            assertThat(runtime.upload(TENANT, PRINCIPAL, session.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);

            HttpResponse<byte[]> query = send(server, "POST", path + "?latest=true", PRINCIPAL,
                    UPLOAD_COMPLETION, Map.of());
            assertThat(query.statusCode()).isEqualTo(400);
            HttpResponse<byte[]> body = sendBody(server, "POST", path, PRINCIPAL, UPLOAD_COMPLETION,
                    "unexpected".getBytes(StandardCharsets.UTF_8));
            assertThat(body.statusCode()).isEqualTo(400);
            assertThat(runtime.upload(TENANT, PRINCIPAL, session.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);

            runtime.appendChunk(TENANT, PRINCIPAL, session.uploadId(), 0, bytes);
            Set<String> noRead = Set.of("media:artifact:write");
            HttpResponse<byte[]> deniedRead = send(server, "POST", path, PRINCIPAL, noRead, Map.of());
            assertThat(deniedRead.statusCode()).isEqualTo(403);
            assertThat(runtime.upload(TENANT, PRINCIPAL, session.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.OPEN);

            HttpResponse<byte[]> completed = send(server, "POST", path, PRINCIPAL, UPLOAD_COMPLETION, Map.of());
            assertThat(completed.statusCode()).as(new String(completed.body(), StandardCharsets.UTF_8))
                    .isEqualTo(201);
            Map<String, Object> result = JSON.readValue(
                    completed.body(), new TypeReference<Map<String, Object>>() { });
            assertThat(result.keySet()).containsExactlyInAnyOrder("operationRef", "outcome", "observedAt", "outputs");
            assertThat(result).containsEntry("operationRef", "media.operation-slice.complete-upload")
                    .containsEntry("outcome", "SUCCEEDED");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> outputs = (List<Map<String, Object>>) result.get("outputs");
            assertThat(outputs).hasSize(1);
            assertThat(outputs.getFirst()).containsEntry(
                    "artifactType", "artifact-version-reference-only-after-owner-confirmed-registration");
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) outputs.getFirst().get("payload");
            assertThat(payload.keySet()).containsExactlyInAnyOrder("artifactId", "versionId");
            String artifactId = (String) payload.get("artifactId");
            String versionId = (String) payload.get("versionId");
            assertThat(versionId).isNotBlank().doesNotStartWith("sha256:").isNotEqualTo(digest);
            assertThat(runtime.artifact(TENANT, PRINCIPAL, artifactId).orElseThrow().versionId()).isEqualTo(versionId);
            String responseText = new String(completed.body(), StandardCharsets.UTF_8);
            assertThat(responseText).doesNotContain(digest, "objectReference", "source.wav");

            HttpResponse<byte[]> replay = send(server, "POST", path, PRINCIPAL, UPLOAD_COMPLETION, Map.of());
            assertThat(replay.statusCode()).isEqualTo(201);
            Map<String, Object> replayResult = JSON.readValue(
                    replay.body(), new TypeReference<Map<String, Object>>() { });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> replayOutputs = (List<Map<String, Object>>) replayResult.get("outputs");
            @SuppressWarnings("unchecked")
            Map<String, Object> replayPayload = (Map<String, Object>) replayOutputs.getFirst().get("payload");
            assertThat(replayPayload).containsEntry("artifactId", artifactId).containsEntry("versionId", versionId);

            HttpResponse<byte[]> foreign = send(server, "POST", path, OTHER, UPLOAD_COMPLETION, Map.of());
            assertThat(foreign.statusCode()).isEqualTo(404);
            assertThat(new String(foreign.body(), StandardCharsets.UTF_8)).doesNotContain(artifactId, versionId);
            assertThat(MediaRouteManifest.requiredPermission("POST", path)).isNull();
            assertThat(MediaRouteManifest.isKnownPath(path)).isFalse();
            assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", path))
                    .isEqualTo("media:artifact:write");
        } finally {
            server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void devOnlyUploadCompletionMapsDurableIntegrityAbortToRejectedWithoutArtifactOutput() throws Exception {
        Path root = Files.createTempDirectory("media-dev-upload-completion-integrity-");
        MediaRuntime runtime = runtime(root);
        HttpServer server = server(runtime, 1024);
        try {
            byte[] expected = "expected upload bytes".getBytes(StandardCharsets.UTF_8);
            byte[] received = "tampered upload bytes".getBytes(StandardCharsets.UTF_8);
            assertThat(received).hasSize(expected.length);
            String expectedDigest = HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(expected));
            var session = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "integrity.wav", "audio/wav",
                    expected.length, expectedDigest, "INTERNAL", Duration.ofMinutes(10), Map.of()),
                    "j02-completion-integrity-mismatch");
            runtime.appendChunk(TENANT, PRINCIPAL, session.uploadId(), 0, received);

            HttpResponse<byte[]> response = send(server, "POST",
                    "/dev/v1/artifacts/uploads/" + session.uploadId() + "/completion",
                    PRINCIPAL, UPLOAD_COMPLETION, Map.of());
            assertThat(response.statusCode()).isEqualTo(409);
            Map<String, Object> result = JSON.readValue(response.body(), new TypeReference<Map<String, Object>>() { });
            assertThat(result).containsEntry("operationRef", "media.operation-slice.complete-upload")
                    .containsEntry("outcome", "REJECTED")
                    .containsEntry("outputs", List.of());
            assertThat(runtime.upload(TENANT, PRINCIPAL, session.uploadId()).orElseThrow().status())
                    .isEqualTo(com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.ABORTED);
            String responseText = new String(response.body(), StandardCharsets.UTF_8);
            assertThat(responseText).doesNotContain("artifactId", "versionId", "objectReference",
                    expectedDigest);
        } finally {
            server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void devOnlyUploadCompletionKeepsRuntimeFailureUnknownWithoutArtifactOutput() throws Exception {
        Path root = Files.createTempDirectory("media-dev-upload-completion-unknown-");
        var fileStore = new LocalMediaRuntimeSupport.FileArtifactStore(root);
        var uncertainStore = (com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore)
                java.lang.reflect.Proxy.newProxyInstance(
                        com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class.getClassLoader(),
                        new Class<?>[] {com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class},
                        (proxy, method, args) -> {
                            if ("ready".equals(method.getName())) return true;
                            if ("completeWithDisposition".equals(method.getName())) {
                                throw new IllegalStateException("simulated completion acknowledgement loss");
                            }
                            try {
                                return method.invoke(fileStore, args);
                            } catch (java.lang.reflect.InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
        MediaRuntime runtime = runtime(root, uncertainStore);
        HttpServer server = server(runtime, 1024);
        try {
            byte[] bytes = "J02 unknown completion fixture".getBytes(StandardCharsets.UTF_8);
            String digest = HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            var session = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "unknown.wav", "audio/wav",
                    bytes.length, digest, "INTERNAL", Duration.ofMinutes(10), Map.of()), "j02-completion-unknown");
            runtime.appendChunk(TENANT, PRINCIPAL, session.uploadId(), 0, bytes);

            HttpResponse<byte[]> response = send(server, "POST",
                    "/dev/v1/artifacts/uploads/" + session.uploadId() + "/completion",
                    PRINCIPAL, UPLOAD_COMPLETION, Map.of());
            assertThat(response.statusCode()).isEqualTo(503);
            Map<String, Object> result = JSON.readValue(response.body(), new TypeReference<Map<String, Object>>() { });
            assertThat(result).containsEntry("operationRef", "media.operation-slice.complete-upload")
                    .containsEntry("outcome", "UNKNOWN_OUTCOME")
                    .containsEntry("outputs", List.of())
                    .containsKey("uncertainty");
            String responseText = new String(response.body(), StandardCharsets.UTF_8);
            assertThat(responseText).doesNotContain(digest, "artifactId", "versionId", "objectReference");
        } finally {
            server.stop(0);
            runtime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    // ---------- helpers ----------

    private static String code(HttpResponse<byte[]> response) throws Exception {
        Map<String, Object> body = JSON.readValue(response.body(), new TypeReference<Map<String, Object>>() { });
        @SuppressWarnings("unchecked") Map<String, Object> error = (Map<String, Object>) body.get("error");
        return (String) error.get("code");
    }

    private static String errorMessage(HttpResponse<byte[]> response) throws Exception {
        Map<String, Object> body = JSON.readValue(response.body(), new TypeReference<Map<String, Object>>() { });
        @SuppressWarnings("unchecked") Map<String, Object> error = (Map<String, Object>) body.get("error");
        return (String) error.get("message");
    }

    private static String pinnedPath(MediaArtifact artifact) {
        return "/dev/v1/artifacts/" + artifact.artifactId() + "/content?versionId=" + query(artifact.versionId())
                + "&version=" + artifact.version().value();
    }

    private static String metadataPath(MediaArtifact artifact) {
        return "/dev/v1/artifacts/" + artifact.artifactId() + "/metadata?versionId="
                + query(artifact.versionId());
    }

    private static MediaArtifact recorderMetadataArtifact(String artifactId, String versionId, String profileRef) {
        return new MediaArtifact(TENANT, PRINCIPAL, artifactId, versionId, "render.mp4", "video/mp4", 128,
                "a".repeat(64), "test-only://canonical-render/" + artifactId, "INTERNAL",
                Instant.parse("2026-11-13T19:59:00Z"), Instant.parse("2026-11-13T21:00:00Z"),
                Map.of("renderSchema", "media.recorder.canonical-render-output.v1",
                        "renderProfileRef", profileRef, "jobId", "test-only-job-" + artifactId));
    }

    private static String barePath(MediaArtifact artifact) {
        return "/dev/v1/artifacts/" + artifact.artifactId() + "/content";
    }

    private static String query(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes)
            throws Exception {
        return upload(runtime, name, contentType, bytes, Map.of());
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes,
                                        Map<String, Object> metadata) throws Exception {
        String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        var session = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, name, contentType, bytes.length,
                digest, "INTERNAL", Duration.ofMinutes(30), metadata), "key-" + name + bytes.length);
        int chunk = runtime.config().maximumChunkBytes();
        for (int offset = 0, index = 0; offset < bytes.length; offset += chunk, index++) {
            runtime.appendChunk(TENANT, PRINCIPAL, session.uploadId(), index,
                    Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)));
        }
        return runtime.completeUpload(TENANT, PRINCIPAL, session.uploadId());
    }

    private static MediaRuntime runtime(Path root) {
        return runtime(root, new LocalMediaRuntimeSupport.FileArtifactStore(root));
    }

    private static MediaRuntime runtime(Path root,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore store) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                store,
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new NoEffectProvider()), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    private static MediaRuntime runtime(Path root,
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore artifactStore,
            MediaJobStore jobStore, MediaJobWorkloadDelegation delegation) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                artifactStore, jobStore, new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)),
                MediaLifecyclePublisher.disabled(), List.of(new NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                null, null, java.time.Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                null, null, delegation);
    }

    private static MediaJobWorkloadDelegation workloadDelegation(AtomicBoolean current) {
        WorkloadDelegationGateway gateway = new WorkloadDelegationGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                return Optional.empty();
            }
            @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                if (!current.get()) return Optional.of(Outcome.denied(Decision.DENIED));
                Instant checkedAt = Instant.now();
                return Optional.of(new Outcome(Decision.ALLOWED,
                        "shared-content-delegation-reference", request.jobId(), request.attempt(),
                        request.operationRef(), request.operationVersion(), request.operationScope(),
                        "membership-revision-1", checkedAt, checkedAt.plusSeconds(60)));
            }
        };
        return new MediaJobWorkloadDelegation(gateway, new MediaJobWorkloadDelegation.WorkerTokenSource() {
            @Override public boolean ready() { return true; }
            @Override public String currentToken() { return "worker-test-token"; }
        }, java.time.Clock.systemUTC());
    }

    private static HttpServer server(MediaRuntime runtime, long ceiling) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, null, (MediaDevReviewRuntime) null)
                .withDevArtifactContentCeiling(ceiling);
        server.createContext("/", new MediaSecurityFilter(handler, "dev",
                Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_DEV_JWT_HMAC_SECRET", SECRET), CLOCK));
        server.start();
        return server;
    }

    private static HttpResponse<byte[]> get(HttpServer server, String path, String principal, Set<String> permissions,
                                            Map<String, String> headers) throws Exception {
        return send(server, "GET", path, principal, permissions, headers);
    }

    private static HttpResponse<byte[]> send(HttpServer server, String method, String path, String principal,
                                             Set<String> permissions, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                .header("Authorization", "Bearer " + token(principal, permissions))
                .header("X-Tenant-Id", TENANT);
        headers.forEach(request::header);
        request.method(method, HttpRequest.BodyPublishers.noBody());
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpResponse<byte[]> sendBody(HttpServer server, String method, String path, String principal,
                                                 Set<String> permissions, byte[] body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                .header("Authorization", "Bearer " + token(principal, permissions))
                .header("X-Tenant-Id", TENANT)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String token(String principal, Set<String> permissions) throws Exception {
        String permissionJson = permissions.stream().sorted().map(p -> "\"" + p + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String payload = "{\"sub\":\"" + principal + "\",\"tenant_id\":\"" + TENANT
                + "\",\"iss\":\"urn:ghatana:media:dev-only\",\"aud\":\"ghatana-media-dev\",\"dev_only\":true,"
                + "\"iat\":" + CLOCK.instant().getEpochSecond() + ",\"exp\":"
                + CLOCK.instant().plusSeconds(120).getEpochSecond() + ",\"permissions\":[" + permissionJson + "]}";
        String signingInput = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}") + "." + encode(payload);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final class NoEffectProvider implements MediaProcessingProvider {
        @Override public String providerId() { return "dev-content-http-no-effect"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public java.util.concurrent.CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return java.util.concurrent.CompletableFuture.failedFuture(new AssertionError("content reads must not process"));
        }
    }
}
