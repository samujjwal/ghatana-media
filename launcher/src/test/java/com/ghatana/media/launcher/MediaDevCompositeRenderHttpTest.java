package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.CurrentRegisteredCreditAuthority;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CurrentRightsReadback;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptStart;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.InMemoryManagedStore;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.RENDER_PERMISSIONS;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.TENANT;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.base;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.object;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.read;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.runtimeWithMetadataReferenceAuthority;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.send;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * J-18 composite render over the real HTTP host, filter, request ledger and artifact store with REAL FFmpeg: real
 * generated sources (a 25 fps 320x240 and a 30 fps 640x360 colour-per-second video, a mono narration with a beep marker,
 * a stereo music tone, a PNG graphic, a WebVTT file), measured on the DECODED output. Fixtures are generated by FFmpeg
 * itself; nothing here is a canned result. The real PostgreSQL/S3/process-kill path is covered by
 * {@code MediaDevMultitrackCompositeIT}.
 */
class MediaDevCompositeRenderHttpTest {
    private static final String OWNER = "principal-local";
    private static final String OTHER = "principal-other";
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final int W = 320, H = 240, FPS = 25;

    private final ConcurrentHashMap<String, Verdict> verdicts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> requiredPurposes = new ConcurrentHashMap<>();
    private final AtomicInteger registrations = new AtomicInteger();
    private final RightsConsentResolver resolver = new RightsConsentResolver() {
        @Override public String resolverId() { return "test-resolver"; }
        @Override public boolean ready() { return true; }
        @Override public Resolution resolve(ResolutionRequest request) {
            Verdict verdict = verdicts.getOrDefault(request.artifactId(), Verdict.ADMITTED);
            String requiredPurpose = requiredPurposes.get(request.artifactId());
            if (requiredPurpose != null && !requiredPurpose.equals(request.purpose())) {
                verdict = Verdict.DENIED;
            }
            return switch (verdict) {
                case ADMITTED -> new Resolution(Verdict.ADMITTED, Set.of(), List.of("att-" + request.artifactId()), resolverId());
                case REVOKED -> new Resolution(Verdict.REVOKED, Set.of(Reason.REVOKED), List.of(), resolverId());
                case DENIED -> new Resolution(Verdict.DENIED, Set.of(Reason.NO_ATTESTATION), List.of(), resolverId());
                default -> Resolution.unavailable(resolverId());
            };
        }
    };

    private String ffmpeg;
    private String ffprobe;

    @Test
    void finishedMasterProbeRejectsUnplannedAndDuplicateStreams() {
        var planned = JSON.readTree("""
                [{"codec_type":"video"},{"codec_type":"audio"},{"codec_type":"subtitle"}]
                """);
        assertThat(MediaDevCompositeRenderRuntime.exactOutputStreams(planned))
                .containsOnlyKeys("video", "audio", "subtitle");

        for (String extra : List.of("data", "attachment", "audio")) {
            var observed = JSON.readTree("""
                    [{"codec_type":"video"},{"codec_type":"audio"},{"codec_type":"subtitle"},{"codec_type":"%s"}]
                    """.formatted(extra));
            assertThatThrownBy(() -> MediaDevCompositeRenderRuntime.exactOutputStreams(observed))
                    .isInstanceOfSatisfying(MediaDevProjectRenderRuntime.RenderExecutionFailedException.class,
                            failure -> assertThat(failure.reason()).isEqualTo("OUTPUT_VERIFICATION_FAILED"));
        }
    }

    @Test
    void canonicalOutputBudgetClampsCallerPersistedProfileAndHostBounds() {
        RenderSubmissionSnapshot base = renderSnapshot("render-budget", List.of(
                new RenderSourceArtifactVersionRef(TENANT, "artifact-budget", "version-budget")));

        RenderSubmissionSnapshot persistedCap = withExecutionBounds(base,
                Map.of("maximumOutputBytes", 8_000L, "effectiveMaximumOutputBytes", 4_500L));
        assertThat(MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(persistedCap, 6_000L, 7_000L))
                .isEqualTo(4_500L);

        RenderSubmissionSnapshot callerCap = withExecutionBounds(base,
                Map.of("maximumOutputBytes", 3_000L, "effectiveMaximumOutputBytes", 4_500L));
        assertThat(MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(callerCap, 6_000L, 7_000L))
                .isEqualTo(3_000L);

        assertThat(MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(persistedCap, 2_200L, 7_000L))
                .isEqualTo(2_200L);
        assertThat(MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(persistedCap, 6_000L, 1_700L))
                .isEqualTo(1_700L);

        assertThatThrown(() -> MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(base, 6_000L, 7_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("renderExecutionBounds");
        assertThatThrown(() -> MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(
                withExecutionBounds(base, Map.of("maximumOutputBytes", "8000", "effectiveMaximumOutputBytes", 4_500L)),
                6_000L, 7_000L)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exact integer");
        assertThatThrown(() -> MediaDevCompositeRenderRuntime.effectiveCanonicalOutputBudget(
                withExecutionBounds(base, Map.of("maximumOutputBytes", 8_000L, "effectiveMaximumOutputBytes", 0L)),
                6_000L, 7_000L)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
    }

    // ---------------------------------------------------------------- the journey on decoded output

    @Test
    void rendersVideoAudioCaptionsGraphicAndColourAndMeasuresTheDecodedMaster() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-http-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0));
        try {
            String base = base(server);
            Fixture fx = fixture(base, runtime, root);
            Map<String, Object> spec = spec(fx.revisionId, "r-main", "BOTH", null);
            HttpResponse<String> created = post(base, spec);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            String renderTimerCount = runtime.prometheusMetrics().lines()
                    .filter(line -> line.startsWith("media_workflow_stage_duration_seconds_count{"))
                    .filter(line -> line.contains("stage=\"render\""))
                    .findFirst().orElseThrow(() -> new AssertionError("composite render duration was not scraped"));
            assertThat(renderTimerCount).contains("contract_version=\"v1\"", "service=\"launcher\"", "stage=\"render\"")
                    .doesNotContain("tenant", "principal", "project", "artifact", "request", "revision", "source", "digest")
                    .endsWith(" 1");
            String labelSet = renderTimerCount.substring(renderTimerCount.indexOf('{') + 1, renderTimerCount.indexOf('}'));
            assertThat(labelSet.split(",")).hasSize(3);
            Map<String, Object> body = read(created.body());
            Map<String, Object> artifact = object(body.get("artifact"));
            assertThat(artifact).containsEntry("contentType", "video/mp4");
            Path mp4 = root.resolve("master.mp4");
            Files.write(mp4, content(runtime, (String) body.get("renderId")));
            assertThat(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(mp4)))).as("checksum of registered bytes").isEqualTo(artifact.get("sha256"));

            // ---- container, codecs, exact frame count and duration (independent ffprobe) ----
            var probe = JSON.readTree(run(ffprobe, "-v", "error", "-count_frames", "-show_entries",
                    "stream=codec_type,codec_name,width,height,r_frame_rate,nb_read_frames,pix_fmt,duration,channels,sample_rate"
                            + ":format=duration", "-of", "json", mp4.toString()));
            int video = 0, audio = 0, subtitle = 0;
            for (var stream : probe.path("streams")) {
                switch (stream.path("codec_type").asString()) {
                    case "video" -> {
                        video++;
                        assertThat(stream.path("codec_name").asString()).isEqualTo("h264");
                        assertThat(stream.path("pix_fmt").asString()).isEqualTo("yuv420p");
                        assertThat(stream.path("width").asInt()).isEqualTo(W);
                        assertThat(stream.path("height").asInt()).isEqualTo(H);
                        assertThat(stream.path("r_frame_rate").asString()).isEqualTo("25/1");
                        assertThat(stream.path("nb_read_frames").asString()).isEqualTo("100");
                    }
                    case "audio" -> {
                        audio++;
                        assertThat(stream.path("codec_name").asString()).isEqualTo("aac");
                        assertThat(stream.path("channels").asInt()).isEqualTo(2);
                        assertThat(Double.parseDouble(stream.path("duration").asString())).isBetween(3.95, 4.05);
                    }
                    case "subtitle" -> {
                        subtitle++;
                        assertThat(stream.path("codec_name").asString()).isEqualTo("mov_text");
                    }
                    default -> { }
                }
            }
            assertThat(new int[] {video, audio, subtitle}).containsExactly(1, 1, 1);
            assertThat(Double.parseDouble(probe.path("format").path("duration").asString())).isBetween(3.99, 4.05);

            // ---- each clip's content at its timeline position (frame signatures); conformed 30 fps / 640x360 source ----
            assertThat(nearly(frame(mp4, 5), 160, 60, 0, 255, 0)).as("A green @ frame 5").isTrue();
            assertThat(nearly(frame(mp4, 24), 160, 60, 0, 255, 0)).as("last green frame").isTrue();
            assertThat(nearly(frame(mp4, 25), 160, 60, 0, 0, 255)).as("first blue frame").isTrue();
            assertThat(nearly(frame(mp4, 49), 160, 60, 0, 0, 255)).as("last blue frame").isTrue();
            assertThat(nearly(frame(mp4, 50), 250, 60, 255, 255, 255)).as("B white from frame 50").isTrue();
            assertThat(nearly(frame(mp4, 74), 250, 60, 255, 255, 255)).isTrue();
            assertThat(nearly(frame(mp4, 75), 250, 60, 0, 0, 0)).as("B black from frame 75").isTrue();
            assertThat(nearly(frame(mp4, 99), 250, 60, 0, 0, 0)).isTrue();
            // 640x360 conformed into 320x240 with letterbox bars: the bar rows are black while the image is white.
            assertThat(nearly(frame(mp4, 60), 250, 5, 0, 0, 0)).as("top letterbox bar").isTrue();
            assertThat(nearly(frame(mp4, 60), 250, 120, 255, 255, 255)).as("image area").isTrue();

            // ---- overlay graphic: pixels at the expected position and only inside its window ----
            assertThat(nearly(frame(mp4, 49), 30, 110, 0, 0, 255)).as("before the overlay window").isTrue();
            assertThat(nearly(frame(mp4, 50), 30, 110, 255, 0, 255)).as("overlay first frame (magenta)").isTrue();
            assertThat(nearly(frame(mp4, 60), 30, 110, 255, 0, 255)).isTrue();
            assertThat(nearly(frame(mp4, 60), 30, 144, 255, 255, 255)).as("below the 100x30 graphic").isTrue();
            assertThat(nearly(frame(mp4, 60), 125, 110, 255, 255, 255)).as("right of the graphic").isTrue();
            assertThat(nearly(frame(mp4, 99), 30, 110, 255, 0, 255)).isTrue();

            // ---- audio / video sync: the 1 kHz beep onset (story 1.000 s) vs the green to blue cut (frame 25) ----
            short[] pcm = audio(mp4);
            double onset = beepOnsetSeconds(pcm);
            int cutFrame = 25;
            assertThat(Math.abs(onset - cutFrame / (double) FPS)).as("beep onset " + onset + " vs cut").isLessThanOrEqualTo(1.0 / FPS);
            // Music at -12 dB under the beep: 220 Hz amplitude 0.5 * 10^(-12/20) of full scale.
            double music = toneAmplitude(pcm, 2.2, 3.5, 220);
            assertThat(music).isBetween(0.5 * 0.2512 * 32767 * 0.85, 0.5 * 0.2512 * 32767 * 1.15);

            // ---- captions: muxed cue timing exact, burned cue visible exactly inside its window ----
            List<String> cues = subtitleCues(mp4);
            assertThat(cues).containsExactly("00:00:00,500 --> 00:00:01,500 Hello world", "00:00:02,500 --> 00:00:03,500 Second cue");
            Path plain = root.resolve("plain.mp4");
            HttpResponse<String> unburned = post(base, spec(fx.revisionId, "r-mux", "MUX", null));
            assertThat(unburned.statusCode()).as(unburned.body()).isEqualTo(201);
            Files.write(plain, content(runtime, (String) read(unburned.body()).get("renderId")));
            assertThat(burnedPixels(mp4, plain, 12)).as("before cue 1").isZero();
            assertThat(burnedPixels(mp4, plain, 13)).as("first cue frame").isGreaterThan(150);
            assertThat(burnedPixels(mp4, plain, 37)).as("last cue frame").isGreaterThan(150);
            assertThat(burnedPixels(mp4, plain, 38)).as("after cue 1").isZero();
            assertThat(burnedPixels(mp4, plain, 62)).as("before cue 2").isZero();
            assertThat(burnedPixels(mp4, plain, 63)).as("cue 2").isGreaterThan(150);

            // ---- lineage names every exact source version (erasure follows sources[]); rights recorded ----
            Map<String, Object> lineage = object(body.get("lineage"));
            List<?> sources = (List<?>) lineage.get("sources");
            assertThat(sources).hasSize(6);
            List<String> sourceIds = sources.stream().map(s -> (String) object(s).get("artifactId")).toList();
            assertThat(sourceIds).containsExactlyInAnyOrder(fx.a.artifactId(), fx.b.artifactId(), fx.narration.artifactId(),
                    fx.music.artifactId(), fx.graphic.artifactId(), fx.vtt.artifactId());
            Map<String, String> sourceVersions = Map.of(
                    fx.a.artifactId(), fx.a.versionId(), fx.b.artifactId(), fx.b.versionId(),
                    fx.narration.artifactId(), fx.narration.versionId(), fx.music.artifactId(), fx.music.versionId(),
                    fx.graphic.artifactId(), fx.graphic.versionId(), fx.vtt.artifactId(), fx.vtt.versionId());
            for (Object source : sources) {
                Map<String, Object> entry = object(source);
                assertThat(entry.get("artifactVersionId"))
                        .isEqualTo(sourceVersions.get(entry.get("artifactId")));
                assertThat(entry.get("sha256")).asString().matches("[a-f0-9]{64}");
            }
            assertThat(String.valueOf(lineage.get("rightsDecision"))).contains("att-" + fx.a.artifactId());
            assertThat(object(lineage.get("encoding"))).containsEntry("videoFrameCount", 100).containsEntry("embeddedClipAudioUsed", false);
            assertThat(object(lineage.get("parent")).get("artifactId")).isEqualTo(sourceIds.get(0));

            // ---- idempotency: replay is 200 with the same artifact; the same requestId with other params is 409 ----
            int before = registrations.get();
            HttpResponse<String> replay = post(base, spec);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("renderId", body.get("renderId")).containsEntry("replayed", true);
            assertThat(registrations.get()).isEqualTo(before);
            Map<String, Object> changed = spec(fx.revisionId, "r-main", "BOTH", Map.of("brightness", 0.1));
            HttpResponse<String> reuse = post(base, changed);
            assertThat(reuse.statusCode()).as(reuse.body()).isEqualTo(409);
            assertThat(reuse.body()).contains("REQUEST_ID_REUSED");

            // ---- reproducibility: a different requestId renders identical decoded frames and audio ----
            Path again = root.resolve("again.mp4");
            HttpResponse<String> second = post(base, spec(fx.revisionId, "r-again", "BOTH", null));
            assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
            Files.write(again, content(runtime, (String) read(second.body()).get("renderId")));
            assertThat(decodedMd5(mp4)).as("decoded A/V of two renders of the same inputs").isEqualTo(decodedMd5(again));

            // ---- readback in owner scope only ----
            String renderId = (String) body.get("renderId");
            assertThat(send(base, "GET", "/dev/v1/composite-renders/" + renderId, null, OWNER, RENDER_PERMISSIONS).statusCode())
                    .isEqualTo(200);
            assertThat(send(base, "GET", "/dev/v1/composite-renders/" + renderId, null, OTHER, RENDER_PERMISSIONS).statusCode())
                    .isEqualTo(404);

            // ---- colour adjustment measured against the un-graded render ----
            double[] base0 = lumaSat(mp4, 60, 250, 100);
            Path dim1 = root.resolve("dim1.mp4"), dim2 = root.resolve("dim2.mp4"), desat = root.resolve("desat.mp4");
            Files.write(dim1, content(runtime, renderOf(base, fx, "c-1", Map.of("brightness", -0.1))));
            Files.write(dim2, content(runtime, renderOf(base, fx, "c-2", Map.of("brightness", -0.2))));
            Files.write(desat, content(runtime, renderOf(base, fx, "c-3", Map.of("saturation", 0.5))));
            double d1 = base0[0] - lumaSat(dim1, 60, 250, 100)[0];
            double d2 = base0[0] - lumaSat(dim2, 60, 250, 100)[0];
            assertThat(d1).as("luma drop for brightness -0.1").isBetween(15.0, 35.0);
            assertThat(d2 / d1).as("brightness is proportional").isBetween(1.8, 2.2);
            double blue0 = chroma(mp4, 30, 250, 100), blue1 = chroma(desat, 30, 250, 100);
            assertThat(blue1 / blue0).as("saturation 0.5 halves the chroma magnitude of the blue clip").isBetween(0.44, 0.56);
            Path grey = root.resolve("grey.mp4");
            Files.write(grey, content(runtime, renderOf(base, fx, "c-4", Map.of("saturation", 0.0))));
            assertThat(chroma(grey, 30, 250, 100)).as("saturation 0 is grey").isLessThan(3.0);
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void canonicalJ18RendersLicensedSourcesWithTestOverlay() throws Exception {
        renderLicensedCreativePack(false);
    }

    @Test
    void generatedCreativeProfileRendersExactMachineAuthoredSourcesWithoutOwnerClaims() throws Exception {
        renderLicensedCreativePack(true);
    }

    private void renderLicensedCreativePack(boolean generatedProfile) throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-j18-licensed-pack-");
        Path work = Files.createDirectories(root.resolve("work"));
        Path licensed = Path.of("../examples/media-reference-pack/j18-licensed-v1/prepared");
        Path generated = Path.of("../examples/media-reference-pack/j18-generated-creative-v1");
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4,
                MediaRuntimeConfig.DEFAULT_RENDER_MAX_STAGING_BYTES, 8L << 20);
        MediaDevProjectTimelineRuntime projectOwner = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        MediaDevDubSupport sourceSupport = new MediaDevDubSupport(runtime,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), resolver);
        MediaDevCompositeRenderRuntime renderer = new MediaDevCompositeRenderRuntime(runtime, projectOwner, sourceSupport,
                MediaDevRequestLedger.inMemory(), config(work, "ultrafast", 120, 64L << 20, 0), () -> Long.MAX_VALUE);
        try (runtime; projectOwner; renderer) {
            MediaArtifact videoA = upload(runtime, "a.mp4", "video/mp4", Files.readAllBytes(licensed.resolve("video-a.mp4")));
            MediaArtifact videoB = upload(runtime, "b.mp4", "video/mp4", Files.readAllBytes(licensed.resolve("video-b.mp4")));
            MediaArtifact music = upload(runtime, "music.wav", "audio/wav", Files.readAllBytes(licensed.resolve("music-jingle.wav")));
            MediaArtifact narration = upload(runtime, "narration.wav", "audio/wav", Files.readAllBytes(generated.resolve("stock-narration.wav")));
            byte[] graphicBytes;
            if (generatedProfile) {
                graphicBytes = Files.readAllBytes(generated.resolve("generated-credit.png"));
            } else {
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                assertThat(ImageIO.write(new BufferedImage(100, 30, BufferedImage.TYPE_INT_RGB), "png", png)).isTrue();
                graphicBytes = png.toByteArray();
            }
            MediaArtifact graphic = upload(runtime, "overlay.png", "image/png", graphicBytes);
            MediaArtifact caption = upload(runtime, "captions.vtt", "text/vtt", Files.readAllBytes(licensed.resolve("captions.vtt")));
            String workspace = projectOwner.workspaceId(TENANT, OWNER);
            var created = projectOwner.createProject(TENANT, OWNER, workspace, "J18 licensed pack", "j18-pack-create");
            var timeline = projectOwner.createTimeline(TENANT, OWNER, created.project().projectId(),
                    created.initialRevision().revisionId(), "timeline-main", "j18-pack-timeline");
            RationalTime sourceZero = new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime sourceTwo = new RationalTime(2, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime sourceFour = new RationalTime(4, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime sourceEight = new RationalTime(8, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime storyZero = new RationalTime(0, 1, 1, Clock.STORY);
            RationalTime storyTwo = new RationalTime(2, 1, 1, Clock.STORY);
            RationalTime storyFour = new RationalTime(4, 1, 1, Clock.STORY);
            RationalTime storyEight = new RationalTime(8, 1, 1, Clock.STORY);
            var committed = projectOwner.editTimeline(TENANT, OWNER, created.project().projectId(), "timeline-main",
                    timeline.revisionId(), List.of(
                            new AddScene(new Scene("scene-main", 0)),
                            new AddTrack(new Track("video-main", "scene-main", TrackKind.VIDEO, 0)),
                            new AddTrack(new Track("narration-main", "scene-main", TrackKind.AUDIO, 1)),
                            new AddTrack(new Track("music-main", "scene-main", TrackKind.AUDIO, 2)),
                            new AddTrack(new Track("caption-main", "scene-main", TrackKind.CAPTION, 3)),
                            new AddTrack(new Track("overlay-main", "scene-main", TrackKind.OVERLAY, 4)),
                            new PutClip(new Clip("video-a", "scene-main", "video-main", new SourceVersion(videoA.artifactId(), videoA.versionId()), sourceZero, sourceFour, storyZero, storyFour)),
                            new PutClip(new Clip("video-b", "scene-main", "video-main", new SourceVersion(videoB.artifactId(), videoB.versionId()), sourceZero, sourceFour, storyFour, storyFour)),
                            new PutClip(new Clip("aud-nar", "scene-main", "narration-main", new SourceVersion(narration.artifactId(), narration.versionId()), sourceZero, sourceEight, storyZero, storyEight)),
                            new PutClip(new Clip("aud-mus", "scene-main", "music-main", new SourceVersion(music.artifactId(), music.versionId()), sourceZero, sourceEight, storyZero, storyEight)),
                            new PutClip(new Clip("caption-1", "scene-main", "caption-main", new SourceVersion(caption.artifactId(), caption.versionId()), sourceZero, sourceEight, storyZero, storyEight)),
                            new PutClip(new Clip("ov-1", "scene-main", "overlay-main", new SourceVersion(graphic.artifactId(), graphic.versionId()), sourceZero, sourceTwo, storyTwo, storyTwo))), "j18-pack-commit");
            var actor = new AuthenticatedPrincipal(TENANT, OWNER, Instant.now(), AssuranceSource.SHARED_SECRET_JWT);
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                    new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(TENANT, committed.projectId(), committed.revisionId()),
                    actor, projectOwner, generatedProfile ? MediaCanonicalRecorderRenderPlanResolver.J18_GENERATED_PROFILE_ID
                            : MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID);
            if (generatedProfile) {
                assertThat(owner.profile().configuration().get("creativeSourceSemantics"))
                        .isEqualTo(Map.of(
                                "scope", "DEV_ONLY_MACHINE_AUTHORED_ALTERNATIVE",
                                "manifestSha256", "8cb8797744ca2e1b925643faa4adfe3716ae732ffbb2478babecb6b0e99e9c7c",
                                "graphicClipId", "ov-1", "graphicSha256", graphic.sha256(),
                                "narrationClipId", "aud-nar", "narrationSha256", narration.sha256(),
                                "ownerAuthored", false, "satisfiesPxd299OwnerOverlay", false));
                Map<String, MediaArtifact> byId = Map.of(
                        videoA.artifactId(), videoA, videoB.artifactId(), videoB, music.artifactId(), music,
                        narration.artifactId(), narration, graphic.artifactId(), graphic, caption.artifactId(), caption);
                var roles = owner.plan().orderedRoleSources();
                List<MediaArtifact> artifacts = new ArrayList<>(roles.stream()
                        .map(role -> byId.get(role.sourceVersion().artifactId())).toList());
                MediaCanonicalRecorderRenderPlanResolver.validateCreativeSources(
                        owner.profile().version().profileRef(), roles, artifacts);
                assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateCreativeSources(
                        MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID, roles, artifacts))
                        .hasMessageContaining("cannot satisfy the owner-authored J18 overlay");
                int graphicIndex = java.util.stream.IntStream.range(0, roles.size())
                        .filter(i -> roles.get(i).clipId().equals("ov-1")).findFirst().orElseThrow();
                MediaArtifact original = artifacts.get(graphicIndex);
                artifacts.set(graphicIndex, new MediaArtifact(original.tenantId(), original.principalId(),
                        original.artifactId(), original.versionId(), original.fileName(), original.contentType(),
                        original.sizeBytes(), "0".repeat(64), original.objectReference(), original.classification(),
                        original.createdAt(), original.expiresAt(), original.metadata()));
                assertThatThrownBy(() -> MediaCanonicalRecorderRenderPlanResolver.validateCreativeSources(
                        owner.profile().version().profileRef(), roles, artifacts))
                        .hasMessageContaining("exact machine-authored graphic and stock narration");
            } else {
                assertThat(owner.profile().configuration()).doesNotContainKey("creativeSourceSemantics");
            }
            var submit = MediaCanonicalRecorderRenderPlanResolverTest.validRequest(owner, actor, "j18-pack-render", "fixture-purpose");
            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolve(submit, actor, projectOwner, Instant.now());
            Map<String, Object> bounds = new java.util.LinkedHashMap<>(resolved.resolvedPurposeFields());
            bounds.put("renderExecutionBounds", Map.of("maximumOutputBytes", MediaCanonicalRecorderRenderPlanResolver.MAX_OUTPUT_BYTES,
                    "effectiveMaximumOutputBytes", 8L << 20));
            String fingerprint = "a".repeat(64);
            var snapshot = new RenderSubmissionSnapshot(RenderSubmissionSnapshot.VERSION, submit.requestId(), fingerprint,
                    RenderSubmissionSnapshot.OPERATION_REF, 1, resolved.planVersion(), resolved.sourceSnapshot(),
                    resolved.confirmationReceipt(), resolved.profile().version(), resolved.typedInputs(), List.of(), bounds,
                    MediaCanonicalRecorderRenderPlanResolver.OUTPUT_SLOT, resolved.requiredCompanionArtifacts());
            AttemptStart claim = renderClaim(submit.requestId(), "job-j18-licensed-pack", snapshot);
            try (var rendered = renderer.renderVerifiedOutput(claim, snapshot, resolved.rendererRequest(),
                    () -> true, () -> currentRightsReadback(claim, snapshot), () -> { }, actor)) {
                assertThat(rendered.verification()).containsEntry("profileProbePassed", true);
                assertThat(Files.size(rendered.file())).isPositive();
                assertThat(rendered.captionCompanion()).isPresent();
                assertThat(new String(rendered.captionCompanionBytes(), StandardCharsets.UTF_8))
                        .startsWith("WEBVTT").contains("A white rabbit pauses", "An orange animal reaches");
            }
            if (generatedProfile) {
                verdicts.put(graphic.artifactId(), Verdict.REVOKED);
                try {
                    assertThatThrown(() -> renderer.renderVerifiedOutput(claim, snapshot, resolved.rendererRequest(),
                            () -> true, () -> currentRightsReadback(claim, snapshot), () -> { }, actor))
                            .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                                    refused -> assertThat(refused.code()).isEqualTo("RIGHTS_DECISION_REVOKED"));
                } finally {
                    verdicts.remove(graphic.artifactId());
                }
            }
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void canonicalJ18ConformsVfrSourceToExactCfr25OutputGrid() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-j18-vfr-grid-");
        Path work = Files.createDirectories(root.resolve("work"));
        Path vfrWork = Files.createDirectories(root.resolve("vfr-source"));
        Path vfrVideo = vfrWork.resolve("vfr.mp4");
        Path narration = root.resolve("narration.wav");
        Path music = root.resolve("music.wav");
        Path graphicPath = root.resolve("overlay.png");
        byte[] vfrVideoBytes = TrackingVideoFixture.generate(Path.of(ffmpeg), vfrWork, true);
        BufferedImage decodedSourceRed = frame(vfrVideo, 14);
        int decodedSourceRedRgb = decodedSourceRed.getRGB(260, 300) & 0x00ff_ffff;
        assertThat(nearlyRgb(decodedSourceRed, 260, 300, 0xc81e1e, 12))
                .as("known red patch in the independently decoded BT.709 VFR input; RGB=%06x"
                        .formatted(decodedSourceRedRgb)).isTrue();
        run(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                "sine=f=440:r=48000:d=5", "-af", "volume=0.01", "-ac", "1", "-c:a", "pcm_s16le",
                narration.toString());
        run(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                "sine=f=220:r=48000:d=5", "-af", "volume=0.01", "-ac", "2", "-c:a", "pcm_s16le",
                music.toString());
        BufferedImage overlay = new BufferedImage(20, 20, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < overlay.getHeight(); y++) {
            for (int x = 0; x < overlay.getWidth(); x++) overlay.setRGB(x, y, 0xffff00ff);
        }
        ImageIO.write(overlay, "png", graphicPath.toFile());

        List<Long> sourcePts = TrackingVideoFixture.probe(Path.of(ffprobe), vfrVideo).pts();
        assertThat(sourcePts).hasSizeGreaterThan(20);
        long distinctSourceCadences = java.util.stream.IntStream.range(1, sourcePts.size())
                .mapToLong(index -> sourcePts.get(index) - sourcePts.get(index - 1)).distinct().count();
        assertThat(distinctSourceCadences).as("source PTS confirms genuine VFR cadence").isGreaterThan(1);

        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        MediaDevProjectTimelineRuntime projectOwner = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        MediaDevDubSupport sourceSupport = new MediaDevDubSupport(runtime,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), resolver);
        MediaDevCompositeRenderRuntime renderer = new MediaDevCompositeRenderRuntime(runtime, projectOwner, sourceSupport,
                MediaDevRequestLedger.inMemory(), config(work, "ultrafast", 120, 64L << 20, 0), () -> Long.MAX_VALUE);
        try (runtime; projectOwner; renderer) {
            MediaArtifact videoArtifact = upload(runtime, "j18-vfr-video.mp4", "video/mp4", vfrVideoBytes);
            MediaArtifact narrationArtifact = upload(runtime, "j18-narration.wav", "audio/wav", Files.readAllBytes(narration));
            MediaArtifact musicArtifact = upload(runtime, "j18-music.wav", "audio/wav", Files.readAllBytes(music));
            MediaArtifact graphicArtifact = upload(runtime, "j18-overlay.png", "image/png", Files.readAllBytes(graphicPath));

            String workspace = projectOwner.workspaceId(TENANT, OWNER);
            var created = projectOwner.createProject(TENANT, OWNER, workspace, "J18 VFR CFR25", "j18-vfr-project-create");
            var timeline = projectOwner.createTimeline(TENANT, OWNER, created.project().projectId(),
                    created.initialRevision().revisionId(), "timeline-main", "j18-vfr-timeline-create");
            RationalTime sourceZero = new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime sourceTwoSeconds = new RationalTime(2, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime sourceVfrDuration = new RationalTime(14, 5, 1, Clock.SOURCE_PRESENTATION);
            RationalTime sourceVfrTailDuration = new RationalTime(11, 5, 1, Clock.SOURCE_PRESENTATION);
            RationalTime storyZero = new RationalTime(0, 1, 1, Clock.STORY);
            RationalTime storyTwoSeconds = new RationalTime(2, 1, 1, Clock.STORY);
            RationalTime storyVfrDuration = new RationalTime(14, 5, 1, Clock.STORY);
            RationalTime storyVfrTailDuration = new RationalTime(11, 5, 1, Clock.STORY);
            RationalTime storyFiveSeconds = new RationalTime(5, 1, 1, Clock.STORY);
            var committed = projectOwner.editTimeline(TENANT, OWNER, created.project().projectId(), "timeline-main",
                    timeline.revisionId(), List.of(
                            new AddScene(new Scene("scene-main", 0)),
                            new AddTrack(new Track("video-track", "scene-main", TrackKind.VIDEO, 0)),
                            new AddTrack(new Track("narration-track", "scene-main", TrackKind.AUDIO, 1)),
                            new AddTrack(new Track("music-track", "scene-main", TrackKind.AUDIO, 2)),
                            new AddTrack(new Track("overlay-track", "scene-main", TrackKind.OVERLAY, 3)),
                            new PutClip(new Clip("video-main", "scene-main", "video-track",
                                    new SourceVersion(videoArtifact.artifactId(), videoArtifact.versionId()),
                                    sourceZero, sourceVfrDuration, storyZero, storyVfrDuration)),
                            new PutClip(new Clip("video-tail", "scene-main", "video-track",
                                    new SourceVersion(videoArtifact.artifactId(), videoArtifact.versionId()),
                                    sourceZero, sourceVfrTailDuration, storyVfrDuration,
                                    storyVfrTailDuration)),
                            new PutClip(new Clip("aud-nar", "scene-main", "narration-track",
                                    new SourceVersion(narrationArtifact.artifactId(), narrationArtifact.versionId()),
                                    sourceZero, new RationalTime(5, 1, 1, Clock.SOURCE_PRESENTATION),
                                    storyZero, storyFiveSeconds)),
                            new PutClip(new Clip("aud-mus", "scene-main", "music-track",
                                    new SourceVersion(musicArtifact.artifactId(), musicArtifact.versionId()),
                                    sourceZero, new RationalTime(5, 1, 1, Clock.SOURCE_PRESENTATION),
                                    storyZero, storyFiveSeconds)),
                            new PutClip(new Clip("ov-1", "scene-main", "overlay-track",
                                    new SourceVersion(graphicArtifact.artifactId(), graphicArtifact.versionId()),
                                    sourceZero, sourceTwoSeconds, storyTwoSeconds,
                                    storyTwoSeconds))), "j18-vfr-timeline-commit");

            var actor = new AuthenticatedPrincipal(TENANT, OWNER, Instant.now(), AssuranceSource.SHARED_SECRET_JWT);
            var revisionRef = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                    TENANT, committed.projectId(), committed.revisionId());
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfile(
                    revisionRef, actor, projectOwner, MediaCanonicalRecorderRenderPlanResolver.J18_PROFILE_ID);
            assertThat(owner.plan().finalDurationFrames()).isEqualTo(125);
            assertThat(owner.profile().configuration().get("timebaseRef").toString())
                    .contains("map-source-presentation-timestamps-to-CFR25", "never-round-or-retime-STORY-times");
            var submit = MediaCanonicalRecorderRenderPlanResolverTest.validRequest(
                    owner, actor, "j18-vfr-cfr25-render", "fixture-purpose");
            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolve(submit, actor, projectOwner, Instant.now());
            String fingerprint = "a".repeat(64);
            Map<String, Object> purposeAndBounds = new java.util.LinkedHashMap<>(resolved.resolvedPurposeFields());
            purposeAndBounds.put("renderExecutionBounds", Map.of(
                    "maximumOutputBytes", MediaCanonicalRecorderRenderPlanResolver.MAX_OUTPUT_BYTES,
                    "effectiveMaximumOutputBytes", 8L << 20));
            RenderSubmissionSnapshot snapshot = new RenderSubmissionSnapshot(
                    RenderSubmissionSnapshot.VERSION, submit.requestId(), fingerprint,
                    RenderSubmissionSnapshot.OPERATION_REF, 1, resolved.planVersion(), resolved.sourceSnapshot(),
                    resolved.confirmationReceipt(), resolved.profile().version(), resolved.typedInputs(), List.of(),
                    purposeAndBounds, MediaCanonicalRecorderRenderPlanResolver.OUTPUT_SLOT,
                    resolved.requiredCompanionArtifacts());
            AttemptStart claim = renderClaim(submit.requestId(), "job-j18-vfr-cfr25", snapshot);
            try (var rendered = renderer.renderVerifiedOutput(claim, snapshot, resolved.rendererRequest(),
                    () -> true, () -> currentRightsReadback(claim, snapshot), () -> { }, actor)) {
                assertThat(rendered.verification()).containsEntry("profileProbePassed", true);
                JsonNode outputProbe = JSON.readTree(run(ffprobe, "-v", "error", "-count_frames",
                        "-select_streams", "v:0", "-show_entries",
                        "stream=time_base,r_frame_rate,nb_read_frames,pix_fmt,color_space,color_primaries,"
                                + "color_transfer,color_range:frame=pts", "-show_frames", "-of", "json",
                        rendered.file().toString()));
                JsonNode video = outputProbe.path("streams").get(0);
                assertThat(video.path("r_frame_rate").asString()).isEqualTo("25/1");
                assertThat(video.path("nb_read_frames").asString()).isEqualTo("125");
                assertThat(video.path("pix_fmt").asString()).isEqualTo("yuv420p");
                assertThat(video.path("color_space").asString()).isEqualTo("bt709");
                assertThat(video.path("color_primaries").asString()).isEqualTo("bt709");
                assertThat(video.path("color_transfer").asString()).isEqualTo("bt709");
                assertThat(video.path("color_range").asString()).isEqualTo("tv");
                int[] sourceRedYuv = yuv444Pixel(vfrVideo, 640, 360, 14, 260, 300);
                int[] renderedRedYuv = yuv444Pixel(rendered.file(), 640, 360, 50, 260, 300);
                assertThat(renderedRedYuv[0] - sourceRedYuv[0])
                        .as("BT.709 limited-range luma reflects the J18 brightness=0.05 profile adjustment")
                        .isBetween(8, 16);
                assertThat(renderedRedYuv[1]).as("BT.709 Cb remains stable through the brightness grade")
                        .isCloseTo(sourceRedYuv[1], org.assertj.core.data.Offset.offset(4));
                assertThat(renderedRedYuv[2]).as("BT.709 Cr remains stable through the brightness grade")
                        .isCloseTo(sourceRedYuv[2], org.assertj.core.data.Offset.offset(4));
                List<Long> outputPts = new ArrayList<>();
                for (JsonNode frame : outputProbe.path("frames")) {
                    outputPts.add(frame.path("pts").asLong(Long.MIN_VALUE));
                }
                assertThat(outputPts).hasSize(125).allMatch(pts -> pts != Long.MIN_VALUE);
                outputPts.sort(Long::compareTo);
                String[] timeBase = video.path("time_base").asString().split("/", -1);
                java.math.BigInteger timeBaseNumerator = new java.math.BigInteger(timeBase[0]);
                java.math.BigInteger timeBaseDenominator = new java.math.BigInteger(timeBase[1]);
                for (int frame = 0; frame < outputPts.size(); frame++) {
                    java.math.BigInteger outputScaled = java.math.BigInteger.valueOf(outputPts.get(frame))
                            .multiply(timeBaseNumerator).multiply(java.math.BigInteger.valueOf(25));
                    java.math.BigInteger expectedScaled = java.math.BigInteger.valueOf(frame)
                            .multiply(timeBaseDenominator);
                    assertThat(outputScaled).as("frame %s PTS is exactly %s/25 seconds", frame, frame)
                            .isEqualTo(expectedScaled);
                }
            }
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void canonicalColorContractAcceptsTaggedSdrAndRefusesUnknownOrHdrSources() {
        assertThat(MediaDevCompositeRenderRuntime.supportsCanonicalSdrColor(
                "yuv420p", "bt709", "bt709", "bt709", "tv")).isTrue();
        assertThat(MediaDevCompositeRenderRuntime.supportsCanonicalSdrColor(
                "yuv422p", "smpte170m", "smpte170m", "smpte170m", "pc")).isTrue();
        assertThat(MediaDevCompositeRenderRuntime.supportsCanonicalSdrColor(
                "yuv420p", "unknown", "unknown", "unknown", "unknown")).isFalse();
        assertThat(MediaDevCompositeRenderRuntime.supportsCanonicalSdrColor(
                "yuv420p10le", "bt2020nc", "bt2020", "smpte2084", "tv")).isFalse();
    }

    @Test
    void canonicalStagingBudgetUsesTheTighterHostOrProfileLimit() {
        assertThat(MediaDevCompositeRenderRuntime.effectiveStagingBudgetBytes(2L << 30, Map.of()))
                .isEqualTo(2L << 30);
        assertThat(MediaDevCompositeRenderRuntime.effectiveStagingBudgetBytes(512L << 20,
                Map.of("resourceBudget", Map.of("maxStagingBytes", 1_073_741_824L))))
                .isEqualTo(512L << 20);
        assertThat(MediaDevCompositeRenderRuntime.effectiveStagingBudgetBytes(2L << 30,
                Map.of("resourceBudget", Map.of("maxStagingBytes", 1_073_741_824L))))
                .isEqualTo(1_073_741_824L);
        Map<String, Object> j18Budget = Map.of("resourceBudget", Map.of(
                "maxStagingBytes", 1_073_741_824L, "minimumFreeSpaceBytes", 1_073_741_824L));
        assertThat(MediaDevCompositeRenderRuntime.effectiveMinimumFreeSpaceReserveBytes(512L << 20, j18Budget))
                .isEqualTo(1_073_741_824L);
        assertThat(MediaDevCompositeRenderRuntime.effectiveMinimumFreeSpaceReserveBytes(512L << 20, Map.of()))
                .isEqualTo(512L << 20);
        assertThat(MediaDevCompositeRenderRuntime.captionCompanionScratchBytes(2L << 30, 100, true))
                .isEqualTo(2L * 100 + (3L << 20));
        assertThat(MediaDevCompositeRenderRuntime.captionCompanionScratchBytes(2L << 30, 100, false)).isZero();
        assertThat(MediaDevCompositeRenderRuntime.audioStagingBytes(10, 100, 20, false)).isEqualTo(130);
        assertThat(MediaDevCompositeRenderRuntime.audioStagingBytes(10, 100, 20, true)).isEqualTo(230);
        assertThatThrownBy(() -> MediaDevCompositeRenderRuntime.effectiveStagingBudgetBytes(1L, Map.of(
                "resourceBudget", Map.of("maxStagingBytes", "unbounded"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxStagingBytes");
    }

    @Test
    void claimedRenderProducesVerifiedOutputWithoutRegisteringAndClosesItsWorkspace() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-output-only-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0));
        try {
            assertThat(composite.rendererProviderVersion()).startsWith("ffmpeg version ");
            Fixture fx = withCanonicalCredit(base(server), fixture(base(server), runtime, root));
            int registeredBefore = registrations.get();
            MediaDevCompositeRenderRuntime.Request request = new MediaDevCompositeRenderRuntime.Request(
                    "job-output-only", fx.projectId(), fx.revisionId(), "timeline-main",
                    plainSpecWithCredit(), 1 << 20);
            RenderSubmissionSnapshot snapshot = renderSnapshot(request.requestId(), fx);

            assertThatThrown(() -> composite.renderVerifiedOutput(
                    renderClaim("different-job-id", "job-mismatch", snapshot), snapshot, request, () -> true,
                    () -> currentRightsReadback(renderClaim("different-job-id", "job-mismatch", snapshot), snapshot)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("matching durable LOCAL_RENDER attempt");
            assertThat(registrations.get()).isEqualTo(registeredBefore);
            assertThat(composite.inFlightCount()).isZero();

            List<RenderSourceArtifactVersionRef> mismatchedRefs = new ArrayList<>(snapshot.sourceSnapshot().artifactVersionRefs());
            RenderSourceArtifactVersionRef last = mismatchedRefs.get(mismatchedRefs.size() - 1);
            mismatchedRefs.set(mismatchedRefs.size() - 1, new RenderSourceArtifactVersionRef(
                    last.tenantId(), last.artifactId(), last.versionId() + "-different"));
            RenderSubmissionSnapshot wrongSources = renderSnapshot(request.requestId(), mismatchedRefs);
            assertThatThrown(() -> composite.renderVerifiedOutput(
                    renderClaim(request.requestId(), "job-output-only", wrongSources), wrongSources, request, () -> true,
                    () -> currentRightsReadback(
                            renderClaim(request.requestId(), "job-output-only", wrongSources), wrongSources)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("sources do not match the accepted render snapshot");
            assertThat(composite.inFlightCount()).isZero();
            try (var workspaces = Files.list(temp)) {
                assertThat(workspaces).isEmpty();
            }

            AtomicInteger fenceChecks = new AtomicInteger();
            assertThatThrown(() -> composite.renderVerifiedOutput(
                    renderClaim(request.requestId(), "job-output-only", snapshot), snapshot, request,
                    () -> fenceChecks.incrementAndGet() < 3,
                    () -> currentRightsReadback(
                            renderClaim(request.requestId(), "job-output-only", snapshot), snapshot)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("render attempt fence is stale");
            assertThat(fenceChecks).hasValue(3);
            assertThat(registrations.get()).isEqualTo(registeredBefore);
            assertThat(composite.inFlightCount()).isZero();
            try (var workspaces = Files.list(temp)) {
                assertThat(workspaces).isEmpty();
            }

            Path outputPath;
            try (var output = composite.renderVerifiedOutput(
                    renderClaim(request.requestId(), "job-output-only", snapshot), snapshot, request, () -> true,
                    () -> currentRightsReadback(
                            renderClaim(request.requestId(), "job-output-only", snapshot), snapshot))) {
                outputPath = output.file();
                byte[] bytes = Files.readAllBytes(outputPath);
                String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
                assertThat(Files.size(outputPath)).isEqualTo(output.sizeBytes()).isPositive();
                assertThat(digest).isEqualTo(output.sha256());
                assertThat(output.verification()).containsEntry("videoCodec", "h264")
                        .containsEntry("subtitleCodec", "mov_text")
                        .containsEntry("independentDecodePassed", false)
                        .containsEntry("profileProbePassed", true);
                assertThat(output.captionCompanion()).isEmpty();
                assertThat(run(ffprobe, "-v", "error", "-show_entries", "format=format_name",
                        "-of", "default=noprint_wrappers=1:nokey=1", outputPath.toString()))
                        .contains("mp4");
                assertThat(nearly(frame(outputPath, 25), 0, 0, 0, 255, 255))
                        .as("first exact final-slate frame is a full-frame opaque credit image").isTrue();
                assertThat(nearly(frame(outputPath, 24), 160, 60, 0, 255, 0))
                        .as("frame before final slate remains the video sequence").isTrue();
                assertThat(composite.inFlightCount()).isEqualTo(1);
                assertThat(registrations.get()).isEqualTo(registeredBefore);
            }
            assertThat(Files.exists(outputPath)).isFalse();
            assertThat(composite.inFlightCount()).isZero();
            try (var workspaces = Files.list(temp)) {
                assertThat(workspaces).isEmpty();
            }
            assertThat(registrations.get()).isEqualTo(registeredBefore);

            verdicts.put(fx.narration().artifactId(), Verdict.REVOKED);
            MediaDevCompositeRenderRuntime.Request revoked = new MediaDevCompositeRenderRuntime.Request(
                    "job-output-revoked", fx.projectId(), fx.revisionId(), "timeline-main", plainSpec(), 1 << 20);
            RenderSubmissionSnapshot revokedSnapshot = renderSnapshot(revoked.requestId(), fx);
            assertThatThrown(() -> composite.renderVerifiedOutput(
                    renderClaim(revoked.requestId(), "job-output-revoked", revokedSnapshot), revokedSnapshot, revoked,
                    () -> true,
                    () -> currentRightsReadback(
                            renderClaim(revoked.requestId(), "job-output-revoked", revokedSnapshot), revokedSnapshot)))
                    .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
            assertThat(registrations.get()).isEqualTo(registeredBefore);
            assertThat(composite.inFlightCount()).isZero();
            try (var workspaces = Files.list(temp)) {
                assertThat(workspaces).isEmpty();
            }
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void ownerDerivedRenderReturnsCaptionSidecarOnlyAfterMovTextReadbackMatches() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-caption-companion-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0));
        try {
            String base = base(server);
            Fixture fx = withUniformCanonicalCredit(base, fixture(base, runtime, root));
            String requestId = "job-caption-companion";
            requiredPurposes.put(fx.a().artifactId(), "media.recording.render");
            assertThatThrown(() -> support.requireProcessing(TENANT, OWNER, fx.a(), "media.wrong-purpose"))
                    .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                            refused -> assertThat(refused.code()).isEqualTo("RIGHTS_DECISION_DENIED"));
            OwnerRenderSetup setup = ownerRenderSetup(requestId, fx);
            var owner = setup.owner();
            RenderSubmissionSnapshot snapshot = setup.snapshot();
            var rendererRequest = setup.rendererRequest();
            AttemptStart claim = renderClaim(requestId, "job-caption-companion", snapshot);
            AtomicInteger dispatchMarkers = new AtomicInteger();

            try (var output = composite.renderVerifiedOutput(claim, snapshot, rendererRequest, () -> true,
                    () -> currentRightsReadback(claim, snapshot), dispatchMarkers::incrementAndGet)) {
                assertThat(output.verification()).containsEntry("independentDecodePassed", true)
                        .containsEntry("profileProbePassed", true);
                assertThat(output.verification())
                        .containsEntry("audioEncoderTargetBitRateBps",
                                MediaDevCompositeRenderRuntime.CANONICAL_AAC_BITRATE_BPS)
                        .containsEntry("audioBitRateTargetEvidence", "ffmpeg-command:-b:a");
                assertThat((Number) output.verification().get("audioStreamBitRateBps")).isNotNull();
                assertThat(((Number) output.verification().get("audioStreamBitRateBps")).longValue()).isPositive();
                var companion = output.captionCompanion().orElseThrow();
                byte[] bytes = output.captionCompanionBytes();
                assertThat(new String(bytes, StandardCharsets.UTF_8)).startsWith("WEBVTT\n\n")
                        .contains("00:00:00.500 --> 00:00:01.500\nHello world")
                        .contains("00:00:02.500 --> 00:00:03.500\nSecond cue");
                assertThat(companion.kind()).isEqualTo(
                        com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR);
                assertThat(companion.expectedOutputSlotRef()).isEqualTo(snapshot.outputSlotId());
                assertThat(companion.exactOrderedCaptionSourceVersionRefs())
                        .containsExactlyElementsOf(owner.plan().exactOrderedCaptionClipRefs().stream()
                                .map(MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource::sourceVersion).toList());
                assertThat(companion.timingBinding()).isEqualTo(
                        snapshot.requiredCompanionArtifacts().getFirst().timingBinding());
                assertThat(companion.cueTimingSchemaId())
                        .isEqualTo(MediaRecorderRenderContracts.CAPTION_CUE_TIMING_SCHEMA_ID);
                assertThat(companion.cueCount()).isEqualTo(2);
                assertThat(companion.sha256()).isEqualTo(HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
                assertThat(companion.sizeBytes()).isEqualTo(bytes.length);
                assertThat(companion.playableOutputSha256()).isEqualTo(output.sha256());
                assertThat(subtitleCues(output.file())).containsExactly(
                        "00:00:00,500 --> 00:00:01,500 Hello world",
                        "00:00:02,500 --> 00:00:03,500 Second cue");

                int registeredBefore = registrations.get();
                var revalidated = composite.revalidateRegisteredOutput(snapshot, rendererRequest, OWNER,
                        output.file(), java.util.Optional.of(output.captionCompanionFile()), () -> true);
                assertThat(revalidated.requestId()).isEqualTo(snapshot.requestId());
                assertThat(revalidated.requestFingerprint()).isEqualTo(snapshot.requestFingerprint());
                assertThat(revalidated.resolvedPlan()).isEqualTo(snapshot.resolvedPlan());
                assertThat(revalidated.sourceSnapshotId()).isEqualTo(snapshot.sourceSnapshot().snapshotId());
                assertThat(revalidated.exactSourceVersionRefs())
                        .containsExactlyElementsOf(snapshot.sourceSnapshot().artifactVersionRefs());
                assertThat(revalidated.renderProfile()).isEqualTo(snapshot.renderProfile());
                assertThat(revalidated.outputSlotId()).isEqualTo(snapshot.outputSlotId());
                assertThat(revalidated.sha256()).isEqualTo(output.sha256());
                assertThat(revalidated.sizeBytes()).isEqualTo(output.sizeBytes());
                assertThat(revalidated.verification()).containsEntry("independentDecodePassed", true)
                        .containsEntry("profileProbePassed", true);
                assertThat(revalidated.captionCompanion()).contains(companion);
                assertThat(registrations.get()).isEqualTo(registeredBefore);

                assertThatThrown(() -> composite.revalidateRegisteredOutput(snapshot, rendererRequest, OWNER,
                        output.file(), java.util.Optional.of(output.captionCompanionFile()), () -> false))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("lease is stale");
                assertThatThrown(() -> composite.revalidateRegisteredOutput(snapshot, rendererRequest, OWNER,
                        output.file(), java.util.Optional.empty(), () -> true))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sidecar presence");

                Path mismatchedVtt = Files.createTempFile(root, "mismatched-caption-", ".vtt");
                try {
                    Files.writeString(mismatchedVtt,
                            new String(bytes, StandardCharsets.UTF_8).replace("Hello world", "Changed text"),
                            StandardCharsets.UTF_8);
                    assertThatThrown(() -> composite.revalidateRegisteredOutput(snapshot, rendererRequest, OWNER,
                            output.file(), java.util.Optional.of(mismatchedVtt), () -> true))
                            .isInstanceOf(MediaDevProjectRenderRuntime.RenderExecutionFailedException.class)
                            .hasMessageContaining("CAPTION_SIDECAR_TIMING_MISMATCH");
                } finally {
                    Files.deleteIfExists(mismatchedVtt);
                }
            }
            assertThat(dispatchMarkers).as("audio mix and final mux share one durable dispatch marker")
                    .hasValue(1);

            String failedRequestId = "job-caption-companion-marker-failure";
            OwnerRenderSetup failedSetup = ownerRenderSetup(failedRequestId, fx);
            AttemptStart failedClaim = renderClaim(failedRequestId, "job-caption-companion-marker-failure",
                    failedSetup.snapshot());
            int registeredBeforeFailure = registrations.get();
            AtomicInteger failedMarkerCalls = new AtomicInteger();
            assertThatThrown(() -> composite.renderVerifiedOutput(failedClaim, failedSetup.snapshot(),
                    failedSetup.rendererRequest(), () -> true,
                    () -> currentRightsReadback(failedClaim, failedSetup.snapshot()), () -> {
                        failedMarkerCalls.incrementAndGet();
                        throw new IllegalStateException("durable dispatch marker unavailable");
                    })).isInstanceOf(IllegalStateException.class)
                    .hasMessage("durable dispatch marker unavailable");
            assertThat(failedMarkerCalls).hasValue(1);
            assertThat(registrations.get()).isEqualTo(registeredBeforeFailure);
            assertThat(composite.inFlightCount()).isZero();
            assertNoRenderWorkspace(temp);
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void ownerDerivedRenderRejectsMixedVideoGeometryBeforeEncoderDispatch() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-owner-geometry-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0));
        try {
            String base = base(server);
            Fixture fx = withMixedGeometryCanonicalCredit(base, fixture(base, runtime, root));
            OwnerRenderSetup setup = ownerRenderSetup("job-owner-geometry", fx);
            AttemptStart claim = renderClaim("job-owner-geometry", "job-owner-geometry", setup.snapshot());

            assertThatThrown(() -> composite.renderVerifiedOutput(claim, setup.snapshot(), setup.rendererRequest(),
                    () -> true, () -> currentRightsReadback(claim, setup.snapshot())))
                    .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                            refusal -> assertThat(refusal.code()).isEqualTo("VIDEO_GEOMETRY_NOT_ADMITTED"));
            assertThat(registrations.get()).isZero();
            assertThat(composite.inFlightCount()).isZero();
            assertNoRenderWorkspace(temp);
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void canonicalFinalPlayableRejectsWrongSizeTransparentAndMislabeledCreditBeforeEncoderDispatch() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-credit-reject-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0));
        try {
            String base = base(server);
            Fixture fx = withUniformCanonicalCredit(base, fixture(base, runtime, root));
            Fixture wrongSize = withCreditSource(base, fx, fx.graphic());
            assertRejectedCreditSource(temp, wrongSize, "job-credit-size", "CREDIT_SLATE_NOT_FULL_FRAME");

            BufferedImage transparentImage = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
            ByteArrayOutputStream transparentPng = new ByteArrayOutputStream();
            ImageIO.write(transparentImage, "png", transparentPng);
            MediaArtifact transparentCredit = upload(runtime, "transparent-credit.png", "image/png", transparentPng.toByteArray());
            Fixture transparent = withCreditSource(base, wrongSize, transparentCredit);
            assertRejectedCreditSource(temp, transparent, "job-credit-transparent", "CREDIT_SLATE_NOT_OPAQUE");

            ByteArrayOutputStream opaqueJpeg = new ByteArrayOutputStream();
            assertThat(ImageIO.write(new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB), "jpeg", opaqueJpeg)).isTrue();
            MediaArtifact mislabeledCredit = upload(runtime, "mislabeled-credit.png", "image/png", opaqueJpeg.toByteArray());
            Fixture mislabeled = withCreditSource(base, transparent, mislabeledCredit);
            assertRejectedCreditSource(temp, mislabeled, "job-credit-mislabeled", "CREDIT_SLATE_NOT_DECODABLE");
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void currentRightsReadbackIsRevalidatedAtAllRenderCheckpoints() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-rights-readback-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0));
        try {
            String base = base(server);
            Fixture fx = fixture(base, runtime, root);
            MediaDevCompositeRenderRuntime.Request request = new MediaDevCompositeRenderRuntime.Request(
                    "job-output-rights-checkpoints", fx.projectId(), fx.revisionId(),
                    "timeline-main", plainSpec(), 1 << 20);
            RenderSubmissionSnapshot snapshot = renderSnapshot(request.requestId(), fx);
            AttemptStart claim = renderClaim(request.requestId(), "job-rights-checkpoints", snapshot);

            List<RenderSourceArtifactVersionRef> reversedSources = new ArrayList<>(
                    snapshot.sourceSnapshot().artifactVersionRefs());
            java.util.Collections.reverse(reversedSources);
            List<Map<String, Object>> mismatches = List.of(
                    Map.of("requestId", "different-request"),
                    Map.of("requestFingerprint", "c".repeat(64)),
                    Map.of("logicalJobId", "different-job"),
                    Map.of("attemptNumber", 2),
                    Map.of("fencingToken", 2L),
                    Map.of("sourceSnapshotId", "different-snapshot"),
                    Map.of("sourceSnapshotDigest", "sha256:" + "d".repeat(64)),
                    Map.of("exactSourceVersionRefs", List.copyOf(reversedSources)),
                    Map.of("purposeBinding", new RenderPurposeBinding("media.other-purpose", "purpose-other")),
                    Map.of("resolvedPlanVersionRef",
                            new RenderPlanVersionRef(TENANT, "different-plan", "sha256:" + "e".repeat(64))),
                    Map.of("renderProfileRef", "different-profile"),
                    Map.of("renderProfileVersionRef", "different-profile-version"),
                    Map.of("expectedOutputSlotRef", "different-output-slot"));
            AtomicInteger beforePreparationChecks = new AtomicInteger();
            for (Map<String, Object> mismatch : mismatches) {
                assertThatThrown(() -> composite.renderVerifiedOutput(claim, snapshot, request, () -> true, () -> {
                    beforePreparationChecks.incrementAndGet();
                    return currentRightsReadback(claim, snapshot, mismatch);
                }))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("stale or mismatched");
            }
            assertThat(beforePreparationChecks).hasValue(mismatches.size());
            assertNoRenderWorkspace(temp);

            AtomicInteger failedSupplierChecks = new AtomicInteger();
            assertThatThrown(() -> composite.renderVerifiedOutput(claim, snapshot, request, () -> true, () -> {
                failedSupplierChecks.incrementAndGet();
                throw new IllegalStateException("rights authority unavailable");
            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("current source rights could not be established");
            assertThat(failedSupplierChecks).hasValue(1);
            assertNoRenderWorkspace(temp);

            AtomicInteger afterPreparationChecks = new AtomicInteger();
            assertThatThrown(() -> composite.renderVerifiedOutput(claim, snapshot, request, () -> true, () -> {
                if (afterPreparationChecks.incrementAndGet() == 1) return currentRightsReadback(claim, snapshot);
                return currentRightsReadback(claim, snapshot,
                        Map.of("sourceSnapshotDigest", "sha256:" + "d".repeat(64)));
            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stale or mismatched");
            assertThat(afterPreparationChecks).hasValue(2);
            assertNoRenderWorkspace(temp);

            AtomicInteger beforeEncoderChecks = new AtomicInteger();
            assertThatThrown(() -> composite.renderVerifiedOutput(claim, snapshot, request, () -> true, () -> {
                if (beforeEncoderChecks.incrementAndGet() < 3) return currentRightsReadback(claim, snapshot);
                Instant verifiedAt = Instant.now().minusSeconds(60);
                Instant expiredAt = Instant.now().minusSeconds(1);
                return currentRightsReadback(claim, snapshot,
                        Map.of("verifiedAt", verifiedAt, "expiresAt", expiredAt));
            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stale or mismatched");
            assertThat(beforeEncoderChecks).hasValue(3);
            assertNoRenderWorkspace(temp);
            assertThat(composite.inFlightCount()).isZero();
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void losingRenderLeaseStopsAnActiveProbeWithoutMisclassifyingUserCancellation() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-lease-cancel-");
        Path temp = Files.createDirectories(root.resolve("work"));
        Path pidFile = root.resolve("probe.pid");
        Path slowProbe = root.resolve("slow-ffprobe");
        Files.writeString(slowProbe, "#!/bin/sh\nprintf '%s\\n' \"$$\" > '" + pidFile
                + "'\nexec /bin/sleep 30\n", StandardCharsets.UTF_8);
        assertThat(slowProbe.toFile().setExecutable(true)).isTrue();
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        MediaDevCompositeRenderRuntime.Config baseConfig = config(temp, "ultrafast", 120, 64L << 20, 0);
        MediaDevCompositeRenderRuntime.Config slowProbeConfig = new MediaDevCompositeRenderRuntime.Config(
                baseConfig.ffmpeg(), slowProbe, baseConfig.tempRoot(), baseConfig.timeout(), baseConfig.maxSourceBytes(),
                baseConfig.maxTotalSourceBytes(), baseConfig.maxOutputBytes(), baseConfig.spaceReserveBytes(),
                baseConfig.maxClips(), baseConfig.maxSeconds(), baseConfig.preset());
        HttpServer server = server(runtime, slowProbeConfig);
        try {
            String base = base(server);
            Fixture fx = withUniformCanonicalCredit(base, fixture(base, runtime, root));
            String requestId = "job-probe-lease-loss";
            OwnerRenderSetup setup = ownerRenderSetup(requestId, fx);
            AttemptStart claim = renderClaim(requestId, "job-probe-lease-loss", setup.snapshot());
            AtomicBoolean leaseCurrent = new AtomicBoolean(true);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CompletableFuture<Void> rendering = CompletableFuture.runAsync(() -> {
                try (var ignored = composite.renderVerifiedOutput(claim, setup.snapshot(), setup.rendererRequest(),
                        leaseCurrent::get, () -> currentRightsReadback(claim, setup.snapshot()))) {
                    failure.set(new AssertionError("render unexpectedly survived lease loss"));
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            });

            long waitUntil = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!Files.exists(pidFile) && System.nanoTime() < waitUntil) Thread.sleep(10);
            assertThat(Files.exists(pidFile)).as("the delayed FFprobe child started").isTrue();
            long probePid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).trim());
            long fenceLostAt = System.nanoTime();
            leaseCurrent.set(false);
            rendering.get(3, TimeUnit.SECONDS);

            assertThat(Duration.ofNanos(System.nanoTime() - fenceLostAt).toMillis())
                    .as("active FFprobe work stops promptly after the durable fence is lost")
                    .isLessThan(2_000);
            assertThat(failure.get()).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("render attempt fence is stale")
                    .hasMessageContaining("FFmpeg/FFprobe");
            assertThat(ProcessHandle.of(probePid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            assertThat(composite.inFlightCount()).isZero();
            assertThat(registrations.get()).isZero();
            assertNoRenderWorkspace(temp);
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    private static void assertNoRenderWorkspace(Path temp) throws IOException {
        try (var workspaces = Files.list(temp)) {
            assertThat(workspaces).isEmpty();
        }
    }

    // ---------------------------------------------------------------- faults

    @Test
    void refusesRightsTenantTimelineAndBudgetFaultsWithTypedPathsAndRegistersNothing() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-faults-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        long[] free = {Long.MAX_VALUE};
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0), () -> free[0]);
        try {
            String base = base(server);
            Fixture fx = fixture(base, runtime, root);
            int registered = registrations.get();

            // rights: revoked / denied source -> 403, no statement -> 422; replays are refused too
            verdicts.put(fx.narration.artifactId(), Verdict.REVOKED);
            HttpResponse<String> revoked = post(base, spec(fx.revisionId, "f-rights", "BOTH", null));
            assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(403);
            assertThat(revoked.body()).contains("RIGHTS_DECISION_REVOKED").contains(fx.narration.artifactId());
            verdicts.put(fx.narration.artifactId(), Verdict.DENIED);
            assertThat(post(base, spec(fx.revisionId, "f-rights", "BOTH", null)).statusCode()).isEqualTo(403);
            verdicts.put(fx.narration.artifactId(), Verdict.UNAVAILABLE);
            HttpResponse<String> noStatement = post(base, spec(fx.revisionId, "f-rights", "BOTH", null));
            assertThat(noStatement.statusCode()).as(noStatement.body()).isEqualTo(422);
            assertThat(noStatement.body()).contains("RIGHTS_AUTHORITY_UNAVAILABLE");
            verdicts.remove(fx.narration.artifactId());

            // wrong owner: the project is invisible
            assertThat(send(base, "POST", "/dev/v1/composite-renders", JSON.writeValueAsString(spec(fx.revisionId, "f-tenant",
                    "BOTH", null)), OTHER, RENDER_PERMISSIONS).statusCode())
                    .as("another principal cannot discover this owner's project").isEqualTo(404);
            assertThatThrown(() -> composite.render("tenant-other", OWNER, new MediaDevCompositeRenderRuntime.Request("f-t2",
                    fx.projectId, fx.revisionId, "timeline-main", plainSpec(), 1 << 20)))
                    .isInstanceOf(MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException.class);

            // permissions
            assertThat(send(base, "POST", "/dev/v1/composite-renders", JSON.writeValueAsString(spec(fx.revisionId, "f-perm",
                    "BOTH", null)), OWNER, Set.of("media:project:dev:read", "media:artifact:read")).statusCode()).isEqualTo(403);

            // bad timelines: 422 with the offending path
            String head = fx.revisionId;
            head = edit(base, fx.projectId, head, List.of(clip("c-overlap", "video-main", fx.a, 0, 1000, 480, 1000)));
            expect(post(base, specAt(head, "f-overlap")), 422, "TIMELINE_OVERLAP", "timeline.clips[c-overlap].storyStart");
            head = edit(base, fx.projectId, head, List.of(Map.of("type", "removeClip", "clipId", "c-overlap")));
            head = edit(base, fx.projectId, head, List.of(clip("c-gap", "video-main", fx.a, 0, 1000, 4480, 1000)));
            expect(post(base, specAt(head, "f-gap")), 422, "TIMELINE_GAP", "timeline.clips[c-gap].storyStart");
            HttpResponse<String> blackFill = post(base, withGap(specAt(head, "f-gap-black"), "BLACK"));
            assertThat(blackFill.statusCode()).as(blackFill.body()).isEqualTo(201);
            assertThat(object(object(read(blackFill.body()).get("lineage")).get("encoding"))).containsEntry("videoFrameCount", 137);
            head = edit(base, fx.projectId, head, List.of(Map.of("type", "removeClip", "clipId", "c-gap")));
            head = edit(base, fx.projectId, head, List.of(clip("c-trim", "video-main", fx.a, 3000, 5000, 4000, 2000)));
            expect(post(base, specAt(head, "f-trim")), 422, "TRIM_OUT_OF_RANGE", "timeline.clips[c-trim].sourceOut");
            head = edit(base, fx.projectId, head, List.of(Map.of("type", "removeClip", "clipId", "c-trim")));
            head = edit(base, fx.projectId, head, List.of(clip("c-frame", "video-main", fx.a, 0, 1015, 4000, 1015)));
            expect(post(base, specAt(head, "f-frame")), 422, "TIME_NOT_FRAME_ALIGNED", "timeline.clips[c-frame].storyDuration");
            head = edit(base, fx.projectId, head, List.of(Map.of("type", "removeClip", "clipId", "c-frame")));
            head = edit(base, fx.projectId, head, List.of(clip("c-retime", "video-main", fx.a, 0, 1000, 4000, 2000)));
            expect(post(base, specAt(head, "f-retime")), 422, "RETIMING_NOT_SUPPORTED", "timeline.clips[c-retime].sourceOut");
            head = edit(base, fx.projectId, head, List.of(Map.of("type", "removeClip", "clipId", "c-retime")));
            // overlay geometry / missing placement / unknown composition clip
            Map<String, Object> oob = specAt(head, "f-oob");
            oob.put("overlays", List.of(Map.of("clipId", "ov-1", "x", 250, "y", 100)));
            expect(post(base, oob), 422, "OVERLAY_OUT_OF_FRAME", "composition.overlays[0]");
            Map<String, Object> unplaced = specAt(head, "f-unplaced");
            unplaced.remove("overlays");
            expect(post(base, unplaced), 422, "OVERLAY_PLACEMENT_REQUIRED", "composition.overlays");
            Map<String, Object> unknown = specAt(head, "f-unknown");
            unknown.put("overlays", List.of(Map.of("clipId", "ov-1", "x", 20, "y", 100), Map.of("clipId", "nope", "x", 0, "y", 0)));
            expect(post(base, unknown), 422, "COMPOSITION_CLIP_UNKNOWN", "composition.overlays[1].clipId");
            Map<String, Object> badColor = specAt(head, "f-color");
            badColor.put("color", Map.of("saturation", 9.0));
            expect(post(base, badColor), 422, "COMPOSITION_INVALID", "composition.color.saturation");
            // a caption mode of NONE must not silently drop the caption clip
            Map<String, Object> dropped = specAt(head, "f-nocap");
            dropped.put("captionMode", "NONE");
            expect(post(base, dropped), 422, "CAPTION_MODE_REQUIRED", "composition.captions");
            // overlapping caption clips are refused (final render captions never overlap)
            head = edit(base, fx.projectId, head, List.of(clip("cap-2", "caption-main", fx.vtt, 0, 1000, 480, 1000)));
            expect(post(base, specAt(head, "f-capov")), 422, "CAPTION_CLIPS_OVERLAP", "timeline.clips[cap-2].storyStart");
            head = edit(base, fx.projectId, head, List.of(Map.of("type", "removeClip", "clipId", "cap-2")));
            // audio past the end of the visual sequence
            head = edit(base, fx.projectId, head, List.of(clip("aud-late", "audio-mus", fx.music, 0, 2000, 3000, 2000)));
            expect(post(base, specAt(head, "f-late")), 422, "CLIP_PAST_TIMELINE_END", "timeline.clips[aud-late].storyDuration");
            head = edit(base, fx.projectId, head, List.of(Map.of("type", "removeClip", "clipId", "aud-late")));

            // budgets: output size (encoder stopped), duration, free space; nothing registered, nothing left behind
            Map<String, Object> tiny = specAt(head, "f-size");
            tiny.put("maxOutputBytes", 4_000);
            expect(post(base, tiny), 422, "RENDER_OUTPUT_BUDGET_EXCEEDED", "limits.maxOutputBytes");
            free[0] = 1L << 20;
            expect(post(base, specAt(head, "f-space")), 422, "RENDER_SPACE_BUDGET", "limits.space");
            free[0] = Long.MAX_VALUE;
            assertThat(registrations.get()).as("only the BLACK-filled render registered").isEqualTo(registered + 1);
            try (var left = Files.list(temp)) { assertThat(left.toList()).as("no work directory left behind").isEmpty(); }
            MediaDevCompositeRenderRuntime shortLimit = new MediaDevCompositeRenderRuntime(runtime, projects, support, ledger,
                    config(temp, "ultrafast", 2, 64L << 20, 0), () -> Long.MAX_VALUE);
            String workspaceId = projects.workspaceId(TENANT, OWNER);
            var durationContext = new MediaDevProjectRenderRuntime.RegistrationContext(
                    new AuthenticatedPrincipal(TENANT, OWNER, Instant.EPOCH), workspaceId, "f-dur",
                    operationScope -> new MediaDevProjectRenderRuntime.RegistrationAuthority(TENANT, OWNER,
                            workspaceId, operationScope,
                            MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                            null, null, null, null));
            assertThatThrownBy(() -> shortLimit.render(durationContext, new MediaDevCompositeRenderRuntime.Request("f-dur",
                    fx.projectId, head0(base, fx.projectId), "timeline-main", plainSpec(), 1 << 20)))
                    .hasMessageContaining("duration budget");
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void cancellationKillsTheEncoderRegistersNothingAndTheRetryRegistersExactlyOnce() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-cancel-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "slower", 120, 64L << 20, 0));
        try {
            String base = base(server);
            Fixture fx = fixture(base, runtime, root);
            Map<String, Object> slow = spec(fx.revisionId, "cancel-1", "BOTH", null);
            slow.put("width", 1280);
            slow.put("height", 720);
            slow.put("overlays", List.of(Map.of("clipId", "ov-1", "x", 20, "y", 100)));
            int before = registrations.get();
            CompletableFuture<HttpResponse<String>> pending = CompletableFuture.supplyAsync(() -> {
                try { return post(base, slow); } catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            Path workDir = awaitWorkDirWithEncoder(temp);
            assertThat(send(base, "POST", "/dev/v1/composite-renders/cancel-1/cancel", "{}", OTHER, RENDER_PERMISSIONS)
                    .statusCode()).as("another principal cannot cancel it").isEqualTo(404);
            HttpResponse<String> cancel = send(base, "POST", "/dev/v1/composite-renders/cancel-1/cancel", "{}", OWNER,
                    RENDER_PERMISSIONS);
            assertThat(cancel.statusCode()).as(cancel.body()).isEqualTo(200);
            HttpResponse<String> cancelled = pending.get(30, TimeUnit.SECONDS);
            assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(409);
            assertThat(cancelled.body()).contains("RENDER_CANCELLED");
            assertThat(encoderAlive(workDir)).as("ffmpeg was killed").isFalse();
            assertThat(Files.exists(workDir)).as("work directory removed").isFalse();
            assertThat(registrations.get()).isEqualTo(before);
            assertThat(send(base, "POST", "/dev/v1/composite-renders/cancel-1/cancel", "{}", OWNER, RENDER_PERMISSIONS)
                    .statusCode()).as("nothing is running any more").isEqualTo(404);

            // The cancelled request may be retried under the same requestId and registers exactly once.
            HttpResponse<String> retry = post(base, slow);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(201);
            assertThat(registrations.get()).isEqualTo(before + 1);
            assertThat(post(base, slow).statusCode()).as("replay").isEqualTo(200);
            assertThat(registrations.get()).isEqualTo(before + 1);
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void refusesRegistrationWhenExactSourceRightsAreRevokedDuringEncoding() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-rights-revoked-");
        Path temp = Files.createDirectories(root.resolve("work"));
        Path encoderEntered = root.resolve("encoder-entered");
        Path encoderReleased = root.resolve("encoder-released");
        Path gatedEncoder = root.resolve("gated-ffmpeg");
        Files.writeString(gatedEncoder, """
                #!/bin/sh
                case "$*" in
                    */out.mp4)
                        touch '%s'
                        while [ ! -e '%s' ]; do sleep 0.05; done
                        ;;
                esac
                exec '%s' "$@"
                """.formatted(encoderEntered, encoderReleased, ffmpeg.replace("'", "'\\''")), StandardCharsets.UTF_8);
        assertThat(gatedEncoder.toFile().setExecutable(true)).isTrue();
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        var baseConfig = config(temp, "ultrafast", 120, 64L << 20, 0);
        var gatedConfig = new MediaDevCompositeRenderRuntime.Config(
                gatedEncoder, baseConfig.ffprobe(), temp, baseConfig.timeout(), baseConfig.maxSourceBytes(),
                baseConfig.maxTotalSourceBytes(), baseConfig.maxOutputBytes(), baseConfig.spaceReserveBytes(),
                baseConfig.maxClips(), baseConfig.maxSeconds(), baseConfig.preset());
        HttpServer server = server(runtime, gatedConfig);
        try {
            String base = base(server);
            Fixture fx = fixture(base, runtime, root);
            var request = spec(fx.revisionId(), "revoke-during-encoding", "BOTH", null);
            int before = registrations.get();
            var pending = CompletableFuture.supplyAsync(() -> {
                try {
                    return post(base, request);
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            });

            long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(encoderEntered) && System.nanoTime() < waitUntil) Thread.sleep(10);
            assertThat(Files.exists(encoderEntered)).as("FFmpeg entered the output encoder").isTrue();
            verdicts.put(fx.narration().artifactId(), Verdict.REVOKED);
            Files.createFile(encoderReleased);

            HttpResponse<String> refused = pending.get(30, TimeUnit.SECONDS);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
            assertThat(refused.body()).contains("RIGHTS_DECISION_REVOKED").contains(fx.narration().artifactId());
            assertThat(registrations.get()).isEqualTo(before);
            assertNoRenderWorkspace(temp);
        } finally {
            if (Files.notExists(encoderReleased)) Files.createFile(encoderReleased);
            server.stop(0);
            deleteTree(root);
        }
    }

    // ---------------------------------------------------------------- harness

    private MediaDevCompositeRenderRuntime composite;
    private MediaDevProjectTimelineRuntime projects;
    private MediaDevDubSupport support;
    private MediaDevRequestLedger ledger;

    // ---------------------------------------------------------------- audio peak policy

    @Test
    void audioMixEndsAtTheExactWholeSampleBeforeAFractionalFrameBoundary() throws Exception {
        tools();
        Path temp = Files.createTempDirectory("media-dev-composite-exact-audio-end-");
        try {
            Path raw = temp.resolve("mix.f32");
            run(ffmpeg, "-nostdin", "-v", "error", "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo:d=0.01",
                    "-af", MediaDevCompositeRenderRuntime.audioTimelineLengthFilter(4, 7),
                    "-f", "f32le", raw.toString());
            // The planner's authored end is floor(4 × 48000 / 7), not rounded to the nearest sample.
            assertThat(Files.size(raw)).isEqualTo(27_428L * 2 * Float.BYTES);
        } finally {
            deleteTree(temp);
        }
    }

    @Test
    void hotAudioSumIsLimitedByDefaultRefusedOnRequestAndTheOptionsAreInTheFingerprint() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-peak-");
        Path temp = Files.createDirectories(root.resolve("work"));
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root.resolve("store"), 4, 4);
        HttpServer server = server(runtime, config(temp, "ultrafast", 120, 64L << 20, 0));
        try {
            String base = base(server);
            Fixture fx = fixture(base, runtime, root);
            // the music at +12 dB sums with the narration beep far above the -1 dBTP ceiling
            Map<String, Object> hot = spec(fx.revisionId, "p-hot", "MUX", null);
            hot.put("audio", List.of(Map.of("clipId", "aud-mus", "gainDb", 12.0), Map.of("clipId", "aud-nar", "gainDb", 0.0)));
            hot.put("audioPeakPolicy", "REFUSE");
            HttpResponse<String> refused = post(base, hot);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
            assertThat(refused.body()).contains("COMPOSITE_AUDIO_CLIPS").contains("composition.audio");
            double measured = Double.parseDouble(refused.body().replaceAll(".*measuredTruePeakDbtp\":(-?[0-9.]+).*", "$1"));
            assertThat(measured).as("measured true peak named in the refusal").isGreaterThan(-1.0);

            // LIMIT (the default): the same sum is capped before encoding; the measurements are recorded in the lineage
            hot.put("requestId", "p-limit");
            hot.put("audioPeakPolicy", "LIMIT");
            HttpResponse<String> limited = post(base, hot);
            assertThat(limited.statusCode()).as(limited.body()).isEqualTo(201);
            Map<String, Object> peak = object(object(object(read(limited.body()).get("lineage")).get("composition"))
                    .get("audioPeak"));
            assertThat(peak).containsEntry("policy", "LIMIT").containsEntry("status", "MEASURED")
                    .containsEntry("limiterApplied", true).containsEntry("truePeakCeilingDbtp", -1.0);
            double pre = ((Number) peak.get("preLimitTruePeakDbtp")).doubleValue();
            double post = ((Number) peak.get("postLimitTruePeakDbtp")).doubleValue();
            assertThat(pre).isGreaterThan(-1.0);
            assertThat(post).isLessThanOrEqualTo(-1.0);
            assertThat(((Number) peak.get("maxGainReductionDb")).doubleValue()).isGreaterThan(0.0);
            assertThat(((Number) peak.get("limitedFrames")).longValue()).isPositive();

            // the policy is part of the request fingerprint: the same requestId with REFUSE is a 409
            hot.put("audioPeakPolicy", "REFUSE");
            HttpResponse<String> reuse = post(base, hot);
            assertThat(reuse.statusCode()).as(reuse.body()).isEqualTo(409);
            assertThat(reuse.body()).contains("REQUEST_ID_REUSED");

            // a quiet sum under the default ceiling is not limited at all
            HttpResponse<String> quiet = post(base, spec(fx.revisionId, "p-quiet", "MUX", null));
            assertThat(quiet.statusCode()).as(quiet.body()).isEqualTo(201);
            Map<String, Object> quietPeak = object(object(object(read(quiet.body()).get("lineage")).get("composition"))
                    .get("audioPeak"));
            assertThat(quietPeak).containsEntry("limiterApplied", false).containsEntry("maxGainReductionDb", 0.0);
            assertThat(((Number) quietPeak.get("postLimitTruePeakDbtp")).doubleValue())
                    .isEqualTo(((Number) quietPeak.get("preLimitTruePeakDbtp")).doubleValue());

            // the ceiling is range checked with a typed path
            Map<String, Object> outOfRange = spec(fx.revisionId, "p-range", "MUX", null);
            outOfRange.put("truePeakCeilingDbtp", -0.05);
            HttpResponse<String> range = post(base, outOfRange);
            expect(range, 422, "AUDIO_PEAK_CEILING_OUT_OF_RANGE", "truePeakCeilingDbtp");
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    @Test
    void limiterOutputThatExceedsStagingCapIsRefusedBeforeEncodeWithoutPublicationAndCleansWorkspace() throws Exception {
        tools();
        Path root = Files.createTempDirectory("media-dev-composite-limiter-staging-");
        Path temp = Files.createDirectories(root.resolve("work"));
        long stagingCap = 16L << 20;
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(
                root.resolve("store"), 4, 4, stagingCap, 4L << 20);
        Path outputEncodeMarker = root.resolve("output-encoder-dispatched");
        Path wrappedFfmpeg = root.resolve("ffmpeg-track-output.sh");
        Files.writeString(wrappedFfmpeg, "#!/bin/sh\ncase \"$*\" in */out.mp4*) touch '"
                + outputEncodeMarker + "' ;; esac\nexec '" + ffmpeg.replace("'", "'\\''")
                + "' \"$@\"\n", StandardCharsets.UTF_8);
        assertThat(wrappedFfmpeg.toFile().setExecutable(true)).isTrue();
        var baseConfig = config(temp, "ultrafast", 120, 64L << 20, 0);
        var trackedConfig = new MediaDevCompositeRenderRuntime.Config(
                wrappedFfmpeg, baseConfig.ffprobe(), temp, baseConfig.timeout(), baseConfig.maxSourceBytes(),
                baseConfig.maxTotalSourceBytes(), baseConfig.maxOutputBytes(), baseConfig.spaceReserveBytes(),
                baseConfig.maxClips(), baseConfig.maxSeconds(), baseConfig.preset());
        HttpServer server = server(runtime, trackedConfig);
        try {
            String base = base(server);
            Fixture fx = fixture(base, runtime, root);
            Path longAudioPath = root.resolve("hot-25s.wav");
            Path longVideoPath = root.resolve("video-tail-21s.mp4");
            run(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                    "aevalsrc=0.8*sin(2*PI*440*t):s=48000:d=25", "-ac", "1", "-ar", "48000",
                    "-c:a", "pcm_s16le", longAudioPath.toString());
            run(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                    "color=c=0x365b74:s=320x240:r=25:d=21", "-an", "-c:v", "libx264", "-preset", "ultrafast",
                    "-pix_fmt", "yuv420p", "-threads", "1", "-movflags", "+faststart", longVideoPath.toString());
            MediaArtifact hotAudio = upload(runtime, "hot-25s.wav", "audio/wav", Files.readAllBytes(longAudioPath));
            MediaArtifact videoTail = upload(runtime, "video-tail-21s.mp4", "video/mp4", Files.readAllBytes(longVideoPath));
            String longRevision = edit(base, fx.projectId(), fx.revisionId(), List.of(
                    clip("v-tail", "video-main", videoTail, 0, 21_000, 4_000, 21_000),
                    clip("aud-nar", "audio-nar", hotAudio, 0, 25_000, 0, 25_000),
                    clip("aud-mus", "audio-mus", hotAudio, 0, 25_000, 0, 25_000)));

            long stagedSourceBytes = fx.a().sizeBytes() + fx.b().sizeBytes() + fx.graphic().sizeBytes()
                    + hotAudio.sizeBytes() + videoTail.sizeBytes();
            long audioScratchBytes = 25L * 48_000 * 2 * Float.BYTES;
            long baseStaging = MediaDevCompositeRenderRuntime.audioStagingBytes(
                    stagedSourceBytes, audioScratchBytes, 0, false);
            long withLimiterOutput = MediaDevCompositeRenderRuntime.audioStagingBytes(
                    stagedSourceBytes, audioScratchBytes, 0, true);
            assertThat(baseStaging).as("initial staging fits under the configured server cap")
                    .isLessThanOrEqualTo(stagingCap);
            assertThat(withLimiterOutput).as("the additional limiter output crosses that same cap")
                    .isGreaterThan(stagingCap);

            Map<String, Object> request = spec(longRevision, "limiter-staging-cap", "MUX", null);
            request.put("audio", List.of(Map.of("clipId", "aud-mus", "gainDb", 0.0),
                    Map.of("clipId", "aud-nar", "gainDb", 0.0)));
            request.put("audioPeakPolicy", "LIMIT");
            int registrationsBefore = registrations.get();

            HttpResponse<String> refused = post(base, request);

            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
            assertThat(refused.body()).contains("STAGING_BUDGET_EXCEEDED", "limits.staging",
                    "encoder dispatch has not occurred");
            assertThat(Files.exists(outputEncodeMarker)).as("the final MP4 encoder never starts").isFalse();
            assertThat(registrations.get()).as("no output artifact was published").isEqualTo(registrationsBefore);
            assertNoRenderWorkspace(temp);
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    private static MediaDevCompositeRenderRuntime.Config config(Path temp, String preset, double maxSeconds,
                                                                long maxOutput, long reserve) {
        String ffmpeg = System.getenv(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        String ffprobe = System.getenv(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        return new MediaDevCompositeRenderRuntime.Config(Path.of(ffmpeg == null ? "/none" : ffmpeg),
                Path.of(ffprobe == null ? "/none" : ffprobe), temp, Duration.ofMinutes(3), 64L << 20, 256L << 20,
                maxOutput, reserve, 64, maxSeconds, preset);
    }

    private HttpServer server(MediaRuntime runtime, MediaDevCompositeRenderRuntime.Config config) throws Exception {
        return server(runtime, config, () -> Long.MAX_VALUE);
    }

    private HttpServer server(MediaRuntime runtime, MediaDevCompositeRenderRuntime.Config config,
                              java.util.function.LongSupplier free) throws Exception {
        projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = MediaDevProjectRenderHttpTest.server(runtime, projects, null);
        server.removeContext("/");
        ledger = MediaDevRequestLedger.inMemory();
        MediaDevProjectRenderRuntime.OutputRegistrar canonical = MediaDevProjectRenderRuntime.canonicalRegistrar(runtime);
        MediaDevProjectRenderRuntime.OutputRegistrar counting = new MediaDevProjectRenderRuntime.OutputRegistrar() {
            @Override public MediaDevProjectRenderRuntime.Registered register(
                    MediaDevProjectRenderRuntime.RegistrationContext context,
                    com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest request, String key, byte[] bytes) {
                var result = canonical.register(context, request, key, bytes);
                if (!result.replayed()) registrations.incrementAndGet();
                return result;
            }
            @Override public MediaDevProjectRenderRuntime.Registered register(
                    MediaDevProjectRenderRuntime.RegistrationContext context,
                    com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest request, String key, byte[] bytes,
                    Runnable beforeCommit) {
                var result = canonical.register(context, request, key, bytes, beforeCommit);
                if (!result.replayed()) registrations.incrementAndGet();
                return result;
            }
        };
        support = new MediaDevDubSupport(runtime, counting, resolver);
        composite = new MediaDevCompositeRenderRuntime(runtime, projects, support, ledger, config, free);
        MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, projects).withDevComposite(composite);
        server.createContext("/", new MediaSecurityFilter(handler, "dev", Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_DEV_JWT_HMAC_SECRET", "test-only-dev-project-secret-at-least-32-bytes"),
                java.time.Clock.fixed(java.time.Instant.parse("2026-11-13T20:00:00Z"), java.time.ZoneOffset.UTC)));
        return server;
    }

    private void tools() {
        ffmpeg = System.getenv(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        ffprobe = System.getenv(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        Assumptions.assumeTrue(ffmpeg != null && ffprobe != null && Files.isExecutable(Path.of(ffmpeg)),
                "MEDIA_DEV_RENDER_FFMPEG/FFPROBE are not configured");
    }

    record Fixture(String projectId, String revisionId, MediaArtifact a, MediaArtifact b, MediaArtifact narration,
                   MediaArtifact music, MediaArtifact graphic, MediaArtifact vtt, MediaArtifact credit) { }

    private record OwnerRenderSetup(
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest rendererRequest,
            RenderSubmissionSnapshot snapshot) { }

    private Fixture fixture(String base, MediaRuntime runtime, Path root) throws Exception {
        Path gen = Files.createDirectories(root.resolve("gen"));
        Path a = gen.resolve("a.mp4"), b = gen.resolve("b.mp4"), narration = gen.resolve("narration.wav"),
                music = gen.resolve("music.wav");
        colours(a, 25, "320x240", "red", "0x00FF00", "blue", "yellow");
        colours(b, 30, "640x360", "white", "black", "magenta", "cyan");
        run(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                "sine=f=1000:r=48000:d=0.2,volume=4,adelay=1000,apad=whole_dur=4", "-ac", "1", "-c:a", "pcm_s16le",
                narration.toString());
        run(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=f=220:r=48000:d=4,volume=4,pan=stereo|c0=c0|c1=c0",
                "-c:a", "pcm_s16le", music.toString());
        BufferedImage image = new BufferedImage(100, 30, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 30; y++) for (int x = 0; x < 100; x++) image.setRGB(x, y, 0xffff00ff);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(image, "png", png);
        BufferedImage creditImage = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) creditImage.setRGB(x, y, 0xff00ffff);
        ByteArrayOutputStream creditPng = new ByteArrayOutputStream();
        ImageIO.write(creditImage, "png", creditPng);
        String vtt = "WEBVTT\n\n00:00:00.500 --> 00:00:01.500\nHello world\n\n00:00:02.500 --> 00:00:03.500\nSecond cue\n";
        MediaArtifact artifactA = upload(runtime, "a.mp4", "video/mp4", Files.readAllBytes(a));
        MediaArtifact artifactB = upload(runtime, "b.mp4", "video/mp4", Files.readAllBytes(b));
        MediaArtifact artifactN = upload(runtime, "narration.wav", "audio/wav", Files.readAllBytes(narration));
        MediaArtifact artifactM = upload(runtime, "music.wav", "audio/wav", Files.readAllBytes(music));
        MediaArtifact artifactG = upload(runtime, "lower-third.png", "image/png", png.toByteArray());
        MediaArtifact artifactV = upload(runtime, "cues.vtt", "text/vtt", vtt.getBytes(StandardCharsets.UTF_8));
        MediaArtifact artifactCredit = upload(runtime, "final-credit.png", "image/png", creditPng.toByteArray());
        String workspaceId = (String) read(send(base, "GET", "/dev/v1/context", null, OWNER, RENDER_PERMISSIONS).body())
                .get("selectedAuthorizedWorkspaceId");
        HttpResponse<String> project = send(base, "POST", "/dev/v1/projects", JSON.writeValueAsString(Map.of(
                "selectedAuthorizedWorkspaceId", workspaceId, "title", "Composite", "requestId", "proj-" + root.getFileName())),
                OWNER, RENDER_PERMISSIONS);
        assertThat(project.statusCode()).as(project.body()).isEqualTo(201);
        String projectId = (String) object(read(project.body()).get("project")).get("projectId");
        currentProject = projectId;
        String head = (String) object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null, OWNER, RENDER_PERMISSIONS)
                .body()).get("currentRevision")).get("revisionId");
        HttpResponse<String> timeline = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                JSON.writeValueAsString(Map.of("expectedHeadRevisionId", head, "timelineId", "timeline-main",
                        "requestId", "timeline-create-" + projectId)), OWNER,
                RENDER_PERMISSIONS);
        assertThat(timeline.statusCode()).as(timeline.body()).isEqualTo(201);
        head = (String) object(read(timeline.body()).get("revision")).get("revisionId");
        head = edit(base, projectId, head, List.of(
                Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                track("video-main", "VIDEO", 0), track("audio-nar", "AUDIO", 1), track("audio-mus", "AUDIO", 2),
                track("overlay-main", "OVERLAY", 3), track("caption-main", "CAPTION", 4)));
        head = edit(base, projectId, head, List.of(
                clip("v-a", "video-main", artifactA, 1000, 3000, 0, 2000),
                clip("v-b", "video-main", artifactB, 0, 2000, 2000, 2000),
                clip("aud-nar", "audio-nar", artifactN, 0, 4000, 0, 4000),
                clip("aud-mus", "audio-mus", artifactM, 0, 4000, 0, 4000),
                clip("ov-1", "overlay-main", artifactG, 0, 2000, 2000, 2000),
                clip("cap-1", "caption-main", artifactV, 0, 4000, 0, 4000)));
        return new Fixture(projectId, head, artifactA, artifactB, artifactN, artifactM, artifactG, artifactV, artifactCredit);
    }

    private Fixture withCanonicalCredit(String base, Fixture fx) throws Exception {
        String head = edit(base, fx.projectId(), fx.revisionId(), List.of(
                Map.of("type", "addTrack", "trackId", "credit-main", "sceneId", "scene-main", "trackKind", "OVERLAY",
                        "order", 5, "semanticRole", "CREDIT")));
        head = edit(base, fx.projectId(), head, List.of(
                clip("v-final-tail", "video-main", fx.a(), 0, 2000, 4000, 2000),
                clip("credit-slate", "credit-main", fx.credit(), 0, 5000, 1000, 5000)));
        return new Fixture(fx.projectId(), head, fx.a(), fx.b(), fx.narration(), fx.music(), fx.graphic(), fx.vtt(), fx.credit());
    }

    private Fixture withUniformCanonicalCredit(String base, Fixture fx) throws Exception {
        String head = edit(base, fx.projectId(), fx.revisionId(), List.of(
                Map.of("type", "removeClip", "clipId", "aud-mus"),
                Map.of("type", "removeTrack", "trackId", "audio-mus"),
                Map.of("type", "removeClip", "clipId", "ov-1"),
                Map.of("type", "removeTrack", "trackId", "overlay-main")));
        head = edit(base, fx.projectId(), head, List.of(
                Map.of("type", "addTrack", "trackId", "credit-main", "sceneId", "scene-main", "trackKind", "OVERLAY",
                        "order", 5, "semanticRole", "CREDIT")));
        head = edit(base, fx.projectId(), head, List.of(
                clip("v-b", "video-main", fx.a(), 0, 2000, 2000, 2000),
                clip("v-final-tail", "video-main", fx.a(), 0, 2000, 4000, 2000),
                clip("credit-slate", "credit-main", fx.credit(), 0, 5000, 1000, 5000)));
        return new Fixture(fx.projectId(), head, fx.a(), fx.b(), fx.narration(), fx.music(), fx.graphic(), fx.vtt(), fx.credit());
    }

    private Fixture withMixedGeometryCanonicalCredit(String base, Fixture fx) throws Exception {
        String head = edit(base, fx.projectId(), fx.revisionId(), List.of(
                Map.of("type", "removeClip", "clipId", "aud-mus"),
                Map.of("type", "removeTrack", "trackId", "audio-mus"),
                Map.of("type", "removeClip", "clipId", "ov-1"),
                Map.of("type", "removeTrack", "trackId", "overlay-main")));
        head = edit(base, fx.projectId(), head, List.of(
                Map.of("type", "addTrack", "trackId", "credit-main", "sceneId", "scene-main", "trackKind", "OVERLAY",
                        "order", 5, "semanticRole", "CREDIT")));
        head = edit(base, fx.projectId(), head, List.of(
                clip("v-final-tail", "video-main", fx.a(), 0, 2000, 4000, 2000),
                clip("credit-slate", "credit-main", fx.credit(), 0, 5000, 1000, 5000)));
        return new Fixture(fx.projectId(), head, fx.a(), fx.b(), fx.narration(), fx.music(), fx.graphic(), fx.vtt(), fx.credit());
    }

    enum RecorderPublication { PUBLISH, ROLLBACK, REVOKE }

    /** Reuses the recorder fixture with the real artifact owner leased by the registration test. */
    static void verifyRegisteredCreditPlayback(MediaArtifactStore artifacts, MediaDevProjectTimelineRuntime projects,
            AuthenticatedPrincipal actor, MediaCanonicalJobSubmitRequest.ProjectRevisionRef successor,
            CurrentRegisteredCreditAuthority authority,
            MediaCanonicalRecorderRenderPlanResolver.CurrentCaptureReceiptReader captureReader,
            CaptureFinalizationReceipt capture, byte[] expectedPng,
            MediaRecorderCaptionFixture.Binding caption, MediaRecorderFileNarrationAuthority narrationAuthority,
            Map<String, String> environment, RecorderPublication publication) throws Exception {
        var fixture = new MediaDevCompositeRenderHttpTest();
        fixture.tools();
        Path root = Files.createTempDirectory("media-dev-registered-credit-playback-");
        var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwnerWithRecorderNarration(
                successor, actor, projects, "fixture-purpose", captureReader, authority, narrationAuthority);
        if (publication != RecorderPublication.PUBLISH) {
            try {
                verifyRecorderPublicationFault(root, fixture, artifacts, projects, actor, owner,
                        captureReader, authority, narrationAuthority, caption, environment, publication);
            } finally {
                deleteTree(root);
            }
            return;
        }
        var sourceRights = new MediaRecorderHostRightsFixture(artifacts, actor, owner.sourceSnapshot().artifactVersionRefs());
        MediaJobStore jobs = recorderJobStore();
        try (var runtime = recorderRuntime(root, artifacts, jobs, sourceRights, environment)) {
            var renderer = recorderRenderer(root, fixture, runtime, projects);
            assertThat(owner.plan().canonicalMaterial()).containsEntry("videoProducerBindings", List.of(Map.of(
                    "clipId", "video-clip", "provenanceClass", "RECORDER_CAPTURE", "captureReceiptRef", capture.receiptRef(),
                    "exactArtifactVersionRef", capture.exactArtifactVersionRef().canonicalRef())));
            var server = MediaDevProjectRenderHttpTest.recorderHostServer(runtime, projects, renderer);
            try (var client = HttpClient.newHttpClient()) {
                var host = recorderHttp(client, server, actor);
                String requestId = "render-registered-credit-playback";
                var request = MediaCanonicalRecorderRenderPlanResolverTest.validRequest(owner, actor, requestId, "fixture-purpose");
                byte[] requestBody = JSON.writeValueAsBytes(request.canonicalRequest());
                MediaCanonicalJobSubmitRequest.parse(requestBody, JSON, actor.tenantId());
                assertThat(recorderJson(host, "POST", "/api/v2/jobs", requestBody, 422))
                        .containsEntry("outcome", "REJECTED").doesNotContainKey("logicalJobId");
                assertThat(jobs.findByRequest(actor.tenantId(), requestId)).isEmpty();
                var captureCurrent = new AtomicBoolean(true);
                renderer.bindRecorderSourceOwners(
                        (attempt, receipt, artifact, reader, purpose) -> captureCurrent.get()
                                ? captureReader.find(attempt, receipt, artifact, reader, purpose) : java.util.Optional.empty(),
                        authority, narrationAuthority, caption.currentGate(artifacts, actor));
                var sdk = verifyPackedRecorderSdkWhenConfigured(root, host, actor, requestBody);
                var accepted = sdk == null ? recorderJson(host, "POST", "/api/v2/jobs", requestBody, 202)
                        : object(sdk.transcript().get("accepted"));
                assertThat(accepted).containsEntry("outcome", "REQUEST_ACKNOWLEDGED");
                String jobId = (String) accepted.get("logicalJobId");
                assertThat(jobId).isNotBlank();
                MediaRuntime.RecorderRenderReadback readback = awaitRecorderResult(runtime, jobId, actor);
                var result = readback.result().orElseThrow();
                assertThat(result.resolvedPlanVersionRef()).isEqualTo(owner.planVersion());
                assertThat(result.exactSourceVersionRefs()).containsExactlyElementsOf(owner.sourceSnapshot().artifactVersionRefs());
                assertThat(result.companionArtifacts()).hasSize(1);
                assertThat(result.companionArtifacts().getFirst().verifiedCompanion().exactOrderedCaptionSourceVersionRefs())
                        .extracting(RenderSourceArtifactVersionRef::versionId).containsExactly(caption.artifact().versionId());

                var replay = sdk == null ? recorderJson(host, "POST", "/api/v2/jobs", requestBody, 202)
                        : object(sdk.transcript().get("replay"));
                assertThat(replay).containsEntry("outcome", "REQUEST_ACKNOWLEDGED").containsEntry("logicalJobId", jobId);
                var replayReceipt = object(replay.get("durableAdmissionReceipt"));
                var initialReceipt = object(accepted.get("durableAdmissionReceipt"));
                assertThat(replayReceipt).containsEntry("replayDisposition", "SAME_REQUEST_REPLAY")
                        .containsEntry("acceptedAt", initialReceipt.get("acceptedAt"))
                        .containsEntry("requestFingerprint", initialReceipt.get("requestFingerprint"));
                assertThat(jobs.findProcessingAttempt(actor.tenantId(), jobId, 1)).isPresent();
                assertThat(jobs.findProcessingAttempt(actor.tenantId(), jobId, 2)).isEmpty();
                assertThat(runtime.readRecorderRenderResult(jobId, actor).result()).contains(result);
                var observation = recorderJson(host, "GET", "/api/v2/jobs/" + jobId, null, 200);
                assertThat(observation).containsEntry("outcome", "OBSERVED");
                var observedResult = object(object(observation.get("job")).get("result"));
                assertThat(observedResult).containsKey("recorderRenderResult")
                        .containsEntry("outputVersionRefs", List.of(result.artifactVersionRef().canonicalRef()));
                captureCurrent.set(false);
                assertThat(recorderJson(host, "POST", "/api/v2/jobs", requestBody, 503))
                        .containsEntry("outcome", "UNKNOWN_OUTCOME").doesNotContainKey("durableAdmissionReceipt");
                assertThat(jobs.findProcessingAttempt(actor.tenantId(), jobId, 2)).isEmpty();

                if (sdk != null) {
                    assertThat(object(sdk.transcript().get("result")))
                            .containsEntry("contentDigest", result.contentDigest())
                            .containsEntry("sourceSnapshotDigest", result.sourceSnapshotDigest());
                }
                byte[] playable = sdk == null ? loadExactRecorderArtifact(host, artifacts, actor, result.artifactVersionRef())
                        : Files.readAllBytes(sdk.playableFile());
                assertThat(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(playable)))
                        .isEqualTo(result.contentDigest());
                Path file = Files.write(root.resolve("owner-registered.mp4"), playable);
                byte[] exactSidecar = sdk == null ? loadExactRecorderArtifact(
                        host, artifacts, actor, result.companionArtifacts().getFirst().artifactVersionRef())
                        : Files.readAllBytes(sdk.captionFile());
                assertThat(MediaDevWebVtt.parse(exactSidecar))
                        .containsExactlyElementsOf(MediaDevWebVtt.parse(caption.candidate().bytes()));
                assertThat(fixture.subtitleCues(file)).containsExactly(
                        "00:00:01,000 --> 00:00:02,000 " + MediaRecorderCaptionFixture.TEXT);
                short[] decoded = fixture.audio(file);
                assertThat(maxAmplitude(decoded, 0, 48_000)).isGreaterThan(100);
                assertThat(maxAmplitude(decoded, 144_000, 192_000)).isLessThan(10);
                assertThat(nearly(fixture.frame(file, 149), 0, 0, 0, 0, 255)).isTrue();
                var reference = ImageIO.read(new ByteArrayInputStream(expectedPng));
                assertCreditPixels(reference, fixture.frame(file, 150));
                assertCreditPixels(reference, fixture.frame(file, 299));

                sourceRights.revokeSource(caption.artifact());
                for (var output : List.of(result.artifactVersionRef(),
                        result.companionArtifacts().getFirst().artifactVersionRef())) {
                    var artifact = artifacts.artifact(actor.tenantId(), output).orElseThrow();
                    String path = recorderContentPath(artifact);
                    var denied = host.send("GET", path, null);
                    assertThat(denied.statusCode()).isEqualTo(404);
                    assertThat(read(new String(denied.body(), StandardCharsets.UTF_8))).containsKey("error");

                    var rangeRequest = HttpRequest.newBuilder(URI.create(host.base() + path))
                            .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + host.token())
                            .header("X-Tenant-Id", host.tenantId()).header("Range", "bytes=0-31").GET().build();
                    var rangeDenied = client.send(rangeRequest, HttpResponse.BodyHandlers.ofByteArray());
                    assertThat(rangeDenied.statusCode()).isEqualTo(404);
                    assertThat(rangeDenied.headers().firstValue("Content-Range")).isEmpty();
                }
                assertThat(loadExactRecorderArtifact(host, artifacts, actor, capture.exactArtifactVersionRef())).isNotEmpty();
            } finally {
                server.stop(0);
            }
        } finally {
            deleteTree(root);
        }
    }

    private static MediaRuntime recorderRuntime(Path root, MediaArtifactStore artifacts, MediaJobStore jobs,
            MediaRecorderHostRightsFixture rights, Map<String, String> environment) {
        return new MediaRuntime(new MediaRuntimeConfig(true, "dev", 8093,
                1_048_576, 131_072, 32L << 20, Duration.ofSeconds(60), 2, "", "", true, false, root, 0, 4, 4),
                artifacts, jobs, new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)), MediaLifecyclePublisher.disabled(),
                List.of(new MediaDevProjectRenderHttpTest.NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                List.of(), rights, null, java.time.Clock.systemUTC(), null,
                MediaRecorderHostRightsFixture.nativeFeed(environment));
    }

    private static MediaJobStore recorderJobStore() {
        return ServiceLoader.load(MediaJobStore.class).stream()
                .filter(provider -> provider.type().getSimpleName().equals("PostgresqlMediaJobStore"))
                .findFirst().orElseThrow().get();
    }

    private static MediaArtifactStore recorderArtifactStore() {
        return ServiceLoader.load(MediaArtifactStore.class).stream()
                .filter(provider -> provider.type().getSimpleName().equals("S3PostgresqlMediaArtifactStore"))
                .findFirst().orElseThrow().get();
    }

    private static MediaDevCompositeRenderRuntime recorderRenderer(Path root, MediaDevCompositeRenderHttpTest fixture,
            MediaRuntime runtime, MediaDevProjectTimelineRuntime projects) {
        var support = new MediaDevDubSupport(runtime, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime),
                fixture.resolver);
        return new MediaDevCompositeRenderRuntime(runtime, projects, support, MediaDevRequestLedger.inMemory(),
                config(root, "ultrafast", 120, 64L << 20, 0), () -> Long.MAX_VALUE);
    }

    private static void verifyRecorderPublicationFault(Path root, MediaDevCompositeRenderHttpTest fixture,
            MediaArtifactStore ownerArtifacts, MediaDevProjectTimelineRuntime projects, AuthenticatedPrincipal actor,
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner,
            MediaCanonicalRecorderRenderPlanResolver.CurrentCaptureReceiptReader captureReader,
            CurrentRegisteredCreditAuthority creditAuthority, MediaRecorderFileNarrationAuthority narrationAuthority,
            MediaRecorderCaptionFixture.Binding caption, Map<String, String> environment,
            RecorderPublication publication) throws Exception {
        boolean revoke = publication == RecorderPublication.REVOKE;
        String requestId = revoke ? "recorder-revoked-source-publication" : "recorder-rollback-publication";
        var request = MediaCanonicalRecorderRenderPlanResolverTest.validRequest(owner, actor, requestId, "fixture-purpose");
        byte[] requestBody = JSON.writeValueAsBytes(request.canonicalRequest());
        String jobId;
        Map<String, Object> originalReceipt;
        List<MediaArtifact> staged;
        try (var fault = new MediaRecorderRollbackFixture(environment); var client = HttpClient.newHttpClient()) {
            var sourceRights = new MediaRecorderHostRightsFixture(
                    ownerArtifacts, actor, owner.sourceSnapshot().artifactVersionRefs(), revoke ? fault : null);
            if (revoke) {
                fault.registerSources(ownerArtifacts, actor, owner.sourceSnapshot().artifactVersionRefs());
                fault.pauseCompletion();
            } else {
                fault.interruptCompletion();
            }
            var firstJobs = recorderJobStore();
            try (var runtime = recorderRuntime(root, recorderArtifactStore(), firstJobs, sourceRights, environment)) {
                var renderer = recorderRenderer(root, fixture, runtime, projects);
                renderer.bindRecorderSourceOwners(captureReader, creditAuthority, narrationAuthority,
                        caption.currentGate(ownerArtifacts, actor));
                var server = MediaDevProjectRenderHttpTest.recorderHostServer(runtime, projects, renderer);
                try {
                    var host = recorderHttp(client, server, actor);
                    var accepted = recorderJson(host, "POST", "/api/v2/jobs", requestBody, 202);
                    originalReceipt = object(accepted.get("durableAdmissionReceipt"));
                    jobId = (String) accepted.get("logicalJobId");
                    if (revoke) {
                        fault.awaitPausedCompletion();
                        assertThat(fault.finalizedOutputs(actor.tenantId(), jobId)).isZero();
                        assertThat(fault.completedEvents(actor.tenantId(), jobId)).isZero();
                        fault.revokeExactSource(actor, owner.sourceSnapshot().artifactVersionRefs().getFirst());
                        fault.releaseBarrier();
                    }
                    var job = awaitRecorderState(runtime, jobId, actor, JobStatus.OUTCOME_UNKNOWN);
                    var attempt = firstJobs.findProcessingAttempt(actor.tenantId(), jobId, 1).orElseThrow();
                    assertThat(attempt.finality()).isEqualTo(AttemptFinality.UNKNOWN);
                    assertThat(firstJobs.findProcessingAttempt(actor.tenantId(), jobId, 2)).isEmpty();
                    assertThat(firstJobs.findRecorderRenderResult(actor.tenantId(), jobId)).isEmpty();
                    assertThat(fault.finalizedOutputs(actor.tenantId(), jobId)).isZero();
                    assertThat(fault.completedEvents(actor.tenantId(), jobId)).isZero();

                    String primaryKey = MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                            actor.tenantId(), jobId, requestId, job.requestFingerprint(), attempt.attemptNumber(),
                            attempt.fencingToken(), attempt.outputSlotId());
                    String companionKey = MediaRecorderRenderContracts.renderCompanionUploadIdempotencyKey(
                            actor.tenantId(), jobId, requestId, job.requestFingerprint(), attempt.attemptNumber(),
                            attempt.fencingToken(), attempt.outputSlotId(),
                            com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR);
                    var stagedReceipts = List.of(stagedRecorderReceipt(ownerArtifacts, actor, primaryKey),
                            stagedRecorderReceipt(ownerArtifacts, actor, companionKey));
                    staged = stagedReceipts.stream().map(receipt -> receipt.artifact().orElseThrow()).toList();
                    assertThat(staged).extracting(MediaArtifact::contentType).containsExactly("video/mp4", "text/vtt");
                    var observation = recorderJson(host, "GET", "/api/v2/jobs/" + jobId, null, 200);
                    assertThat(observation.toString()).doesNotContain("recorderRenderResult", staged.getFirst().artifactId(),
                            staged.getLast().artifactId());
                    for (var receipt : stagedReceipts) {
                        MediaArtifact artifact = receipt.artifact().orElseThrow();
                        String uploadId = receipt.session().uploadId();
                        String workspace = ownerArtifacts.lifecycleWorkspaceId(actor.tenantId(), actor.principalId(),
                                uploadId).orElseThrow();
                        assertThat(runtime.creativeUploadReceipt(actor.tenantId(), actor.principalId(), workspace,
                                receipt.idempotencyKey())).contains(receipt);
                        assertThat(runtime.creativeUploadReceipt(actor.tenantId(), actor.principalId(), "foreign-" + workspace,
                                receipt.idempotencyKey())).isEmpty();
                        String uploadPath = "/api/v1/artifacts/uploads/" + uploadId;
                        assertThat(host.send("GET", uploadPath, null).statusCode()).as("staged recorder upload").isEqualTo(404);
                        assertThat(host.send("POST", uploadPath + "/complete", null).statusCode())
                                .as("staged recorder upload completion").isEqualTo(404);
                        fault.requireNoUploadStarted(actor.tenantId(), uploadId);
                        assertThat(host.send("GET", "/api/v1/artifacts/" + artifact.artifactId(), null).statusCode())
                                .as("staged recorder metadata").isEqualTo(404);
                        assertThat(host.send("GET", recorderContentPath(artifact), null).statusCode())
                                .as("staged recorder bytes").isEqualTo(404);
                        fault.requireNoArtifactCompletion(artifact);
                    }
                } finally {
                    server.stop(0);
                }
            }
            fault.permitCompletion();
            if (revoke) return;
            var restartedJobs = recorderJobStore();
            try (var restarted = recorderRuntime(root, recorderArtifactStore(), restartedJobs, sourceRights, environment)) {
                var renderer = recorderRenderer(root, fixture, restarted, projects);
                renderer.bindRecorderSourceOwners(captureReader, creditAuthority, narrationAuthority,
                        caption.currentGate(ownerArtifacts, actor));
                var server = MediaDevProjectRenderHttpTest.recorderHostServer(restarted, projects, renderer);
                try {
                    var host = recorderHttp(client, server, actor);
                    var replay = recorderJson(host, "POST", "/api/v2/jobs", requestBody, 202);
                    assertThat(replay).containsEntry("logicalJobId", jobId);
                    assertThat(object(replay.get("durableAdmissionReceipt")))
                            .containsEntry("replayDisposition", "SAME_REQUEST_REPLAY")
                            .containsEntry("acceptedAt", originalReceipt.get("acceptedAt"))
                            .containsEntry("requestFingerprint", originalReceipt.get("requestFingerprint"));
                    var result = awaitRecorderResult(restarted, jobId, actor).result().orElseThrow();
                    assertThat(result.artifactVersionRef()).isEqualTo(MediaArtifactVersionReference.from(staged.getFirst()));
                    assertThat(result.companionArtifacts().getFirst().artifactVersionRef())
                            .isEqualTo(MediaArtifactVersionReference.from(staged.getLast()));
                    assertThat(result.resultAuthorityRef().attemptNumber()).isEqualTo(1);
                    assertThat(restartedJobs.findProcessingAttempt(actor.tenantId(), jobId, 2)).isEmpty();
                    assertThat(fault.finalizedOutputs(actor.tenantId(), jobId)).isEqualTo(2);
                    assertThat(fault.completedEvents(actor.tenantId(), jobId)).isEqualTo(1);
                    for (MediaArtifact artifact : staged) {
                        byte[] bytes = loadExactRecorderArtifact(host, ownerArtifacts, actor,
                                MediaArtifactVersionReference.from(artifact));
                        assertThat(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))
                                .isEqualTo(artifact.sha256());
                    }
                } finally {
                    server.stop(0);
                }
            }
        }
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.UploadReceipt stagedRecorderReceipt(
            MediaArtifactStore owner, AuthenticatedPrincipal actor, String key) {
        return owner.findUploadReceipt(actor.tenantId(), actor.principalId(), key).orElseThrow();
    }

    private record PackedRecorderSdkReadback(Map<String, Object> transcript, Path playableFile, Path captionFile) { }

    private static PackedRecorderSdkReadback verifyPackedRecorderSdkWhenConfigured(
            Path work, RecorderHttp host, AuthenticatedPrincipal actor, byte[] requestBody) throws Exception {
        String installedHelper = System.getenv("MEDIA_RECORDER_PACKED_SDK_INSTALLER");
        if (installedHelper == null || installedHelper.isBlank()) return null;

        Path installer = Path.of(installedHelper).toAbsolutePath();
        assertThat(Files.isRegularFile(installer)).as("existing offline SDK package installer").isTrue();
        Path stage = work.resolve("packed-recorder-sdk");
        runRecorderSdkProcess(new ProcessBuilder("node", installer.toString(), "--install-only", stage.toString())
                .directory(work.toFile()), work.resolve("sdk-install.log"), 90);

        Path consumer = stage.resolve("consumer");
        Path script = consumer.resolve("recorder-live.mjs");
        try (var resource = MediaDevCompositeRenderHttpTest.class.getResourceAsStream("/media-recorder-packed-sdk.mjs")) {
            Files.copy(java.util.Objects.requireNonNull(resource, "recorder SDK fixture"), script);
        }
        Path request = Files.write(work.resolve("sdk-request.json"), requestBody);
        Path playable = work.resolve("sdk-recording.mp4");
        Path caption = work.resolve("sdk-caption.vtt");
        Path transcript = work.resolve("sdk-transcript.json");
        var consumerProcess = new ProcessBuilder("node", script.toString(), host.base(), host.tenantId(),
                actor.principalId(), playable.toString(), caption.toString()).directory(consumer.toFile())
                .redirectInput(request.toFile());
        consumerProcess.environment().put("MEDIA_RECORDER_FIXTURE_TOKEN", host.token());
        runRecorderSdkProcess(consumerProcess, transcript, 60);
        return new PackedRecorderSdkReadback(read(Files.readString(transcript)), playable, caption);
    }

    private static void runRecorderSdkProcess(ProcessBuilder builder, Path output, int timeoutSeconds) throws Exception {
        Process process = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)).as("recorder SDK fixture timeout").isTrue();
            assertThat(process.exitValue()).as("recorder SDK fixture: %s", Files.readString(output)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static MediaRuntime.RecorderRenderReadback awaitRecorderResult(
            MediaRuntime runtime, String jobId, AuthenticatedPrincipal actor) throws InterruptedException {
        awaitRecorderState(runtime, jobId, actor, JobStatus.COMPLETED);
        var readback = runtime.readRecorderRenderResult(jobId, actor);
        assertThat(readback.disposition()).isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.PUBLISHED);
        return readback;
    }

    private static ProcessingJob awaitRecorderState(
            MediaRuntime runtime, String jobId, AuthenticatedPrincipal actor, JobStatus expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        do {
            var job = runtime.job(actor.tenantId(), actor.principalId(), jobId).orElseThrow();
            if (job.status() == expected) return job;
            if (job.status() != JobStatus.ACCEPTED && job.status() != JobStatus.RUNNING
                    && !(expected == JobStatus.COMPLETED && job.status() == JobStatus.OUTCOME_UNKNOWN)) {
                assertThat(job.status()).as("durable recorder job: %s", job.failureCode()).isEqualTo(expected);
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The durable recorder job did not reach " + expected);
    }

    private static RecorderHttp recorderHttp(HttpClient client, HttpServer server, AuthenticatedPrincipal actor)
            throws Exception {
        return new RecorderHttp(client, base(server), actor.tenantId(),
                MediaDevProjectRenderHttpTest.token(actor.tenantId(), actor.principalId(),
                        Set.of("media:job:create", "media:job:read", "media:project:dev:read",
                                "media:artifact:read", "media:artifact:write")));
    }

    private record RecorderHttp(HttpClient client, String base, String tenantId, String token) {
        HttpResponse<byte[]> send(String method, String path, byte[] body) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenantId);
            if (body != null) request.header("Content-Type", "application/json");
            return client.send(request.method(method,
                    body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static Map<String, Object> recorderJson(
            RecorderHttp host, String method, String path, byte[] body, int expectedStatus) throws Exception {
        var response = host.send(method, path, body);
        String payload = new String(response.body(), StandardCharsets.UTF_8);
        assertThat(response.statusCode()).as(payload).isEqualTo(expectedStatus);
        return read(payload);
    }

    private static byte[] loadExactRecorderArtifact(RecorderHttp host, MediaArtifactStore artifacts,
            AuthenticatedPrincipal actor, MediaArtifactVersionReference exact) throws Exception {
        var artifact = artifacts.artifact(actor.tenantId(), exact).orElseThrow();
        var response = host.send("GET", recorderContentPath(artifact), null);
        assertThat(response.statusCode()).as("exact artifact download").isEqualTo(200);
        assertThat(response.headers().firstValue("ETag")).contains("\"" + artifact.version().value() + "\"");
        assertThat(response.body()).hasSize((int) artifact.sizeBytes());
        return response.body();
    }

    private static String recorderContentPath(MediaArtifact artifact) {
        return "/dev/v1/artifacts/" + artifact.artifactId()
                + "/content?versionId=" + URLEncoder.encode(artifact.versionId(), StandardCharsets.UTF_8)
                + "&version=" + URLEncoder.encode(artifact.version().value(), StandardCharsets.UTF_8);
    }

    private static int maxAmplitude(short[] samples, int start, int end) {
        int peak = 0;
        for (int index = start; index < end; index++) peak = Math.max(peak, Math.abs((int) samples[index]));
        return peak;
    }

    private static void assertCreditPixels(BufferedImage reference, BufferedImage frame) {
        assertThat(frame.getWidth()).isEqualTo(reference.getWidth());
        assertThat(frame.getHeight()).isEqualTo(reference.getHeight());
        assertThat(nearly(frame, 0, 0, 0, 0, 0)).isTrue();
        int whiteTextPixels = 0;
        int matchingTextPixels = 0;
        for (int y = 0; y < reference.getHeight(); y++) {
            for (int x = 0; x < reference.getWidth(); x++) {
                if ((reference.getRGB(x, y) & 0xffffff) != 0xffffff) continue;
                whiteTextPixels++;
                if (nearly(frame, x, y, 255, 255, 255)) matchingTextPixels++;
            }
        }
        assertThat(whiteTextPixels).isPositive();
        assertThat((double) matchingTextPixels / whiteTextPixels).isGreaterThan(0.90);
    }

    private OwnerRenderSetup ownerRenderSetup(String requestId, Fixture fx) {
        var authenticated = new AuthenticatedPrincipal(TENANT, OWNER, Instant.EPOCH);
        var revision = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(TENANT, fx.projectId(), fx.revisionId());
        var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(revision, authenticated, projects);
        return ownerRenderSetup(requestId, revision, owner);
    }

    private static OwnerRenderSetup ownerRenderSetup(String requestId,
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef revision,
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner) {
        var rendererRequest = new MediaCanonicalRecorderRenderPlanResolver.RendererRequest(
                requestId, revision.projectId(), revision.revisionId(), owner.plan().timelineSnapshot().timelineId(),
                owner.plan().timelineSnapshot().semanticVersionId(), owner.plan().timelineSnapshot(), owner.profile(),
                owner.plan().orderedRoleSources(), owner.plan().exactOrderedCaptionClipRefs(),
                owner.plan().creditSlate(), 30, 1, owner.plan().finalDurationFrames(),
                MediaCanonicalRecorderRenderPlanResolver.MAX_OUTPUT_BYTES,
                "final-playable-recording", owner.plan().captionSidecarRequired());
        RenderSubmissionSnapshot snapshot = new RenderSubmissionSnapshot(
                RenderSubmissionSnapshot.VERSION, requestId, "e".repeat(64),
                RenderSubmissionSnapshot.OPERATION_REF, 1, owner.planVersion(), owner.sourceSnapshot(),
                Map.of("confirmationReceiptRef", "fixture-confirmation"), owner.profile().version(),
                owner.typedInputs(), List.of(), Map.of("purpose", "media.recording.render",
                        "purposeRef", "fixture-purpose", "renderExecutionBounds", Map.of(
                                "maximumOutputBytes", MediaCanonicalRecorderRenderPlanResolver.MAX_OUTPUT_BYTES,
                                "effectiveMaximumOutputBytes", 32L << 20)), "final-playable-recording",
                owner.requiredCompanionArtifacts());
        return new OwnerRenderSetup(owner, rendererRequest, snapshot);
    }

    private Fixture withCreditSource(String base, Fixture fx, MediaArtifact source) throws Exception {
        String head = edit(base, fx.projectId(), fx.revisionId(), List.of(
                clip("credit-slate", "credit-main", source, 0, 5000, 1000, 5000)));
        return new Fixture(fx.projectId(), head, fx.a(), fx.b(), fx.narration(), fx.music(), fx.graphic(), fx.vtt(), source);
    }

    private void assertRejectedCreditSource(Path temp, Fixture fx, String requestId, String code)
            throws Exception {
        OwnerRenderSetup setup = ownerRenderSetup(requestId, fx);
        RenderSubmissionSnapshot snapshot = setup.snapshot();
        AttemptStart claim = renderClaim(requestId, "job-" + requestId, snapshot);
        assertThatThrown(() -> composite.renderVerifiedOutput(claim, snapshot, setup.rendererRequest(), () -> true,
                () -> currentRightsReadback(claim, snapshot)))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                        refusal -> assertThat(refusal.code()).isEqualTo(code));
        assertThat(composite.inFlightCount()).isZero();
        assertThat(registrations.get()).isZero();
        assertNoRenderWorkspace(temp);
    }

    private void colours(Path out, int fps, String size, String... colours) throws Exception {
        List<String> command = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-y"));
        StringBuilder graph = new StringBuilder();
        for (int i = 0; i < colours.length; i++) {
            command.addAll(List.of("-f", "lavfi", "-i", "color=c=" + colours[i] + ":s=" + size + ":r=" + fps + ":d=1"));
            graph.append('[').append(i).append(":v]");
        }
        graph.append("concat=n=").append(colours.length)
                .append(":v=1:a=0[combined];[combined]scale=in_color_matrix=bt601:out_color_matrix=bt709,")
                .append("setparams=range=limited:color_primaries=bt709:color_trc=bt709:colorspace=bt709[v]");
        command.addAll(List.of("-filter_complex", graph.toString(), "-map", "[v]", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
                "-x264-params", "colorprim=bt709:transfer=bt709:colormatrix=bt709:fullrange=off",
                "-crf", "12", out.toString()));
        run(command.toArray(String[]::new));
    }

    private static Map<String, Object> track(String id, String kind, int order) {
        return Map.of("type", "addTrack", "trackId", id, "sceneId", "scene-main", "trackKind", kind, "order", order);
    }

    private static Map<String, Object> clip(String id, String track, MediaArtifact source, long inMs, long outMs,
                                            long startMs, long durationMs) {
        return Map.of("type", "putClip", "clip", Map.of("clipId", id, "sceneId", "scene-main", "trackId", track,
                "source", Map.of("artifactId", source.artifactId(), "artifactVersionId", source.versionId()),
                "sourceIn", time(inMs, "SOURCE_PRESENTATION"), "sourceOut", time(outMs, "SOURCE_PRESENTATION"),
                "storyStart", time(startMs, "STORY"), "storyDuration", time(durationMs, "STORY")));
    }

    private static Map<String, Object> time(long ms, String clock) {
        return Map.of("ticks", Long.toString(ms), "rateNumerator", "1000", "rateDenominator", "1", "clock", clock);
    }

    private String edit(String base, String projectId, String head, List<Map<String, Object>> edits) throws Exception {
        HttpResponse<String> response = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                JSON.writeValueAsString(Map.of("expectedHeadRevisionId", head, "requestId", "timeline-edit-" + head,
                        "edits", edits)), OWNER, RENDER_PERMISSIONS);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return (String) object(read(response.body()).get("revision")).get("revisionId");
    }

    private String head0(String base, String projectId) throws Exception {
        return (String) object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null, OWNER, RENDER_PERMISSIONS)
                .body()).get("currentRevision")).get("revisionId");
    }

    private static MediaDevCompositePlan.Spec plainSpec() {
        return new MediaDevCompositePlan.Spec(W, H, FPS, MediaDevCompositePlan.GapPolicy.REFUSE,
                MediaDevCompositePlan.CaptionMode.MUX, MediaDevCompositePlan.Color.NEUTRAL,
                List.of(new MediaDevCompositePlan.Overlay("ov-1", 20, 100, 1.0)), List.of());
    }

    private static MediaDevCompositePlan.Spec plainSpecWithCredit() {
        return new MediaDevCompositePlan.Spec(W, H, FPS, MediaDevCompositePlan.GapPolicy.REFUSE,
                MediaDevCompositePlan.CaptionMode.MUX, MediaDevCompositePlan.Color.NEUTRAL,
                List.of(new MediaDevCompositePlan.Overlay("ov-1", 20, 100, 1.0),
                        new MediaDevCompositePlan.Overlay("credit-slate", 0, 0, 1.0)), List.of());
    }

    private static AttemptStart renderClaim(String requestId, String jobId, RenderSubmissionSnapshot snapshot) {
        return renderClaim(requestId, jobId, snapshot, TENANT, OWNER);
    }

    private static AttemptStart renderClaim(String requestId, String jobId, RenderSubmissionSnapshot snapshot,
                                            String tenantId, String principalId) {
        String fingerprint = snapshot.requestFingerprint();
        var running = new ProcessingJob(jobId, requestId, tenantId, principalId, "", JobType.RENDER, "", JobStatus.RUNNING,
                java.time.Instant.now(), java.time.Instant.now(), null, Map.of(), "", 2, "", fingerprint,
                RenderSubmissionSnapshot.OPERATION_REF, 1L);
        var attempt = new ProcessingAttempt(tenantId, jobId, requestId, 1, 1, fingerprint, "", "", "",
                AttemptFinality.UNKNOWN, "", "", java.time.Instant.now(), AttemptExecutionKind.LOCAL_RENDER,
                snapshot.outputSlotId());
        return new AttemptStart(running, attempt);
    }

    private static CurrentRightsReadback currentRightsReadback(
            AttemptStart claim, RenderSubmissionSnapshot snapshot) {
        return currentRightsReadback(claim, snapshot, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static CurrentRightsReadback currentRightsReadback(
            AttemptStart claim, RenderSubmissionSnapshot snapshot, Map<String, Object> overrides) {
        var running = claim.running();
        var attempt = claim.attempt();
        RenderPurposeBinding purpose = (RenderPurposeBinding) overrides.getOrDefault(
                "purposeBinding", RenderPurposeBinding.fromSnapshot(snapshot));
        List<RenderSourceArtifactVersionRef> exactSources = (List<RenderSourceArtifactVersionRef>) overrides
                .getOrDefault("exactSourceVersionRefs", snapshot.sourceSnapshot().artifactVersionRefs());
        Instant verifiedAt = (Instant) overrides.getOrDefault("verifiedAt", Instant.now().minusSeconds(1));
        Instant expiresAt = (Instant) overrides.getOrDefault("expiresAt", Instant.now().plusSeconds(60));
        List<SourceRightsDecisionRef> decisions = new ArrayList<>();
        for (int index = 0; index < exactSources.size(); index++) {
            decisions.add(new SourceRightsDecisionRef("fixture-rights-authority", "decision-" + index,
                    exactSources.get(index), purpose.purpose(), verifiedAt, expiresAt, 0));
        }
        return new CurrentRightsReadback(
                MediaRecorderRenderContracts.CURRENT_RIGHTS_READBACK_VERSION,
                purpose,
                (String) overrides.getOrDefault("requestId", running.requestId()),
                (String) overrides.getOrDefault("requestFingerprint", running.requestFingerprint()),
                (String) overrides.getOrDefault("logicalJobId", running.jobId()),
                ((Number) overrides.getOrDefault("attemptNumber", attempt.attemptNumber())).intValue(),
                ((Number) overrides.getOrDefault("fencingToken", attempt.fencingToken())).longValue(),
                (String) overrides.getOrDefault("sourceSnapshotId", snapshot.sourceSnapshot().snapshotId()),
                (String) overrides.getOrDefault("sourceSnapshotDigest", snapshot.sourceSnapshot().snapshotDigest()),
                exactSources,
                decisions,
                (RenderPlanVersionRef) overrides.getOrDefault("resolvedPlanVersionRef", snapshot.resolvedPlan()),
                (String) overrides.getOrDefault("renderProfileRef", snapshot.renderProfile().profileRef()),
                (String) overrides.getOrDefault("renderProfileVersionRef", snapshot.renderProfile().profileVersionRef()),
                (String) overrides.getOrDefault("expectedOutputSlotRef", snapshot.outputSlotId()));
    }

    private RenderSubmissionSnapshot renderSnapshot(String requestId, Fixture fx) {
        var timeline = projects.revision(TENANT, OWNER, fx.projectId(), fx.revisionId()).timelines().stream()
                .filter(candidate -> candidate.timelineId().equals("timeline-main")).findFirst().orElseThrow();
        List<String> artifactIds = timeline.graph().clips().stream()
                .map(clip -> clip.source().artifactId()).toList();
        Map<String, MediaArtifact> artifacts = new java.util.LinkedHashMap<>();
        for (MediaArtifact artifact : List.of(fx.a(), fx.b(), fx.graphic(), fx.narration(), fx.music(), fx.vtt(), fx.credit())) {
            artifacts.putIfAbsent(artifact.artifactId(), artifact);
        }
        return renderSnapshot(requestId, artifactIds.stream().map(id -> sourceRef(artifacts.get(id))).toList());
    }

    private static RenderSubmissionSnapshot renderSnapshot(
            String requestId, List<RenderSourceArtifactVersionRef> sourceRefs) {
        String fingerprint = "a".repeat(64);
        String digest = "sha256:" + "b".repeat(64);
        return new RenderSubmissionSnapshot(RenderSubmissionSnapshot.VERSION, requestId, fingerprint,
                RenderSubmissionSnapshot.OPERATION_REF, 1,
                new RenderPlanVersionRef(TENANT, "fixture-plan", digest),
                new RenderSourceSnapshot("fixture-source-snapshot", sourceRefs, digest, true,
                        "fixture-project-revision"),
                Map.of("confirmationReceiptRef", "fixture-confirmation"),
                new RenderProfileVersionRef("fixture-profile", "1", "fixture-profile-v1", digest),
                sourceRefs.stream().map(source -> Map.of("objectType", "media.domain.artifact-version",
                        "identity", Map.of("tenantId", source.tenantId(), "artifactId", source.artifactId(),
                                "versionId", source.versionId()))).toList(), List.of(),
                Map.of("purpose", "media.recording.render", "purposeRef", "fixture-purpose",
                        "rightsDecisionRef", "fixture-rights"), "recording");
    }

    private static RenderSubmissionSnapshot withExecutionBounds(
            RenderSubmissionSnapshot snapshot, Map<String, Object> executionBounds) {
        java.util.LinkedHashMap<String, Object> purposeAndRights = new java.util.LinkedHashMap<>(
                snapshot.resolvedPurposeAndRightsDecisionRefs());
        purposeAndRights.put("renderExecutionBounds", executionBounds);
        return new RenderSubmissionSnapshot(snapshot.version(), snapshot.requestId(), snapshot.requestFingerprint(),
                snapshot.targetOperationRef(), snapshot.targetOperationVersion(), snapshot.resolvedPlan(),
                snapshot.sourceSnapshot(), snapshot.explicitConfirmation(), snapshot.renderProfile(),
                snapshot.typedInputs(), snapshot.destinationOptions(), purposeAndRights, snapshot.outputSlotId(),
                snapshot.requiredCompanionArtifacts());
    }

    private static RenderSourceArtifactVersionRef sourceRef(MediaArtifact artifact) {
        return new RenderSourceArtifactVersionRef(TENANT, artifact.artifactId(), artifact.versionId());
    }

    private Map<String, Object> spec(String revisionId, String requestId, String captions, Map<String, Object> color) {
        Map<String, Object> spec = new java.util.LinkedHashMap<>();
        spec.put("requestId", requestId);
        spec.put("projectId", currentProject);
        spec.put("revisionId", revisionId);
        spec.put("timelineId", "timeline-main");
        spec.put("width", W);
        spec.put("height", H);
        spec.put("framesPerSecond", FPS);
        spec.put("captionMode", captions);
        spec.put("overlays", List.of(Map.of("clipId", "ov-1", "x", 20, "y", 100)));
        spec.put("audio", List.of(Map.of("clipId", "aud-mus", "gainDb", -12.0)));
        if (color != null) spec.put("color", color);
        return spec;
    }

    private String currentProject;

    private Map<String, Object> specAt(String revisionId, String requestId) {
        return spec(revisionId, requestId, "BOTH", null);
    }

    private static Map<String, Object> withGap(Map<String, Object> spec, String policy) {
        spec.put("gapPolicy", policy);
        return spec;
    }

    private HttpResponse<String> post(String base, Map<String, Object> spec) throws Exception {
        return send(base, "POST", "/dev/v1/composite-renders", JSON.writeValueAsString(spec), OWNER, RENDER_PERMISSIONS);
    }

    private String renderOf(String base, Fixture fx, String requestId, Map<String, Object> color) throws Exception {
        HttpResponse<String> response = post(base, spec(fx.revisionId, requestId, "BOTH", color));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return (String) read(response.body()).get("renderId");
    }

    private static void expect(HttpResponse<String> response, int status, String code, String path) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        Map<String, Object> error = read(response.body());
        assertThat(response.body()).contains(code);
        assertThat(response.body()).contains(path);
        assertThat(error.toString()).doesNotContain("ffmpeg").doesNotContain("/tmp/");
    }

    private static org.assertj.core.api.AbstractThrowableAssert<?, ? extends Throwable> assertThatThrown(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        return org.assertj.core.api.Assertions.assertThatThrownBy(callable);
    }

    // ---- media measurements ----

    private BufferedImage frame(Path mp4, int index) throws Exception {
        byte[] png = runBytes(ffmpeg, "-hide_banner", "-loglevel", "error", "-i", mp4.toString(), "-vf",
                "select=eq(n\\," + index + ")", "-frames:v", "1", "-f", "image2pipe", "-vcodec", "png", "-");
        return ImageIO.read(new ByteArrayInputStream(png));
    }

    private static boolean nearly(BufferedImage image, int x, int y, int r, int g, int b) {
        return nearlyRgb(image, x, y, (r << 16) | (g << 8) | b, 24);
    }

    private static boolean nearlyRgb(BufferedImage image, int x, int y, int expectedRgb, int tolerance) {
        int rgb = image.getRGB(x, y);
        return Math.abs(((rgb >> 16) & 0xff) - ((expectedRgb >> 16) & 0xff)) <= tolerance
                && Math.abs(((rgb >> 8) & 0xff) - ((expectedRgb >> 8) & 0xff)) <= tolerance
                && Math.abs((rgb & 0xff) - (expectedRgb & 0xff)) <= tolerance;
    }

    private short[] audio(Path mp4) throws Exception {
        byte[] raw = runBytes(ffmpeg, "-hide_banner", "-loglevel", "error", "-i", mp4.toString(), "-vn", "-af", "pan=mono|c0=c0",
                "-f", "s16le", "-ar", "48000", "-");
        short[] pcm = new short[raw.length / 2];
        java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
        return pcm;
    }

    /** First instant where the 1 kHz marker (amplitude 0.5, far above the -12 dB music) is present. */
    private static double beepOnsetSeconds(short[] pcm) {
        for (int i = 0; i < pcm.length; i++) {
            if (Math.abs(pcm[i]) > 0.3 * 32767 * 0.9) return i / 48_000.0;
        }
        return -1;
    }

    private static double toneAmplitude(short[] pcm, double from, double to, double hz) {
        int start = (int) (from * 48_000), end = (int) (to * 48_000);
        double re = 0, im = 0;
        for (int i = start; i < end; i++) {
            double phase = 2 * Math.PI * hz * i / 48_000.0;
            re += pcm[i] * Math.cos(phase);
            im += pcm[i] * Math.sin(phase);
        }
        return 2 * Math.hypot(re, im) / (end - start);
    }

    private List<String> subtitleCues(Path mp4) throws Exception {
        String srt = new String(runBytes(ffmpeg, "-hide_banner", "-loglevel", "error", "-i", mp4.toString(), "-map", "0:s:0",
                "-f", "srt", "-"), StandardCharsets.UTF_8);
        List<String> cues = new ArrayList<>();
        for (String block : srt.trim().split("\\n\\n")) {
            String[] lines = block.trim().split("\\n");
            cues.add(lines[1] + " " + String.join(" ", java.util.Arrays.copyOfRange(lines, 2, lines.length)));
        }
        return cues;
    }

    /** Pixels in the lower caption band that differ strongly between the burned and the un-burned render. */
    private int burnedPixels(Path burned, Path plain, int index) throws Exception {
        BufferedImage x = frame(burned, index), y = frame(plain, index);
        int count = 0;
        for (int py = 170; py < H; py++) {
            for (int px = 0; px < W; px++) {
                int p = x.getRGB(px, py), q = y.getRGB(px, py);
                int delta = Math.abs(((p >> 16) & 0xff) - ((q >> 16) & 0xff)) + Math.abs(((p >> 8) & 0xff) - ((q >> 8) & 0xff))
                        + Math.abs((p & 0xff) - (q & 0xff));
                if (delta > 120) count++;
            }
        }
        return count;
    }

    private String decodedMd5(Path mp4) throws Exception {
        return run(ffmpeg, "-hide_banner", "-loglevel", "error", "-i", mp4.toString(), "-map", "0:v:0", "-map", "0:a:0",
                "-f", "md5", "-").trim();
    }

    /** {luma 0..255, HSV saturation 0..1} of one pixel of one decoded frame. */
    private double[] lumaSat(Path mp4, int index, int x, int y) throws Exception {
        int rgb = frame(mp4, index).getRGB(x, y);
        double r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
        double max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        return new double[] {0.299 * r + 0.587 * g + 0.114 * b, max == 0 ? 0 : (max - min) / max};
    }

    /** Chroma magnitude sqrt((U-128)^2 + (V-128)^2) of one decoded pixel in YUV 4:4:4 (no RGB clipping involved). */
    private double chroma(Path mp4, int index, int x, int y) throws Exception {
        byte[] raw = runBytes(ffmpeg, "-hide_banner", "-loglevel", "error", "-i", mp4.toString(), "-vf",
                "select=eq(n\\," + index + ")", "-frames:v", "1", "-pix_fmt", "yuv444p", "-f", "rawvideo", "-");
        int u = raw[W * H + y * W + x] & 0xff, v = raw[2 * W * H + y * W + x] & 0xff;
        return Math.hypot(u - 128, v - 128);
    }

    private int[] yuv444Pixel(Path mp4, int width, int height, int index, int x, int y) throws Exception {
        byte[] raw = runBytes(ffmpeg, "-hide_banner", "-loglevel", "error", "-i", mp4.toString(), "-vf",
                "select=eq(n\\," + index + "),format=yuv444p", "-frames:v", "1", "-pix_fmt", "yuv444p",
                "-f", "rawvideo", "-");
        int planeSize = Math.multiplyExact(width, height);
        int offset = Math.addExact(Math.multiplyExact(y, width), x);
        return new int[] {raw[offset] & 0xff, raw[planeSize + offset] & 0xff, raw[2 * planeSize + offset] & 0xff};
    }

    // ---- processes, uploads, cleanup ----

    private Path awaitWorkDirWithEncoder(Path temp) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            try (var dirs = Files.list(temp)) {
                for (Path dir : dirs.toList()) {
                    if (encoderAlive(dir)) return dir;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no running encoder was observed");
    }

    private static boolean encoderAlive(Path workDir) {
        return ProcessHandle.allProcesses().anyMatch(handle -> handle.isAlive() && handle.info().commandLine()
                .map(line -> line.contains(workDir.toString()) && line.contains("libx264")).orElse(false));
    }

    private static String run(String... command) throws Exception {
        return new String(runBytes(command), StandardCharsets.UTF_8);
    }

    private static byte[] runBytes(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        byte[] out = process.getInputStream().readAllBytes();
        if (process.waitFor() != 0) throw new AssertionError("command failed: " + String.join(" ", command));
        return out;
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes) throws Exception {
        String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                TENANT, OWNER, Instant.now(), AssuranceSource.SHARED_SECRET_JWT);
        String key = "fixture-" + name + "-" + digest;
        var session = runtime.beginUpload(new UploadRequest(TENANT, OWNER, name, contentType, bytes.length, digest,
                "INTERNAL", Duration.ofMinutes(30), Map.of()), key, principal, "source-" + key,
                MediaDevProjectRenderHttpTest.WORKSPACE);
        int chunk = runtime.config().maximumChunkBytes();
        for (int offset = 0, index = 0; offset < bytes.length; offset += chunk, index++) {
            runtime.appendUploadChunk(principal, session.uploadId(), index,
                    java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)));
        }
        MediaArtifact artifact = runtime.completeUpload(principal, session.uploadId());
        assertThat(runtime.artifactWorkspaceId(TENANT, OWNER, artifact.artifactId(), artifact.versionId()))
                .contains(MediaDevProjectRenderHttpTest.WORKSPACE);
        return artifact;
    }

    private static byte[] content(MediaRuntime runtime, String artifactId) throws Exception {
        MediaArtifact artifact = runtime.artifact(TENANT, OWNER, artifactId).orElseThrow();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        runtime.copyArtifactContent(TENANT, OWNER, artifactId, artifact.version(), out, 64 << 20).orElseThrow();
        return out.toByteArray();
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (java.io.IOException ignored) { }
            });
        } catch (java.io.IOException ignored) { }
    }
}
