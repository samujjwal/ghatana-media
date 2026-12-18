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

import static com.ghatana.media.launcher.MediaDevVisionTrackingHttpTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real DEV-only hosted tracking of a licensed development image derivative. */
class MediaDevDinoTrackingLiveIT {
    @TempDir Path work;

    @Test void licensedDevelopmentSourceTracksThroughAuthorizedHostedRoute() throws Exception {
        String root = System.getenv("MEDIA_DINO_SMOKE_REPO");
        String python = System.getenv("MEDIA_DINO_SMOKE_PYTHON");
        String model = System.getenv("MEDIA_DINO_SMOKE_MODEL_DIR");
        assumeTrue(root != null && python != null && model != null, "real DINO DEV runtime not configured");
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
                repo, work = map(pathlib.Path, sys.argv[1:])
                spec = importlib.util.spec_from_file_location("geometry", repo / "scripts/qualification/verify-grounding-dino-geometry-tracking.py")
                g = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(g)
                g.PACK = repo / "examples/media-reference-pack/open-images-vision-development-v1"
                admitted = g.open_images_license.verify_local(g.PACK)
                assert "268f2cec5f170637" in {r["imageId"] for r in admitted["records"]}
                sample = next(s for s in json.loads((g.PACK / "manifest.json").read_text())["samples"] if s["imageId"] == "268f2cec5f170637")
                assert sample["targetLabel"] == "dog"
                from PIL import Image, ImageOps
                video, transforms, (sw, sh) = g.video_fixture(work, sample, "/usr/bin/ffmpeg", Image, ImageOps)
                gold = [[[x + b[0]*sw, y + b[1]*sh, x + b[2]*sw, y + b[3]*sh] for b in g.truth(sample)] for x, y in transforms]
                (work / "gold.json").write_text(json.dumps(gold))
                """;
        Path log = work.resolve("fixture.log");
        Process process = new ProcessBuilder(python, "-c", fixture, repo.toString(), work.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(Files.readString(log)).isZero();
        byte[] video = Files.readAllBytes(work.resolve("translated.mp4"));
        var gold = JsonMapper.builder().build().readTree(Files.readAllBytes(work.resolve("gold.json")));
        assertThat(gold.size()).isEqualTo(4);
        var sourceRef = new AtomicReference<MediaArtifact>();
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
                    MediaDevProjectRenderRuntime.FFMPEG_ENV, "/usr/bin/ffmpeg",
                    MediaDevProjectRenderRuntime.FFPROBE_ENV, "/usr/bin/ffprobe");
            var server = serverWith(runtime, resolver, null, env);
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
            } finally {
                server.stop(0);
                runtime.close();
            }
        }
    }

    private static double num(Map<String, Object> box, String key) { return ((Number) box.get(key)).doubleValue(); }
}
