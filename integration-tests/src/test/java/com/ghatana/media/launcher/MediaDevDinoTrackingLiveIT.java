package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.LocalVisionSidecarProcess;
import com.ghatana.audio.video.vision.tracking.SourceBox;
import com.ghatana.media.runtime.MediaRightsConsentContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.FutureTask;

import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import tools.jackson.core.type.TypeReference;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static org.assertj.core.api.Assertions.assertThat;


/** Real DEV-only hosted tracking of a licensed development image derivative. */
@Tag("integration")
class MediaDevDinoTrackingLiveIT {
    @TempDir Path work;

    @Test void licensedDevelopmentSourceTracksThroughAuthorizedHostedRoute() throws Exception {
        String root = System.getenv("MEDIA_DINO_SMOKE_REPO");
        String python = System.getenv("MEDIA_DINO_SMOKE_PYTHON");
        String model = System.getenv("MEDIA_DINO_SMOKE_MODEL_DIR");
        assertThat(root).as("MEDIA_DINO_SMOKE_REPO").isNotBlank();
        assertThat(python).as("MEDIA_DINO_SMOKE_PYTHON").isNotBlank();
        assertThat(model).as("MEDIA_DINO_SMOKE_MODEL_DIR").isNotBlank();
        Path repo = Path.of(root).toAbsolutePath(), pack = repo.resolve("examples/media-reference-pack/open-images-vision-development-v1");
        assertThat(sha256(Files.readAllBytes(pack.resolve("manifest.json"))))
                .isEqualTo("3051f22bfaa647a04db13f1635c2e79cbcd5a97158180eeeaa949cb2ce7a3243");
        assertThat(sha256(Files.readAllBytes(pack.resolve("license-admission.json"))))
                .isEqualTo("cac2f1137aec8e83ddbfe090a8ecb573c6a33661632a665e7ed30479e7598980");
        assertThat(sha256(Files.readAllBytes(pack.resolve("268f2cec5f170637.jpg"))))
                .isEqualTo("892b43556500eef2b71e0ec98f369382eee93b77e4350e21534021d0ab7e5c81");

        // Reuse the development probe's licensed derivative and independent box transforms.
        String fixture = """
                import importlib.util, json, pathlib, sys
                repo, work = map(pathlib.Path, sys.argv[1:3])
                spec = importlib.util.spec_from_file_location("geometry", repo / "scripts/qualification/verify-grounding-dino-geometry-tracking.py")
                g = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(g)
                g.PACK = repo / "examples/media-reference-pack/open-images-vision-development-v1"
                admitted = g.open_images_license.verify_local(g.PACK)
                assert "268f2cec5f170637" in {r["imageId"] for r in admitted["records"]}
                sample = next(s for s in json.loads((g.PACK / "manifest.json").read_text())["samples"] if s["imageId"] == "268f2cec5f170637")
                assert sample["targetLabel"] == "dog"
                from PIL import Image, ImageOps
                video, transforms, (sw, sh) = g.video_fixture(work, sample, sys.argv[3], Image, ImageOps)
                # The source probe uses B-frames and can report a container duration
                # ending at the final PTS. Give Chromium a presentable final frame.
                g.run([sys.argv[3], "-nostdin", "-v", "error", "-i", video, "-fps_mode", "vfr",
                       "-c:v", "libx264", "-bf", "0", "-threads", "1", "-pix_fmt", "yuv420p",
                       "-video_track_timescale", "1000", "-t", "0.28", "-y", work / "browser.mp4"])
                gold = [[[x + b[0]*sw, y + b[1]*sh, x + b[2]*sw, y + b[3]*sh] for b in g.truth(sample)] for x, y in transforms]
                (work / "gold.json").write_text(json.dumps(gold))
                """;
        Path log = work.resolve("fixture.log");
        String ffmpeg = System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFMPEG", "/usr/bin/ffmpeg");
        String ffprobe = System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFPROBE", "/usr/bin/ffprobe");
        Process process = new ProcessBuilder(python, "-c", fixture, repo.toString(), work.toString(), ffmpeg)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(Files.readString(log)).isZero();
        byte[] video = Files.readAllBytes(work.resolve("browser.mp4"));
        var gold = JsonMapper.builder().build().readTree(Files.readAllBytes(work.resolve("gold.json")));
        assertThat(gold.size()).isEqualTo(4);
        var sourceRef = new AtomicReference<MediaArtifact>();
        var revoked = new AtomicBoolean(false);
        var resolver = new MediaRightsConsentContracts.RightsConsentResolver() {
            @Override public String resolverId() { return "licensed-dev-source-fixture"; }
            @Override public boolean ready() { return true; }
            @Override public MediaRightsConsentContracts.Resolution resolve(MediaRightsConsentContracts.ResolutionRequest r) {
                MediaArtifact source = sourceRef.get();
                if (source == null || !r.tenantId().equals(source.tenantId()) || !r.artifactId().equals(source.artifactId())
                        || !r.artifactVersion().equals(source.versionId())
                        || !r.contentSha256().equals(source.sha256()) || !r.purpose().equals("vision.track")
                        || r.scope() != MediaRightsConsentContracts.Scope.PROCESSING) {
                    return MediaRightsConsentContracts.Resolution.unavailable(resolverId());
                }
                if (revoked.get()) return new MediaRightsConsentContracts.Resolution(
                        MediaRightsConsentContracts.Verdict.REVOKED, Set.of(), List.of(), resolverId());
                return new MediaRightsConsentContracts.Resolution(MediaRightsConsentContracts.Verdict.ADMITTED, Set.of(),
                        List.of("test-only-licensed-dev-source"), resolverId());
            }
        };
        try (var sidecar = LocalVisionSidecarProcess.start(Path.of(python), repo.resolve(
                "tools/model-runtimes/vision/grounding_dino_sidecar.py"), Path.of(model), Duration.ofMinutes(3))) {
            var runtime = runtime(work.resolve("store"));
            assertThat(MediaDevVisionRuntime.compose(runtime, Map.of(), resolver, MediaDevRequestLedger.inMemory(), null)).isEmpty();
            var env = Map.of("MEDIA_DEV_GROUNDING_DINO_TRACKING", "true",
                    MediaDevGroundingDinoComposition.URL, sidecar.baseUri().toString(),
                    MediaDevGroundingDinoComposition.TOKEN, sidecar.token(),
                    MediaDevGroundingDinoComposition.TARGET, "dog",
                    MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg,
                    MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe);
            var server = serverWith(runtime, resolver, env);
            try {
                var status = map(get(server, "/dev/v1/vision/status", PRINCIPAL, ALL));
                assertThat(obj(status.get("florence"))).containsEntry("state", "NOT_CONFIGURED");
                assertThat(obj(status.get("qwen"))).containsEntry("state", "NOT_CONFIGURED");
                var source = upload(runtime, "licensed-dogs.mp4", "video/mp4", video);
                sourceRef.set(source);
                var body = Map.<String, Object>of("requestId", "dev-dino-tracks", "artifactId", source.artifactId(),
                        "artifactVersionId", source.versionId(), "maxFrames", 4, "minIou", 0.3, "maxMissedFrames", 2);
                var created = post(server, "/dev/v1/vision/tracks", PRINCIPAL, ALL, body);
                assertThat(created.statusCode()).as(new String(created.body())).isEqualTo(201);
                var view = map(created);
                var lineage = obj(view.get("lineage"));
                assertThat(obj(lineage.get("source"))).containsEntry("artifactVersionId", source.versionId())
                        .containsEntry("sha256", source.sha256());
                var doc = readDocument(runtime, (String) view.get("outputId"));
                assertThat(obj(doc.get("model"))).containsEntry("id", "IDEA-Research/grounding-dino-tiny")
                        .containsEntry("targetClass", "dog").containsEntry("qualification", "DEV_ONLY")
                        .containsEntry("maxResultsPerFrame", 2);
                assertThat(obj(doc.get("tracking"))).containsEntry("detector", "Grounding DINO single requested class");
                var frames = list(doc.get("frames"));
                assertThat(frames).hasSize(4);
                for (int i = 0; i < 4; i++) {
                    assertThat(((Number) frames.get(i).get("ptsMicros")).longValue()).isEqualTo(
                            new long[]{0, 40_000, 160_000, 240_000}[i]);
                }
                var tracks = list(doc.get("tracks"));
                Map<String, Set<Integer>> first = new HashMap<>(), second = new HashMap<>();
                for (var track : tracks) {
                    assertThat(track).containsEntry("label", "dog");
                    for (var observation : list(track.get("observations"))) {
                        int frame = ((Number) observation.get("frameIndex")).intValue();
                        var box = obj(observation.get("box"));
                        var predicted = new SourceBox(num(box, "x"), num(box, "y"), num(box, "width"), num(box, "height"));
                        for (int object = 0; object < 2; object++) {
                            var xyxy = gold.get(frame).get(object);
                            var actual = new SourceBox(xyxy.get(0).asDouble(), xyxy.get(1).asDouble(),
                                    xyxy.get(2).asDouble() - xyxy.get(0).asDouble(), xyxy.get(3).asDouble() - xyxy.get(1).asDouble());
                            if (predicted.iou(actual) >= 0.5) (object == 0 ? first : second)
                                    .computeIfAbsent((String) track.get("trackId"), ignored -> new HashSet<>()).add(frame);
                        }
                    }
                }
                // Distinct tracks must cover both annotated objects together in at least three frames.
                int shared = 0;
                for (var a : first.entrySet()) for (var b : second.entrySet()) {
                    if (a.getKey().equals(b.getKey())) continue;
                    Set<Integer> common = new HashSet<>(a.getValue());
                    common.retainAll(b.getValue());
                    shared = Math.max(shared, common.size());
                }
                assertThat(shared).isGreaterThanOrEqualTo(3);
                var replay = post(server, "/dev/v1/vision/tracks", PRINCIPAL, ALL, body);
                assertThat(replay.statusCode()).isEqualTo(200);
                assertThat(map(replay)).containsEntry("outputId", view.get("outputId")).containsEntry("replayed", true);
                sourceRef.set(null);
                var denied = post(server, "/dev/v1/vision/tracks", PRINCIPAL, ALL, body);
                assertThat(denied.statusCode()).as(new String(denied.body())).isEqualTo(503);
                assertThat(new String(denied.body())).contains("RIGHTS_AUTHORITY_UNAVAILABLE");
                sourceRef.set(source);
                browserJourney(repo, work, server, runtime, resolver, env, sourceRef, revoked, source, video);
            } finally {
                server.stop(0);
                runtime.close();
            }
        }
    }

    private static final String TENANT = "tenant-local", PRINCIPAL = "principal-local";
    private static final String SECRET = "test-only-dev-project-secret-at-least-32-bytes";
    private static final String WORKSPACE = "workspace-vision-fixture";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-13T20:00:00Z"), ZoneOffset.UTC);
    private static final Set<String> ALL = Set.of("media:project:dev:read", "media:project:dev:write",
            "media:artifact:read", "media:artifact:create");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static void browserJourney(Path repo, Path work, HttpServer originalServer, MediaRuntime originalRuntime,
            MediaRightsConsentContracts.RightsConsentResolver resolver, Map<String, String> visionEnv,
            AtomicReference<MediaArtifact> sourceRef, AtomicBoolean revoked, MediaArtifact source, byte[] video)
            throws Exception {
        Path vite = repo.resolve("apps/media-experience-explorer/node_modules/vite/bin/vite.js");
        Path playwright = repo.resolve("node_modules/playwright/index.mjs");
        assertThat(Files.isRegularFile(vite)).as("installed Vite").isTrue();
        assertThat(Files.isRegularFile(playwright)).as("installed Playwright").isTrue();
        var context = get(originalServer, "/dev/v1/context", PRINCIPAL, ALL);
        assertThat(context.statusCode()).as(new String(context.body())).isEqualTo(200);
        assertThat(map(context)).containsEntry("scope", "DEV_ONLY");
        String viteVersion = JSON.readTree(Files.readString(vite.toRealPath().getParent().getParent()
                .resolve("package.json"))).path("version").asString();
        Path log = work.resolve("browser.log");
        int port = originalServer.getAddress().getPort();
        ProcessBuilder builder = new ProcessBuilder("node",
                repo.resolve("apps/media-experience-explorer/test/dev-vision-tracks-live-browser.mjs").toString());
        builder.directory(repo.toFile());
        builder.redirectError(log.toFile());
        Map<String, String> environment = builder.environment();
        environment.put("MEDIA_DEV_VISION_BROWSER_TOKEN", token(PRINCIPAL, ALL));
        environment.put("MEDIA_DEV_VISION_BROWSER_VIDEO_ID", source.artifactId());
        environment.put("MEDIA_DEV_VISION_BROWSER_VIDEO_VERSION", source.versionId());
        environment.put("MEDIA_DEV_VISION_BROWSER_VIDEO_SHA256", sha256(video));
        environment.put("MEDIA_DEV_VISION_BROWSER_DOG_GOLD", work.resolve("gold.json").toString());
        environment.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(port));
        environment.put("MEDIA_DEV_VITE_BINARY", vite.toString());
        environment.put("MEDIA_DEV_VITE_VERSION", viteVersion);
        environment.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwright.toString());
        if (Files.isDirectory(Path.of("/tmp/ghatana-playwright-browsers"))) {
            environment.putIfAbsent("PLAYWRIGHT_BROWSERS_PATH", "/tmp/ghatana-playwright-browsers");
        }
        Process browser = builder.start();
        HttpServer reopenedServer = null;
        MediaRuntime reopenedRuntime = null;
        try (var output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
             var input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
            var created = browserEvent(output, log, "created", 180);
            String outputId = created.path("outputId").asString();
            String outputSha = created.path("outputSha").asString();
            assertThat(outputId).isNotBlank().isNotEqualTo(source.artifactId());
            assertThat(reopenedDocumentSha(originalRuntime, outputId)).isEqualTo(outputSha);
            originalServer.stop(0);
            originalRuntime.close();
            reopenedRuntime = runtime(work.resolve("store"));
            sourceRef.set(reopenedRuntime.artifact(TENANT, PRINCIPAL, source.artifactId()).orElseThrow());
            reopenedServer = serverWith(reopenedRuntime, resolver, visionEnv, port);
            input.write("host-restarted " + token(PRINCIPAL, ALL) + "\n");
            input.flush();
            var readback = browserEvent(output, log, "readback", 90);
            assertThat(readback.path("outputId").asString()).isEqualTo(outputId);
            assertThat(readback.path("outputSha").asString()).isEqualTo(outputSha);
            assertThat(reopenedDocumentSha(reopenedRuntime, outputId)).isEqualTo(outputSha);
            revoked.set(true);
            input.write("rights-revoked\n");
            input.flush();
            browserEvent(output, log, "denied", 90);
            assertThat(browser.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(browser.exitValue()).as(Files.readString(log)).isZero();
        } finally {
            browser.descendants().forEach(ProcessHandle::destroyForcibly);
            if (browser.isAlive()) browser.destroyForcibly();
            if (reopenedServer != null) reopenedServer.stop(0);
            if (reopenedRuntime != null) reopenedRuntime.close();
            revoked.set(false);
        }
    }

    private static tools.jackson.databind.JsonNode browserEvent(BufferedReader reader, Path log, String expected,
            int seconds) throws Exception {
        var task = new FutureTask<String>(reader::readLine);
        Thread thread = new Thread(task, "dino-browser-event");
        thread.setDaemon(true);
        thread.start();
        String line = task.get(seconds, TimeUnit.SECONDS);
        assertThat(line).as("browser event %s; log %s", expected, Files.readString(log)).isNotNull();
        var event = JSON.readTree(line);
        assertThat(event.path("event").asString()).as(Files.readString(log)).isEqualTo(expected);
        return event;
    }

    private static String reopenedDocumentSha(MediaRuntime runtime, String id) throws Exception {
        var artifact = runtime.artifact(TENANT, PRINCIPAL, id).orElseThrow();
        var bytes = new java.io.ByteArrayOutputStream();
        runtime.copyArtifactContent(TENANT, PRINCIPAL, id, artifact.version(), bytes, 8 << 20).orElseThrow();
        return sha256(bytes.toByteArray());
    }

    private static HttpServer serverWith(MediaRuntime runtime, MediaRightsConsentContracts.RightsConsentResolver resolver,
                                         Map<String, String> env) throws Exception {
        return serverWith(runtime, resolver, env, 0);
    }

    private static HttpServer serverWith(MediaRuntime runtime, MediaRightsConsentContracts.RightsConsentResolver resolver,
                                         Map<String, String> env, int port) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        var vision = MediaDevVisionRuntime.compose(runtime, env, resolver, MediaDevRequestLedger.inMemory(), null).orElseThrow();
        // The browser's context endpoint uses the DEV workspace identity only.
        // No project commands are exercised by this tracking fixture.
        var projects = new MediaDevProjectTimelineRuntime(
                org.mockito.Mockito.mock(com.ghatana.media.runtime.ManagedProjectTimelineStore.class));
        var handler = new MediaHttpHandler(runtime, null, null, projects, (MediaDevReviewRuntime) null)
                .withDevVision(vision, (exchange, tenantId, principalId, requestId, artifactId, versionId) -> {
                    var principal = MediaSecurityFilter.authenticatedPrincipal(exchange);
                    if (!tenantId.equals(principal.tenantId()) || !principalId.equals(principal.principalId()))
                        throw new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException();
                    var source = runtime.artifact(tenantId, principalId, artifactId)
                            .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
                    if (!source.versionId().equals(versionId))
                        throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
                    String workspace = runtime.artifactWorkspaceId(tenantId, principalId, artifactId, versionId)
                            .filter(WORKSPACE::equals)
                            .orElseThrow(MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException::new);
                    return new MediaDevProjectRenderRuntime.RegistrationContext(principal, workspace, requestId, scope -> {
                        if (!Set.of(MediaSharedWorkspaceMembership.VISION_ANALYSIS_SCOPE,
                                MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE,
                                MediaSharedWorkspaceMembership.APPEND_UPLOAD_CHUNK_SCOPE,
                                MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE).contains(scope))
                            throw new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException();
                        return new MediaDevProjectRenderRuntime.RegistrationAuthority(tenantId, principalId, workspace,
                                scope, MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                                null, null, null, null);
                    });
                });
        server.createContext("/", new MediaSecurityFilter(handler, "dev",
                Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_DEV_JWT_HMAC_SECRET", SECRET), CLOCK));
        server.start();
        return server;
    }

    private static MediaRuntime runtime(Path root) {
        return new MediaRuntime(new MediaRuntimeConfig(true, "dev", 8093, 8_388_608, 1_048_576, 8_388_608,
                Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root), new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null, List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes) throws Exception {
        var principal = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                TENANT, PRINCIPAL, CLOCK.instant(), com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
        String key = "key-" + name + bytes.length;
        var session = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, name, contentType, bytes.length,
                sha256(bytes), "INTERNAL", Duration.ofMinutes(30), Map.of()), key, principal, key, WORKSPACE);
        int chunk = runtime.config().maximumChunkBytes();
        for (int offset = 0, index = 0; offset < bytes.length; offset += chunk, index++)
            runtime.appendUploadChunk(principal, session.uploadId(), index,
                    Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)));
        return runtime.completeUpload(principal, session.uploadId());
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Map<String, Object> readDocument(MediaRuntime runtime, String artifactId) throws Exception {
        MediaArtifact artifact = runtime.artifact(TENANT, PRINCIPAL, artifactId).orElseThrow();
        var content = new java.io.ByteArrayOutputStream();
        runtime.copyArtifactContent(TENANT, PRINCIPAL, artifactId, artifact.version(), content, 8 << 20).orElseThrow();
        return JSON.readValue(content.toByteArray(), new TypeReference<>() { });
    }

    private static Map<String, Object> map(HttpResponse<byte[]> response) throws Exception {
        return JSON.readValue(response.body(), new TypeReference<>() { });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(Object value) { return (Map<String, Object>) value; }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) { return (List<Map<String, Object>>) value; }

    private static HttpResponse<byte[]> get(HttpServer server, String path, String principal, Set<String> permissions)
            throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                .header("Authorization", "Bearer " + token(principal, permissions)).header("X-Tenant-Id", TENANT)
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpResponse<byte[]> post(HttpServer server, String path, String principal, Set<String> permissions,
                                             Map<String, Object> body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                .timeout(Duration.ofMinutes(10)).header("Authorization", "Bearer " + token(principal, permissions))
                .header("X-Tenant-Id", TENANT).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String token(String principal, Set<String> permissions) throws Exception {
        String permissionJson = permissions.stream().sorted().map(p -> "\"" + p + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String payload = "{\"sub\":\"" + principal + "\",\"tenant_id\":\"" + TENANT
                + "\",\"iss\":\"urn:ghatana:media:dev-only\",\"aud\":\"ghatana-media-dev\",\"dev_only\":true,"
                + "\"iat\":" + CLOCK.instant().getEpochSecond() + ",\"exp\":"
                + CLOCK.instant().plusSeconds(120).getEpochSecond() + ",\"permissions\":[" + permissionJson + "]}";
        String input = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}") + "." + encode(payload);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return input + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static double num(Map<String, Object> box, String key) { return ((Number) box.get(key)).doubleValue(); }
}
