package com.ghatana.media.integration;

import com.ghatana.media.production.rendering.ProtectedRecorderToolchain;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.Decoded;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.decode;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffmpeg;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffprobe;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.kokoroEnvironment;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.modelRoot;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.probe;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.stream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-16 outcome journey {@code media.dev.outcome-translated-dubbed-video}, end to end against REAL processes: a real
 * launcher (PostgreSQL + S3), real Kokoro-82M (persistent GPU worker, English narration and Spanish dub), real Whisper
 * large-v3-turbo (English transcription of the source and Spanish recognition of the dub), real Qwen2.5-VL-7B-Instruct
 * (text-only machine translation through the loopback vision sidecar), real FFmpeg (muxing, tempo, render) and a real
 * rights authority. The source is a pinned, authored animated face and stock Kokoro narration. Separate OIDC
 * ingester and registrar identities establish the scoped license; no human voice consent is asserted.
 *
 * <p>Journey: Kokoro-English-narrated MP4 with on-screen content -> rights attestation of the extracted narration audio
 * -> Whisper English transcript -> Qwen English-to-Spanish translation (segment ids and source-clock times kept) -> a
 * scripted revision as a new version -> Spanish dub with a Spanish stock voice fitted to the source windows
 * (timing metadata) -> Whisper Spanish on the dub (WER against the translation) and independent onset measurement -> the
 * dub, its captions and the source frame rendered to a dubbed MP4 through the existing timeline render path -> launcher
 * restart readback. Faults: unadmitted target language, an overflowing translation (typed, nothing registered, nothing
 * truncated), a voice-clone reference, rights missing (a second unattested source), the sidecar killed (UNKNOWN, one
 * registration on retry), the Kokoro worker killed mid-dub (UNKNOWN, one registration on retry), and rights revoked
 * (translation and dub refused, a replay included, and across a restart).</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevTranslatedDubbedVideoIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    // Independent reference for the pinned synthetic stock source, with no human voice claim.
    private static final String NARRATION = MediaDevJ16TranslationReference.NARRATION;
    private static final List<String> REFERENCE_ES = MediaDevJ16TranslationReference.SPANISH;
    private static final double DUB_WER_MAX = 0.30;

    /**
     * Selects the separately installed, pinned Small DEV candidate when explicitly requested.
     * The default legacy fixture remains unchanged. Selection precedes all inference.
     */
    static void configureWhisper(Map<String, String> environment, Path modelRoot, String smallRoot) throws Exception {
        environment.put("MEDIA_WHISPER_CPP_THREADS", "8");
        if (smallRoot == null || smallRoot.isBlank()) {
            environment.put("MEDIA_WHISPER_CPP_BIN",
                    modelRoot.resolve("runtimes/whisper.cpp-src/build-vulkan/bin/whisper-cli").toString());
            return;
        }
        Path root = Path.of(smallRoot).toRealPath();
        String key = com.ghatana.media.runtime.localmodel.LocalModelManifest.DEV_SMALL_MODEL_KEY;
        var install = com.ghatana.media.runtime.localmodel.LocalModelInstall.inspectShared(
                root.resolve("models").resolve(key), key,
                com.ghatana.media.runtime.localmodel.LocalModelManifest.Modality.SPEECH_TO_TEXT);
        assertThat(install.usable()).as("pinned Spanish Small DEV installation: %s", install.detail()).isTrue();
        Path executable = root.resolve("runtimes/whisper-tiny-v1/whisper-cli").toRealPath();
        assertThat(com.ghatana.media.runtime.localmodel.LocalModelManifest.sha256(executable))
                .isEqualTo(install.manifest().runtime().executableSha256());
        environment.put("MEDIA_WHISPER_MODEL_ROOT", root.toString());
        environment.put("MEDIA_WHISPER_DEV_MODEL_KEY", key);
        environment.put("MEDIA_WHISPER_CPP_BIN", executable.toString());
    }

    static void assertSelectedWhisper(JsonNode transcription) {
        if (System.getenv("MEDIA_DEV_J16_WHISPER_SMALL_ROOT") == null
                || System.getenv("MEDIA_DEV_J16_WHISPER_SMALL_ROOT").isBlank()) return;
        assertThat(transcription.path("transcript").path("lineage").path("model").path("weightsSha256").asString())
                .as("actual J16 transcription must use the selected pinned Small candidate")
                .isEqualTo(com.ghatana.media.runtime.localmodel.LocalModelManifest.DEV_SMALL_WEIGHTS_SHA256);
    }

    @Test
    void isolatedLauncherBecomesReadyWithoutInference() throws Exception {
        try (Live live = Live.start()) {
            live.passed = true;
        }
    }

    @Test
    void isolatedLauncherRestartsAndBecomesReadyWithoutInference() throws Exception {
        try (Live live = Live.start()) {
            live.restart();
            live.passed = true;
        }
    }

    @Test
    void protectedRecorderOciPreflight() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(MediaDevJ16OciFixture.enabled());
        MediaDevJ16OciFixture.prove();
        MediaDevJ16OciFixture.proveSpeech(Path.of(System.getenv("MEDIA_DEV_LICENSE_EVIDENCE_ROOT")), modelRoot());
    }

    @Test
    void licensedVideoRenderPolicyIsBoundToTheExactProjectRevision() throws Exception {
        try (Live live = Live.start()) {
            var source = MediaDevJ16SourceFixture.source();
            String video = live.upload("licensed-video.mp4", "video/mp4", source.mp4());
            var stored = storedArtifact(POSTGRES, live.tenant, live.owner, video);
            live.fixture.register(live.port, video, stored.versionId(), MediaDevJ16SourceFixture.VIDEO_CATALOG);
            String audio = live.upload("licensed-audio.wav", "audio/wav", source.wav());
            var storedAudio = storedArtifact(POSTGRES, live.tenant, live.owner, audio);
            live.fixture.register(live.port, audio, storedAudio.versionId(), MediaDevJ16SourceFixture.AUDIO_CATALOG);
            var first = videoProject(live, video, stored.versionId(), audio, storedAudio.versionId(), "first");
            var other = videoProject(live, video, stored.versionId(), null, null, "other");
            MediaDevJ16ProjectRenderFixture.install(POSTGRES, live.services.resolve("j16-project-policy.json"),
                    live.environment, live.tenant, live.owner, live.fixture.workspace, first.project(),
                    first.revision(), first.timelineVersion(), projectSources(live, List.of(video, audio)));
            live.restart();
            Map<String, Object> request = Map.of("requestId", "j16-policy-" + live.run, "revisionId", first.revision(),
                    "timelineId", "timeline-main", "width", 320, "height", 180, "framesPerSecond", 10, "format", "mp4");
            String path = "/dev/v1/projects/" + first.project() + "/renders";
            JsonNode rendered = live.ownerPost(path, request, 201);
            assertThat(rendered.path("lineage").path("revisionId").asString()).isEqualTo(first.revision());
            assertThat(rendered.path("lineage").path("sources").size()).isEqualTo(2);
            String renderId = rendered.path("renderId").asString();
            var output = storedArtifact(POSTGRES, live.tenant, live.owner, renderId);
            assertThat(sha256(s3Bytes(LOCALSTACK, live.bucket, output)))
                    .isEqualTo(rendered.path("artifact").path("sha256").asString());
            int before = live.rows("renderSchema");
            HttpResponse<String> denied = live.owner("POST", "/dev/v1/projects/" + other.project() + "/renders",
                    Map.of("requestId", "j16-other-" + live.run, "revisionId", other.revision(),
                            "timelineId", "timeline-main", "width", 64, "height", 36, "framesPerSecond", 10, "format", "mp4"));
            assertThat(denied.statusCode()).as(denied.body()).isIn(403, 503);
            assertThat(denied.body()).contains("SOURCE_USE_");
            assertThat(live.rows("renderSchema")).isEqualTo(before);
            live.restart();
            assertThat(live.ownerGet(path + "/" + renderId, 200).path("lineage")).isEqualTo(rendered.path("lineage"));
            assertThat(live.ownerPost(path, request, 200).path("renderId").asString()).isEqualTo(renderId);
            live.passed = true;
        }
    }

    @Test
    void licensedDubWorkerLossAndReplaySurviveRestart() throws Exception {
        try (Live live = Live.start(true)) {
            var source = MediaDevJ16SourceFixture.source();
            String audioId = live.upload("narration-en.wav", "audio/wav", source.wav());
            var audio = storedArtifact(POSTGRES, live.tenant, live.owner, audioId);
            String attestation = live.fixture.register(live.port, audioId, audio.versionId(),
                    MediaDevJ16SourceFixture.AUDIO_CATALOG);
            JsonNode transcript = live.ownerPost("/dev/v1/speech/transcriptions", Map.of(
                    "requestId", "stt-" + live.run, "artifactId", audioId,
                    "artifactVersionId", audio.versionId(), "language", "en"), 201);
            JsonNode translated = live.ownerPost("/dev/v1/translations", translateBody("tr-" + live.run,
                    transcript.path("transcript").path("artifact").path("artifactId").asString(),
                    transcript.path("transcript").path("artifact").path("artifactVersionId").asString(), "en", "es"), 201);
            String translatedId = translated.path("translationId").asString();
            String version = translated.path("translation").path("artifact").path("artifactVersionId").asString();
            // Warm the real worker once so the fault can hold its actual listening socket.
            live.ownerPost("/dev/v1/dubs", dubBody("dub-warm-" + live.run, translatedId, version, null, "ALLOW_SPILL"), 201);
            JsonNode retried = verifyWorkerLoss(live, translatedId, version);
            String dubId = retried.path("dubId").asString();
            live.restart();
            JsonNode reopened = live.ownerGet("/dev/v1/dubs/" + dubId, 200);
            assertSameDubOutputs(reopened.path("outputs"), retried.path("outputs"));
            assertThat(reopened.path("timing")).isEqualTo(retried.path("timing"));
            assertThat(live.ownerPost("/dev/v1/dubs", dubBody("dub-worker-" + live.run,
                    translatedId, version, null, "ALLOW_SPILL"), 200).path("dubId").asString()).isEqualTo(dubId);
            live.fixture.revoke(live.port, attestation);
            HttpResponse<String> revoked = live.owner("POST", "/dev/v1/dubs",
                    dubBody("dub-worker-" + live.run, translatedId, version, null, "ALLOW_SPILL"));
            assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(403);
            assertThat(revoked.body()).contains("RIGHTS_DECISION_REVOKED").doesNotContain("\"outputs\"");
            live.passed = true;
        }
    }

    private record ProjectBinding(String project, String revision, String timelineVersion) { }

    @Test
    void authorizedSpanishDubRendersThePinnedAnimatedFace() throws Exception {
        requireProtectedMuxTools();
        try (Live live = Live.start(true)) {
            var source = MediaDevJ16SourceFixture.animatedSource();
            String audio = live.upload("animated-narration.wav", "audio/wav", source.wav());
            String video = live.upload("animated-source.mp4", "video/mp4", source.mp4());
            String audioVersion = storedArtifact(POSTGRES, live.tenant, live.owner, audio).versionId();
            String videoVersion = storedArtifact(POSTGRES, live.tenant, live.owner, video).versionId();
            String audioRights = live.fixture.register(live.port, audio, audioVersion,
                    MediaDevJ16SourceFixture.ANIMATION_AUDIO_CATALOG);
            live.fixture.register(live.port, video, videoVersion, MediaDevJ16SourceFixture.ANIMATION_VIDEO_CATALOG);

            JsonNode stt = live.ownerPost("/dev/v1/speech/transcriptions", Map.of("requestId", "animated-stt-" + live.run,
                    "artifactId", audio, "artifactVersionId", audioVersion, "language", "en"), 201);
            assertSelectedWhisper(stt);
            // The animated v4 source retains the independently authored v2 speech.
            String english = normalize(stt.path("text").asString());
            assertThat(english).contains("bunny", "blender", "music").containsAnyOf("kenney", "kenny");
            JsonNode transcript = stt.path("transcript").path("artifact");
            JsonNode translated = live.ownerPost("/dev/v1/translations", translateBody("animated-tr-" + live.run,
                    transcript.path("artifactId").asString(), transcript.path("artifactVersionId").asString(), "en", "es"), 201);
            JsonNode translation = translated.path("translation").path("artifact");
            JsonNode dub = live.ownerPost("/dev/v1/dubs", dubBody("animated-dub-" + live.run,
                    translation.path("artifactId").asString(), translation.path("artifactVersionId").asString(), "ef_dora",
                    "ALLOW_SPILL"), 201);
            JsonNode timing = dub.path("outputs").path("timing").path("artifact");
            JsonNode dubbedAudio = dub.path("outputs").path("audio").path("artifact");
            assertThat(dub.path("timing").path("phoneticTiming").path("trackSha256").asString())
                    .isEqualTo(dubbedAudio.path("sha256").asString());

            JsonNode recognized = live.ownerPost("/dev/v1/speech/transcriptions", Map.of(
                    "requestId", "animated-stt-es-" + live.run, "artifactId", dubbedAudio.path("artifactId").asString(),
                    "artifactVersionId", dubbedAudio.path("artifactVersionId").asString(), "language", "es"), 201);
            assertSelectedWhisper(recognized);
            List<String> translatedText = new ArrayList<>();
            for (JsonNode segment : translated.path("segments")) translatedText.add(segment.path("text").asString());
            String spanish = normalize(String.join(" ", translatedText));
            assertThat(spanish).contains("bunny", "blender").containsAnyOf("kenney", "kenny")
                    .containsAnyOf("música", "musica");
            double translationWer = wer(String.join(" ", REFERENCE_ES), String.join(" ", translatedText));
            System.out.println("J16_ANIMATED_TRANSLATION_VS_REFERENCE_WER=" + translationWer
                    + " (independent reference; paraphrases can change WER)");
            double wer = wer(String.join(" ", translatedText), recognized.path("text").asString());
            System.out.println("J16_ANIMATED_DUB_WER=" + wer);
            assertThat(wer).isLessThanOrEqualTo(DUB_WER_MAX);

            Map<String, Object> request = Map.of("requestId", "animated-video-" + live.run,
                    "videoArtifactId", video, "videoArtifactVersionId", videoVersion,
                    "timingArtifactId", timing.path("artifactId").asString(),
                    "timingArtifactVersionId", timing.path("artifactVersionId").asString());
            HttpResponse<String> animationResponse = live.owner("POST", "/dev/v1/dubs/animate", request);
            assertThat(animationResponse.statusCode()).as("animation response %s; unmapped phoneme code points %s",
                    animationResponse.body(), MediaDevJ16PhonemeDiagnostics.unmappedCodePoints(dub.path("timing").path("phoneticTiming")))
                    .isEqualTo(201);
            JsonNode rendered = JSON.readTree(animationResponse.body());
            JsonNode output = rendered.path("video");
            JsonNode artifact = output.path("artifact");
            JsonNode lineage = output.path("lineage");
            assertThat(rendered.path("reviewStatus").asString()).isEqualTo("UNREVIEWED");
            assertThat(lineage.path("source").path("artifactVersionId").asString()).isEqualTo(videoVersion);
            assertThat(lineage.path("parent").path("artifactVersionId").asString()).isEqualTo(timing.path("artifactVersionId").asString());
            JsonNode animation = lineage.path("measurements").path("animation");
            assertThat(animation.path("authoredMouthPixelReadback").asString()).isEqualTo("MATCHED");
            assertThat(animation.path("audioReadback").asString()).isEqualTo("MATCHED");
            assertThat(animation.path("captionReadback").asString()).isEqualTo("MATCHED");
            assertThat(animation.path("visualSyncQualification").asString()).isEqualTo("NOT_ESTABLISHED");
            String id = artifact.path("artifactId").asString();
            byte[] bytes = s3Bytes(LOCALSTACK, live.bucket, storedArtifact(POSTGRES, live.tenant, live.owner, id));
            assertThat(sha256(bytes)).isEqualTo(artifact.path("sha256").asString());
            assertThat(stream(probe(bytes, "mp4"), "subtitle").path("codec_name").asString()).isEqualTo("mov_text");
            live.measureAnimatedActivity(bytes);
            // The v4 container has distinct source identities even though its decoded media matches v3.
            // Exercise the diagnostic against the actual authorized v4 dub without claiming visual qualification.
            byte[] dubBytes = s3Bytes(LOCALSTACK, live.bucket, storedArtifact(POSTGRES, live.tenant, live.owner,
                    dubbedAudio.path("artifactId").asString()));
            byte[] timingBytes = s3Bytes(LOCALSTACK, live.bucket, storedArtifact(POSTGRES, live.tenant, live.owner,
                    timing.path("artifactId").asString()));
            assertThat(sha256(dubBytes)).isEqualTo(dubbedAudio.path("sha256").asString());
            assertThat(sha256(timingBytes)).isEqualTo(timing.path("sha256").asString());
            Path sourceVideo = Files.write(live.work.resolve("animated-source.mp4"), source.mp4());
            live.measureReanimatedCandidate(new Source(source.wav(), source.mp4(), sourceVideo), bytes, dubBytes,
                    timingBytes, false);

            live.restart();
            assertThat(live.ownerGet("/dev/v1/dubs/animate/" + id, 200).path("video").path("lineage")).isEqualTo(lineage);
            assertThat(live.ownerPost("/dev/v1/dubs/animate", request, 200).path("video").path("artifact")
                    .path("artifactId").asString()).isEqualTo(id);
            live.fixture.revoke(live.port, audioRights);
            HttpResponse<String> revoked = live.owner("POST", "/dev/v1/dubs/animate", request);
            assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(403);
            assertThat(revoked.body()).contains("RIGHTS_DECISION_REVOKED");
            live.passed = true;
        }
    }

    private static ProjectBinding videoProject(Live live, String video, String version, String audio,
                                               String audioVersion, String name) throws Exception {
        JsonNode project = live.ownerPost("/dev/v1/projects", Map.of("selectedAuthorizedWorkspaceId", live.fixture.workspace,
                "title", "J16 " + name + " " + live.run, "requestId", "j16-project-" + name + "-" + live.run), 201);
        String id = project.path("project").path("projectId").asString();
        JsonNode timeline = live.ownerPost("/dev/v1/projects/" + id + "/timelines", Map.of("expectedHeadRevisionId",
                project.path("initialRevision").path("revisionId").asString(), "timelineId", "timeline-main",
                "requestId", "j16-timeline-" + name + "-" + live.run), 201).path("revision");
        String head = timeline.path("revisionId").asString();
        installAttachment(live, id, head, timeline.path("timelines").get(0).path("semanticVersionId").asString(),
                audio == null ? List.of(video) : List.of(video, audio));
        List<Map<String, Object>> edits = new ArrayList<>(List.of(
                Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                        "trackKind", "VIDEO", "order", 0),
                clip("clip-video", "video-main", video, version, 156, 156)));
        if (audio != null) {
            edits.add(Map.of("type", "addTrack", "trackId", "audio-main", "sceneId", "scene-main",
                    "trackKind", "AUDIO", "order", 1));
            edits.add(clip("clip-audio", "audio-main", audio, audioVersion, 156, 156));
        }
        JsonNode edited = live.ownerPost("/dev/v1/projects/" + id + "/timelines/timeline-main/edits", Map.of(
                "expectedHeadRevisionId", head, "requestId", "j16-edit-" + name + "-" + live.run,
                "edits", edits), 201).path("revision");
        return new ProjectBinding(id, edited.path("revisionId").asString(),
                edited.path("timelines").get(0).path("semanticVersionId").asString());
    }

    private static List<MediaDevJ16ProjectRenderFixture.Source> projectSources(Live live, List<String> ids) throws Exception {
        List<MediaDevJ16ProjectRenderFixture.Source> result = new ArrayList<>();
        for (String id : ids) {
            var stored = storedArtifact(POSTGRES, live.tenant, live.owner, id);
            result.add(new MediaDevJ16ProjectRenderFixture.Source(id, stored.versionId(), stored.sha256()));
        }
        return result;
    }

    private static void installAttachment(Live live, String project, String revision, String timelineVersion,
                                          List<String> ids) throws Exception {
        MediaDevJ16ProjectRenderFixture.installAttachment(POSTGRES,
                live.services.resolve("j16-project-policy.json"), live.environment, live.tenant, live.owner,
                live.fixture.workspace, project, revision, timelineVersion, projectSources(live, ids));
        live.restart();
    }

    @Test
    void translatedDubCandidateRendersWithExactProjectAuthorityAndSurvivesFaultSuite() throws Exception {
        requireProtectedMuxTools();
        try (Live live = Live.start(true)) {
            // ---- real input: Kokoro English narration over generated on-screen content, muxed to MP4 ----
            Source source = live.buildSource();
            String narrationId = live.upload("narration-en.wav", "audio/wav", source.wav);
            String narrationVersion = storedArtifact(POSTGRES, live.tenant, live.owner, narrationId).versionId();
            String videoId = live.upload("source-en.mp4", "video/mp4", source.mp4);
            String videoVersion = storedArtifact(POSTGRES, live.tenant, live.owner, videoId).versionId();
            System.out.println("J16_SOURCE mp4Bytes=" + source.mp4.length + " wavBytes=" + source.wav.length
                    + " narration=" + NARRATION);

            JsonNode capabilities = live.ownerGet("/dev/v1/translations/capabilities", 200);
            assertThat(capabilities.path("translation").path("admittedTargets").path("en")).extracting(JsonNode::asString)
                    .containsExactly("es");
            assertThat(capabilities.path("translation").path("ready").asBoolean()).isTrue();
            assertThat(capabilities.path("dubbing").path("ready").asBoolean()).isTrue();
            assertThat(capabilities.path("dubbing").path("voices").propertyNames()).contains("ef_dora", "em_alex", "em_santa");
            assertThat(capabilities.path("dubbing").path("voiceCloning").asString()).isEqualTo("NOT_SUPPORTED");
            assertThat(capabilities.path("dubbing").path("tempo").path("available").asBoolean()).isTrue();

            // ---- rights missing: an unattested source is refused with nothing registered ----
            Map<String, Object> sttBody = Map.of("requestId", "stt-" + live.run, "artifactId", narrationId,
                    "artifactVersionId", narrationVersion, "language", "en");
            HttpResponse<String> unattested = live.owner("POST", "/dev/v1/speech/transcriptions", sttBody);
            assertThat(unattested.statusCode()).as(unattested.body()).isEqualTo(403);
            assertThat(live.rows("LOCAL_STT_TRANSCRIPT")).as("an unattested source registered no transcript").isZero();

            // ---- Whisper English transcript of the exact narration version ----
            String attestationId = live.fixture.register(live.port, narrationId, narrationVersion, MediaDevJ16SourceFixture.AUDIO_CATALOG);
            live.fixture.register(live.port, videoId, videoVersion, MediaDevJ16SourceFixture.VIDEO_CATALOG);
            JsonNode stt = live.ownerPost("/dev/v1/speech/transcriptions", sttBody, 201);
            assertSelectedWhisper(stt);
            String transcriptId = stt.path("transcript").path("artifact").path("artifactId").asString();
            String transcriptVersion = stt.path("transcript").path("artifact").path("artifactVersionId").asString();
            String englishText = normalize(stt.path("text").asString());
            System.out.println("J16_WHISPER_EN text=\"" + stt.path("text").asString() + "\" cues=" + stt.path("cueCount").asInt());
            assertThat(englishText).contains("bunny").contains("blender").contains("music").containsAnyOf("kenney", "kenny");

            // ---- unadmitted target language: typed denial, no model run, nothing registered ----
            int translationRows = live.rows("translationSchema");
            for (String language : List.of("de", "fr", "ne")) {
                HttpResponse<String> denied = live.owner("POST", "/dev/v1/translations", translateBody(
                        "tr-" + language + "-" + live.run, transcriptId, transcriptVersion, "en", language));
                assertThat(denied.statusCode()).as(denied.body()).isEqualTo(422);
                assertThat(denied.body()).contains("LANGUAGE_NOT_ADMITTED").contains("\"admittedTargets\":[\"es\"]");
            }
            assertThat(live.rows("translationSchema")).isEqualTo(translationRows);

            // ---- real Qwen English-to-Spanish translation, segment by segment ----
            long started = System.nanoTime();
            JsonNode translation = live.ownerPost("/dev/v1/translations", translateBody("tr-" + live.run, transcriptId,
                    transcriptVersion, "en", "es"), 201);
            long translationMillis = (System.nanoTime() - started) / 1_000_000;
            String translationId = translation.path("translationId").asString();
            String translationVersion = translation.path("translation").path("artifact").path("artifactVersionId").asString();
            JsonNode sttCues = live.ownerGet("/dev/v1/speech/outputs/" + transcriptId, 200);
            List<String> machineText = new ArrayList<>();
            for (JsonNode segment : translation.path("segments")) machineText.add(segment.path("text").asString());
            System.out.println("J16_TRANSLATION_ES millis=" + translationMillis + " segments=" + translation.path("segments"));
            assertThat(translation.path("segments").size()).isGreaterThanOrEqualTo(1);
            assertThat(translation.path("targetLanguage").asString()).isEqualTo("es");
            JsonNode translationLineage = translation.path("translation").path("lineage");
            assertThat(translationLineage.path("kind").asString()).isEqualTo("LOCAL_TRANSLATED_TRANSCRIPT");
            assertThat(translationLineage.path("sourceTranscript").path("artifactId").asString()).isEqualTo(transcriptId);
            assertThat(translationLineage.path("sourceTranscript").path("artifactVersionId").asString()).isEqualTo(transcriptVersion);
            assertThat(translationLineage.path("source").path("artifactId").asString()).isEqualTo(narrationId);
            assertThat(translationLineage.path("model").path("modelId").asString()).isEqualTo("Qwen/Qwen2.5-VL-7B-Instruct");
            assertThat(translationLineage.path("model").path("mode").asString()).isEqualTo("TEXT_ONLY");
            assertThat(translationLineage.path("rightsDecision").asString()).contains(attestationId);
            // Segment ids and times are exactly the transcript's (read back independently from the stored transcript).
            JsonNode storedTranscript = JSON.readTree(s3Bytes(LOCALSTACK, live.bucket, storedArtifact(POSTGRES, live.tenant,
                    live.owner, transcriptId)));
            assertThat(translation.path("segments").size()).isEqualTo(storedTranscript.path("segments").size());
            for (int i = 0; i < translation.path("segments").size(); i++) {
                JsonNode out = translation.path("segments").get(i);
                JsonNode in = storedTranscript.path("segments").get(i);
                assertThat(out.path("segmentId").asString()).isEqualTo(String.format("seg-%04d", i + 1));
                assertThat(out.path("startMillis").asLong()).isEqualTo(in.path("startMillis").asLong());
                assertThat(out.path("endMillis").asLong()).isEqualTo(in.path("endMillis").asLong());
                assertThat(out.path("sourceText").asString()).isEqualTo(in.path("text").asString().strip());
                assertThat(out.path("text").asString()).isNotBlank().isNotEqualTo(out.path("sourceText").asString());
            }
            String spanish = normalize(String.join(" ", machineText));
            assertThat(spanish).as("the translation is Spanish").containsAnyOf(" de ", " la ", " el ", " los ", " a ", " por ", " para ");
            double translationWer = wer(String.join(" ", REFERENCE_ES), String.join(" ", machineText));
            System.out.println("J16_TRANSLATION_VS_REFERENCE_WER=" + translationWer
                    + " (independent reference; paraphrases can change WER)");
            // Verify independently specified proper names and source facts without requiring one phrasing.
            assertThat(spanish).contains("bunny", "blender").containsAnyOf("kenney", "kenny")
                    .containsAnyOf("música", "musica");
            assertThat(sttCues.path("artifact").path("artifactId").asString()).isEqualTo(transcriptId);

            // Idempotent: the same request replays and runs no model.
            JsonNode replayed = live.ownerPost("/dev/v1/translations", translateBody("tr-" + live.run, transcriptId,
                    transcriptVersion, "en", "es"), 200);
            assertThat(replayed.path("replayed").asBoolean()).isTrue();
            assertThat(replayed.path("translationId").asString()).isEqualTo(translationId);
            assertThat(live.rows("translationSchema")).isEqualTo(translationRows + 1);

            // ---- a scripted revision as a NEW version (editable before dubbing) ----
            List<String> sourceSegments = new ArrayList<>();
            for (JsonNode segment : translation.path("segments")) sourceSegments.add(segment.path("sourceText").asString());
            // The pinned stock narration names Kenney. Correct its ASR spelling only for the authored revision.
            // The stored transcript and the independently scored Spanish reference remain unchanged.
            List<String> referenceRevision = MediaDevJ16TranslationReference.revisionWithAuthoredSpelling(sourceSegments, machineText);
            List<Map<String, Object>> revision = new ArrayList<>();
            for (int i = 0; i < translation.path("segments").size(); i++) {
                revision.add(Map.of("segmentId", translation.path("segments").get(i).path("segmentId").asString(),
                        "text", referenceRevision.get(i)));
            }
            JsonNode revised = live.ownerPost("/dev/v1/translations/revisions", Map.of("requestId", "rev-" + live.run,
                    "baseArtifactId", translationId, "baseArtifactVersionId", translationVersion, "segments", revision), 201);
            String revisedId = revised.path("translationId").asString();
            String revisedVersion = revised.path("translation").path("artifact").path("artifactVersionId").asString();
            assertThat(revisedId).isNotEqualTo(translationId);
            assertThat(revised.path("translation").path("lineage").path("parent").path("artifactVersionId").asString())
                    .isEqualTo(translationVersion);
            assertThat(live.ownerGet("/dev/v1/translations/" + translationId, 200).path("segments"))
                    .as("the machine version is unchanged").isEqualTo(translation.path("segments"));
            List<String> finalText = new ArrayList<>();
            for (JsonNode segment : revised.path("segments")) finalText.add(segment.path("text").asString());

            // ---- overflow: a translation far too long for its window is a typed refusal, nothing truncated ----
            String longText = "Bienvenidos a todos ustedes a esta presentación extraordinariamente larga del informe "
                    + "trimestral de resultados financieros de nuestra empresa, que no cabe en la ventana original.";
            List<Map<String, Object>> overflowing = new ArrayList<>(revision);
            overflowing.set(0, Map.of("segmentId", "seg-0001", "text", longText));
            JsonNode overflowRevision = live.ownerPost("/dev/v1/translations/revisions", Map.of("requestId", "rev-long-" + live.run,
                    "baseArtifactId", translationId, "baseArtifactVersionId", translationVersion, "segments", overflowing), 201);
            int dubRows = live.rows("dubSchema");
            HttpResponse<String> overflow = live.owner("POST", "/dev/v1/dubs", dubBody("dub-over-" + live.run,
                    overflowRevision.path("translationId").asString(),
                    overflowRevision.path("translation").path("artifact").path("artifactVersionId").asString(), null, null));
            assertThat(overflow.statusCode()).as(overflow.body()).isEqualTo(422);
            JsonNode overflowDetails = JSON.readTree(overflow.body()).path("error").path("details");
            assertThat(JSON.readTree(overflow.body()).path("error").path("code").asString()).isEqualTo("DUB_TIMING_OVERFLOW");
            assertThat(overflowDetails.path("overflowSegments").get(0).path("segmentId").asString()).isEqualTo("seg-0001");
            assertThat(overflowDetails.path("overflowSegments").get(0).path("requiredTempoFactor").asDouble()).isGreaterThan(1.25);
            assertThat(overflowDetails.path("segments").size()).isEqualTo(revision.size());
            assertThat(live.rows("dubSchema")).as("a refused dub registers nothing").isEqualTo(dubRows);
            HttpResponse<String> spill = live.owner("POST", "/dev/v1/dubs", dubBody("dub-spill-" + live.run,
                    overflowRevision.path("translationId").asString(),
                    overflowRevision.path("translation").path("artifact").path("artifactVersionId").asString(), null, "ALLOW_SPILL"));
            // This fixture has one segment, so the explicit spill policy can keep the full audio.
            assertThat(spill.statusCode()).as(spill.body()).isEqualTo(201);
            JsonNode spilledTiming = JSON.readTree(spill.body()).path("timing");
            JsonNode spilledSegment = spilledTiming.path("segments").get(0);
            assertThat(spilledTiming.path("overflowPolicy").asString()).isEqualTo("ALLOW_SPILL");
            assertThat(spilledSegment.path("fit").asString()).isEqualTo("OVERFLOW");
            assertThat(spilledSegment.path("overflowMillis").asLong()).isPositive();
            assertThat(spilledSegment.path("placedEndMillis").asLong())
                    .isEqualTo(spilledSegment.path("placedStartMillis").asLong()
                            + spilledSegment.path("dubDurationMillis").asLong());
            dubRows += 3;
            assertThat(live.rows("dubSchema")).as("the untruncated spill registers audio, captions and timing")
                    .isEqualTo(dubRows);

            // ---- voice clone reference: refused, nothing registered ----
            HttpResponse<String> clone = live.owner("POST", "/dev/v1/dubs", Map.of("requestId", "dub-clone-" + live.run,
                    "translatedArtifactId", revisedId, "translatedArtifactVersionId", revisedVersion, "voiceReference",
                    Map.of("artifactId", narrationId, "artifactVersionId", narrationVersion)));
            assertThat(clone.statusCode()).as(clone.body()).isIn(403, 422);
            assertThat(clone.body()).containsAnyOf("RIGHTS_DECISION_", "RIGHTS_AUTHORITY_UNAVAILABLE", "VOICE_CLONING_NOT_SUPPORTED");
            assertThat(live.rows("dubSchema")).isEqualTo(dubRows);

            // ---- the Spanish dub: real Kokoro es stock voice, fitted to the source windows ----
            started = System.nanoTime();
            JsonNode dub = live.ownerPost("/dev/v1/dubs", Map.of("requestId", "dub-" + live.run, "translatedArtifactId", revisedId,
                    "translatedArtifactVersionId", revisedVersion, "overflowPolicy", "ALLOW_SPILL"), 201);
            long dubMillis = (System.nanoTime() - started) / 1_000_000;
            String dubId = dub.path("dubId").asString();
            JsonNode timing = dub.path("timing");
            System.out.println("J16_DUB_TIMING millis=" + dubMillis + " " + timing);
            assertThat(timing.path("voice").asString()).isEqualTo("ef_dora");
            assertThat(timing.path("lipTiming").path("status").asString()).isEqualTo("PCM_ACTIVITY_ONLY");
            assertThat(timing.path("lipTiming").path("ticksPerSecond").asInt()).isEqualTo(24_000);
            assertThat(timing.path("lipTiming").path("regions").size()).isPositive();
            assertThat(timing.path("segments").size()).isEqualTo(revision.size());
            String audioId = dub.path("outputs").path("audio").path("artifact").path("artifactId").asString();
            String audioVersion = dub.path("outputs").path("audio").path("artifact").path("artifactVersionId").asString();
            String captionsId = dub.path("outputs").path("captions").path("artifact").path("artifactId").asString();
            String captionsVersion = dub.path("outputs").path("captions").path("artifact").path("artifactVersionId").asString();
            JsonNode audioLineage = dub.path("outputs").path("audio").path("lineage");
            assertThat(audioLineage.path("voice").asString()).isEqualTo("ef_dora");
            assertThat(audioLineage.path("voiceCloning").asString()).isEqualTo("NOT_SUPPORTED");
            assertThat(audioLineage.path("translatedTranscript").path("artifactVersionId").asString()).isEqualTo(revisedVersion);
            assertThat(audioLineage.path("source").path("artifactId").asString()).isEqualTo(narrationId);
            assertThat(audioLineage.path("model").path("modelId").asString()).isEqualTo("hexgrad/Kokoro-82M");
            assertThat(audioLineage.path("rightsDecision").asString()).contains(attestationId);

            // Independent measurement of the registered track: ffprobe duration, decoded onsets and silent gaps.
            byte[] dubWav = s3Bytes(LOCALSTACK, live.bucket, storedArtifact(POSTGRES, live.tenant, live.owner, audioId));
            assertThat(sha256(dubWav)).isEqualTo(dub.path("outputs").path("audio").path("artifact").path("sha256").asString());
            JsonNode wavProbe = probe(dubWav, "wav");
            double wavSeconds = Double.parseDouble(stream(wavProbe, "audio").path("duration").asString("0"));
            assertThat(stream(wavProbe, "audio").path("sample_rate").asString()).isEqualTo("24000");
            assertThat(wavSeconds * 1000).isBetween(timing.path("totals").path("trackDurationMillis").asDouble() - 20,
                    timing.path("totals").path("trackDurationMillis").asDouble() + 20);
            short[] pcm = pcm24k(dubWav);
            long previousActivityEnd = 0;
            for (JsonNode region : timing.path("lipTiming").path("regions")) {
                long start = region.path("startTick").asLong(-1);
                long end = region.path("endTickExclusive").asLong(-1);
                assertThat(start).isGreaterThanOrEqualTo(previousActivityEnd);
                assertThat(end).isGreaterThan(start).isLessThanOrEqualTo(pcm.length);
                assertThat(region.path("segmentId").asString()).isNotBlank();
                previousActivityEnd = end;
            }
            long worstOnsetMillis = 0;
            for (int i = 0; i < timing.path("segments").size(); i++) {
                JsonNode segment = timing.path("segments").get(i);
                long start = segment.path("sourceStartMillis").asLong();
                long placedEnd = segment.path("placedEndMillis").asLong();
                assertThat(segment.path("placedStartMillis").asLong()).isEqualTo(start);
                assertThat(segment.path("tempoFactor").asDouble()).isBetween(1.0, 1.25);
                assertThat(segment.path("dubDurationMillis").asLong()).isGreaterThan(0)
                        .isEqualTo(placedEnd - start);
                if (segment.path("overflow").asBoolean()) {
                    assertThat(segment.path("overflowMillis").asLong()).isEqualTo(segment.path("dubDurationMillis").asLong()
                            - segment.path("windowMillis").asLong());
                } else {
                    assertThat(segment.path("dubDurationMillis").asLong()).isLessThanOrEqualTo(segment.path("windowMillis").asLong());
                }
                long onset = firstAbove(pcm, Math.max(0, start - 100), 300);
                System.out.println("J16_ONSET segment=" + segment.path("segmentId").asString() + " sourceStartMs=" + start
                        + " onsetMs=" + onset + " fit=" + segment.path("fit").asString() + " tempo="
                        + segment.path("tempoFactor").asDouble() + " natural=" + segment.path("naturalDurationMillis").asLong()
                        + " dub=" + segment.path("dubDurationMillis").asLong() + " window=" + segment.path("windowMillis").asLong());
                assertThat(onset).as("speech starts at its source window start (+ the voice's own lead-in)")
                        .isBetween(start, start + 500);
                worstOnsetMillis = Math.max(worstOnsetMillis, onset - start);
                long next = i + 1 < timing.path("segments").size()
                        ? timing.path("segments").get(i + 1).path("sourceStartMillis").asLong() : pcm.length * 1000L / 24_000;
                assertThat(firstAbove(pcm, placedEnd + 20, 1)).as("exact silence between a segment and the next one")
                        .isGreaterThanOrEqualTo(next);
            }
            System.out.println("J16_ALIGNMENT worstOnsetAfterSourceStartMs=" + worstOnsetMillis);

            // ---- Whisper Spanish on the dub: it speaks the translation (WER) ----
            JsonNode dubStt = live.ownerPost("/dev/v1/speech/transcriptions", Map.of("requestId", "stt-es-" + live.run,
                    "artifactId", audioId, "artifactVersionId", audioVersion, "language", "es"), 201);
            assertSelectedWhisper(dubStt);
            String recognized = dubStt.path("text").asString();
            double dubWer = wer(String.join(" ", finalText), recognized);
            double dubCer = cer(String.join(" ", finalText), recognized);
            System.out.println("J16_DUB_WHISPER_ES text=\"" + recognized + "\" reference=\"" + String.join(" ", finalText)
                    + "\" WER=" + dubWer + " CER=" + dubCer);
            assertThat(dubWer).as("Whisper es recognizes the dubbed speech as the translation").isLessThanOrEqualTo(DUB_WER_MAX);

            // ---- mux the real dub onto the exact source video and independently read the registered result ----
            String timingId = dub.path("outputs").path("timing").path("artifact").path("artifactId").asString();
            String timingVersion = dub.path("outputs").path("timing").path("artifact").path("artifactVersionId").asString();
            Map<String, Object> muxRequest = Map.of("requestId", "mux-" + live.run,
                    "videoArtifactId", videoId, "videoArtifactVersionId", videoVersion,
                    "timingArtifactId", timingId, "timingArtifactVersionId", timingVersion);
            JsonNode mux = live.ownerPost("/dev/v1/dubs/mux", muxRequest, 201);
            assertThat(mux.path("reviewStatus").asString()).isEqualTo("UNREVIEWED");
            JsonNode muxArtifact = mux.path("video").path("artifact");
            String muxId = muxArtifact.path("artifactId").asString();
            byte[] muxBytes = s3Bytes(LOCALSTACK, live.bucket, storedArtifact(POSTGRES, live.tenant, live.owner, muxId));
            assertThat(sha256(muxBytes)).isEqualTo(muxArtifact.path("sha256").asString());
            live.measureVisualActivity(source, muxBytes);
            var timingArtifact = storedArtifact(POSTGRES, live.tenant, live.owner, timingId);
            byte[] timingBytes = s3Bytes(LOCALSTACK, live.bucket, timingArtifact);
            assertThat(sha256(timingBytes)).isEqualTo(timingArtifact.sha256());
            assertThat(JSON.readTree(timingBytes)).isEqualTo(timing);
            live.measureReanimatedCandidate(source, muxBytes, dubWav, timingBytes);
            JsonNode muxLineage = mux.path("video").path("lineage");
            assertThat(muxLineage.path("source").path("artifactId").asString()).isEqualTo(videoId);
            assertThat(muxLineage.path("parent").path("artifactVersionId").asString()).isEqualTo(timingVersion);
            assertThat(muxLineage.path("measurements").path("audioReadback").asString()).isEqualTo("MATCHED");
            assertThat(muxLineage.path("measurements").path("captionReadback").asString()).isEqualTo("MATCHED");
            JsonNode muxProbe = probe(muxBytes, "mp4");
            assertThat(stream(muxProbe, "audio").path("codec_name").asString()).isEqualTo("alac");
            assertThat(stream(muxProbe, "subtitle").path("codec_name").asString()).isEqualTo("mov_text");
            assertThat(live.subtitleText(muxBytes)).contains(finalText.getFirst());
            assertThat(live.ownerPost("/dev/v1/dubs/mux", muxRequest, 200).path("video").path("artifact")
                    .path("artifactId").asString()).isEqualTo(muxId);

            // ---- bind the licensed video, derived dub and captions to an exact project revision ----
            long ticks = Math.max(1, (long) Math.floor(wavSeconds * 24));
            String workspaceId = live.ownerGet("/dev/v1/context", 200).path("selectedAuthorizedWorkspaceId").asString();
            JsonNode project = live.ownerPost("/dev/v1/projects", Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                    "title", "J-16 dubbed video " + live.run, "requestId", "j16-project-" + live.run), 201);
            String projectId = project.path("project").path("projectId").asString();
            JsonNode timeline = live.ownerPost("/dev/v1/projects/" + projectId + "/timelines", Map.of("expectedHeadRevisionId",
                    project.path("initialRevision").path("revisionId").asString(), "timelineId", "timeline-main",
                    "requestId", "j16-timeline-create-" + live.run), 201).path("revision");
            String head = timeline.path("revisionId").asString();
            installAttachment(live, projectId, head, timeline.path("timelines").get(0).path("semanticVersionId").asString(),
                    List.of(videoId, audioId, captionsId));
            JsonNode edited = live.ownerPost("/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits", Map.of(
                    "expectedHeadRevisionId", head, "requestId", "j16-timeline-edit-" + live.run + "-" + head,
                    "edits", List.of(
                            Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                            Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main", "trackKind", "VIDEO", "order", 0),
                            clip("clip-video", "video-main", videoId, videoVersion, ticks, ticks),
                            Map.of("type", "addTrack", "trackId", "audio-dub", "sceneId", "scene-main", "trackKind", "AUDIO", "order", 1),
                            clip("clip-dub", "audio-dub", audioId, audioVersion, ticks, ticks),
                            Map.of("type", "addTrack", "trackId", "caption-es", "sceneId", "scene-main", "trackKind", "CAPTION", "order", 2),
                            clip("clip-captions", "caption-es", captionsId, captionsVersion, ticks, ticks))), 201);
            String revisionId = edited.path("revision").path("revisionId").asString();
            String timelineVersion = edited.path("revision").path("timelines").get(0).path("semanticVersionId").asString();
            int renderRowsBefore = live.rows("renderSchema");
            String renderPath = "/dev/v1/projects/" + projectId + "/renders";
            Map<String, Object> renderRequest = Map.of("requestId", "j16-render-" + live.run, "revisionId", revisionId,
                    "timelineId", "timeline-main", "width", 320, "height", 180,
                    "framesPerSecond", 10, "format", "mp4");
            HttpResponse<String> renderBlocked = live.owner("POST", renderPath, renderRequest);
            assertThat(renderBlocked.statusCode()).as(renderBlocked.body()).isEqualTo(403);
            assertThat(renderBlocked.body()).contains("SOURCE_USE_NOT_AUTHORIZED", "DENIED");
            assertThat(live.rows("renderSchema")).as("blocked project render registered no output")
                    .isEqualTo(renderRowsBefore);
            List<MediaDevJ16ProjectRenderFixture.Source> renderSources = new ArrayList<>();
            for (String id : List.of(videoId, audioId, captionsId)) {
                var stored = storedArtifact(POSTGRES, live.tenant, live.owner, id);
                renderSources.add(new MediaDevJ16ProjectRenderFixture.Source(id, stored.versionId(), stored.sha256()));
            }
            MediaDevJ16ProjectRenderFixture.install(POSTGRES, live.services.resolve("j16-project-policy.json"),
                    live.environment, live.tenant, live.owner, workspaceId, projectId, revisionId, timelineVersion, renderSources);
            live.restart();
            JsonNode rendered = live.ownerPost(renderPath, renderRequest, 201);
            String renderId = rendered.path("renderId").asString();
            String renderSha = rendered.path("artifact").path("sha256").asString();
            assertThat(rendered.path("artifact").path("contentType").asString()).isEqualTo("video/mp4");
            assertThat(rendered.path("lineage").path("revisionId").asString()).isEqualTo(revisionId);
            assertThat(rendered.path("lineage").path("sources").size()).isEqualTo(3);
            byte[] renderBytes = s3Bytes(LOCALSTACK, live.bucket, storedArtifact(POSTGRES, live.tenant, live.owner, renderId));
            assertThat(sha256(renderBytes)).isEqualTo(renderSha);
            JsonNode renderProbe = probe(renderBytes, "mp4");
            assertThat(stream(renderProbe, "video").path("codec_name").asString()).isEqualTo("h264");
            assertThat(stream(renderProbe, "audio").path("codec_name").asString()).isEqualTo("aac");
            assertThat(stream(renderProbe, "subtitle").path("codec_name").asString()).isEqualTo("mov_text");
            assertThat(live.subtitleText(renderBytes)).contains(finalText.getFirst());
            assertThat(live.rows("renderSchema")).isEqualTo(renderRowsBefore + 1);

            // ---- idempotent dub: the same request replays and runs no model ----
            int dubRowsAfter = live.rows("dubSchema");
            assertThat(dubRowsAfter).isEqualTo(dubRows + 3);
            JsonNode dubReplay = live.ownerPost("/dev/v1/dubs", Map.of("requestId", "dub-" + live.run, "translatedArtifactId", revisedId,
                    "translatedArtifactVersionId", revisedVersion, "overflowPolicy", "ALLOW_SPILL"), 200);
            assertThat(dubReplay.path("replayed").asBoolean()).isTrue();
            assertThat(dubReplay.path("dubId").asString()).isEqualTo(dubId);
            assertThat(live.rows("dubSchema")).isEqualTo(dubRowsAfter);

            // ---- the sidecar killed: UNKNOWN, nothing registered; the retry registers exactly once ----
            live.killSidecar();
            int beforeSidecar = live.rows("translationSchema");
            Map<String, Object> killedTranslation = translateBody("tr-sidecar-" + live.run, transcriptId, transcriptVersion, "en", "es");
            HttpResponse<String> unknownTranslation = live.owner("POST", "/dev/v1/translations", killedTranslation);
            assertThat(unknownTranslation.statusCode()).as(unknownTranslation.body()).isEqualTo(503);
            assertThat(unknownTranslation.body()).contains("TRANSLATION_OUTCOME_UNKNOWN").contains("\"retrySafe\":true")
                    .doesNotContain("\"segments\"");
            assertThat(live.rows("translationSchema")).as("UNKNOWN registered nothing").isEqualTo(beforeSidecar);
            live.startSidecar();
            if ("fp32".equals(System.getenv("MEDIA_DEV_QWEN_CPU_PROFILE"))) {
                MediaDevJ16SidecarWarmup.qwen(live.sidecarPort, live.sidecarToken);
            }
            JsonNode retriedTranslation = live.ownerPost("/dev/v1/translations", killedTranslation, 201);
            assertThat(live.rows("translationSchema")).as("exactly one registration on retry").isEqualTo(beforeSidecar + 1);
            assertThat(live.ownerPost("/dev/v1/translations", killedTranslation, 200).path("translationId").asString())
                    .isEqualTo(retriedTranslation.path("translationId").asString());
            assertThat(live.rows("translationSchema")).isEqualTo(beforeSidecar + 1);

            // ---- the Kokoro worker killed mid-dub: UNKNOWN, nothing registered; the retry registers exactly once ----
            verifyWorkerLoss(live, revisedId, revisedVersion);

            // ---- restart readback: everything reads back and the replays still run no model ----
            live.restart();
            JsonNode reopenedRender = live.ownerGet(renderPath + "/" + renderId, 200);
            assertThat(reopenedRender.path("artifact").path("sha256").asString()).isEqualTo(renderSha);
            assertThat(reopenedRender.path("lineage")).isEqualTo(rendered.path("lineage"));
            assertThat(live.ownerPost(renderPath, renderRequest, 200).path("renderId").asString()).isEqualTo(renderId);
            assertThat(live.rows("renderSchema")).isEqualTo(renderRowsBefore + 1);
            JsonNode reread = live.ownerGet("/dev/v1/dubs/" + dubId, 200);
            assertThat(reread.path("timing")).isEqualTo(timing);
            HttpClient contentClient = HttpClient.newHttpClient();
            for (String role : List.of("audio", "captions", "timing")) {
                JsonNode ref = reread.path("outputs").path(role).path("artifact");
                assertThat(ref).isEqualTo(dub.path("outputs").path(role).path("artifact"));
                String outputId = ref.path("artifactId").asString();
                String outputVersion = ref.path("artifactVersionId").asString();
                String digest = ref.path("sha256").asString();
                HttpRequest exact = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.port
                                + "/dev/v1/artifacts/" + outputId + "/content?versionId=" + outputVersion))
                        .header("Authorization", "Bearer " + live.ownerToken())
                        .header("X-Tenant-Id", live.tenant)
                        .header("If-Match", "sha256:" + digest)
                        .timeout(Duration.ofSeconds(20))
                        .GET().build();
                HttpResponse<byte[]> download = contentClient.send(exact, HttpResponse.BodyHandlers.ofByteArray());
                assertThat(download.statusCode()).as("exact download for %s", role).isEqualTo(200);
                assertThat(sha256(download.body())).isEqualTo(digest);
                assertThat(download.body()).isEqualTo(s3Bytes(LOCALSTACK, live.bucket,
                        storedArtifact(POSTGRES, live.tenant, live.owner, outputId)));
                if (role.equals("audio")) assertThat(download.body()).isEqualTo(dubWav);
                if (role.equals("timing")) assertThat(JSON.readTree(download.body())).isEqualTo(timing);
            }
            assertThat(live.ownerGet("/dev/v1/translations/" + revisedId, 200).path("segments")).isEqualTo(revised.path("segments"));
            int afterRestart = live.rows("dubSchema");
            JsonNode replayAfterRestart = live.ownerPost("/dev/v1/dubs", Map.of("requestId", "dub-" + live.run, "translatedArtifactId", revisedId,
                    "translatedArtifactVersionId", revisedVersion, "overflowPolicy", "ALLOW_SPILL"), 200);
            assertThat(replayAfterRestart.path("replayed").asBoolean()).isTrue();
            assertThat(replayAfterRestart.path("dubId").asString()).isEqualTo(dubId);
            assertThat(live.rows("dubSchema")).isEqualTo(afterRestart);
            assertThat(live.send(live.fixture.registrarToken(), "GET", "/dev/v1/dubs/" + dubId, null).statusCode()).isIn(403, 404);
            assertThat(live.send(live.fixture.registrarToken(), "GET", "/dev/v1/translations/" + revisedId, null).statusCode()).isIn(403, 404);
            assertThat(live.get(live.ownerToken(), "/api/v1/artifacts/" + audioId, 200).path("artifactId").asString()).isEqualTo(audioId);

            // ---- rights revoked at the original source: translation and dub are refused, replays included ----
            live.fixture.revoke(live.port, attestationId);
            int translationsBeforeRevoke = live.rows("translationSchema");
            int dubsBeforeRevoke = live.rows("dubSchema");
            for (int attempt = 0; attempt < 2; attempt++) {
                if (attempt == 1) live.restart();
                HttpResponse<String> revokedTranslation = live.owner("POST", "/dev/v1/translations", translateBody(
                        "tr-after-revoke-" + attempt + "-" + live.run, transcriptId, transcriptVersion, "en", "es"));
                assertThat(revokedTranslation.statusCode()).as(revokedTranslation.body()).isEqualTo(403);
                JsonNode refusal = JSON.readTree(revokedTranslation.body()).path("error");
                assertThat(refusal.path("code").asString()).isEqualTo("RIGHTS_DECISION_REVOKED");
                assertThat(refusal.path("details").path("scope").asString()).isEqualTo("PROCESSING");
                JsonNode subject = refusal.path("details").path("subject");
                String subjectId = subject.path("artifactId").asString();
                String subjectVersion = subject.path("artifactVersionId").asString();
                String role = subject.path("subject").asString();
                // A derived license can report its revoked parent at the transcript itself. The resolver
                // can also reach the original source when the transcript has no separate statement.
                assertThat(("input".equals(role) && transcriptId.equals(subjectId) && transcriptVersion.equals(subjectVersion))
                        || ("source".equals(role) && narrationId.equals(subjectId) && narrationVersion.equals(subjectVersion)))
                        .as("refusal identifies an exact member of the verified source chain").isTrue();
                assertThat(refusal.has("outputs")).isFalse();
                HttpResponse<String> revokedReplay = live.owner("POST", "/dev/v1/dubs", Map.of("requestId", "dub-" + live.run,
                        "translatedArtifactId", revisedId, "translatedArtifactVersionId", revisedVersion,
                        "overflowPolicy", "ALLOW_SPILL"));
                assertThat(revokedReplay.statusCode()).as(revokedReplay.body()).isEqualTo(403);
                assertThat(revokedReplay.body()).contains("RIGHTS_DECISION_REVOKED").doesNotContain("\"outputs\"");
                HttpResponse<String> revokedNewDub = live.owner("POST", "/dev/v1/dubs", dubBody("dub-after-revoke-" + attempt + "-" + live.run,
                        revisedId, revisedVersion, null, "ALLOW_SPILL"));
                assertThat(revokedNewDub.statusCode()).as(revokedNewDub.body()).isEqualTo(403);
                HttpResponse<String> revokedRender = live.owner("POST", renderPath, renderRequest);
                assertThat(revokedRender.statusCode()).as(revokedRender.body()).isEqualTo(403);
                assertThat(revokedRender.body()).containsAnyOf("SOURCE_USE_REVOKED", "SOURCE_USE_NOT_AUTHORIZED")
                        .doesNotContain("\"artifact\"");
            }
            assertThat(live.rows("translationSchema")).isEqualTo(translationsBeforeRevoke);
            assertThat(live.rows("dubSchema")).isEqualTo(dubsBeforeRevoke);
            live.passed = true;
        }
    }

    private static JsonNode verifyWorkerLoss(Live live, String translatedId, String version) throws Exception {
        int beforeWorker = live.rows("dubSchema");
        Map<String, Object> workerDub = dubBody("dub-worker-" + live.run, translatedId, version, null, "ALLOW_SPILL");
        boolean oci = MediaDevJ16OciFixture.enabled();
        String script = Path.of(live.environment.get("MEDIA_KOKORO_SCRIPT")).resolveSibling("kokoro_worker.py").toString();
        MediaDevJ16WorkerFault.ContainerWorker containerWorker = oci
                ? MediaDevJ16WorkerFault.ContainerWorker.find(live.containerName(), script) : null;
        List<ProcessHandle> workers = oci ? List.of() : live.workers();
        if (oci ? containerWorker == null : workers.isEmpty()) {
            // A launcher restart stops the lazy shared Kokoro worker. Warm it through the
            // authenticated speech route before holding it for the real dub dispatch.
            JsonNode warmup = live.ownerPost("/dev/v1/speech/syntheses", Map.of(
                    "requestId", "j16-worker-warmup-" + live.run,
                    "text", "The worker is ready.", "voice", "af_heart"), 201);
            assertThat(warmup.path("artifact").path("artifactId").asString()).isNotBlank();
            assertThat(live.rows("dubSchema")).isEqualTo(beforeWorker);
            if (oci) containerWorker = MediaDevJ16WorkerFault.ContainerWorker.find(live.containerName(), script);
            else workers = live.workers();
        }
        if (oci) assertThat(containerWorker).as("the exact container Kokoro worker").isNotNull();
        else assertThat(workers).as("the exact previously used Kokoro worker").hasSize(1);
        ProcessHandle worker = oci ? null : workers.getFirst();
        HttpResponse<String> unknownDub;
        boolean killed = false;
        if (oci) containerWorker.signal("STOP");
        else MediaDevJ16WorkerFault.signal(worker, "STOP");
        try {
            if (oci) containerWorker.awaitStopped();
            else MediaDevJ16WorkerFault.awaitStopped(worker);
            CompletableFuture<HttpResponse<String>> inFlight = CompletableFuture.supplyAsync(() -> {
                try { return live.owner("POST", "/dev/v1/dubs", workerDub); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            }, command -> Thread.ofVirtual().start(command));
            if (oci) containerWorker.awaitQueued(inFlight, Duration.ofSeconds(30));
            else MediaDevJ16WorkerFault.awaitQueuedRequest(worker, inFlight, Duration.ofSeconds(30));
            assertThat(live.requestInProgress("dub-worker-" + live.run)).as("durable dub claim before worker loss")
                    .isTrue();
            if (oci) { containerWorker.signal("KILL"); killed = true; }
            else killed = worker.destroyForcibly();
            assertThat(killed).as("the held worker was killed after dispatch").isTrue();
            unknownDub = inFlight.get(150, TimeUnit.SECONDS);
        } finally {
            if (!killed) {
                if (oci) containerWorker.signal("CONT");
                else if (worker.isAlive()) MediaDevJ16WorkerFault.signal(worker, "CONT");
            }
        }
        assertThat(unknownDub.statusCode()).as(unknownDub.body()).isEqualTo(503);
        assertThat(unknownDub.body()).contains("DUB_OUTCOME_UNKNOWN").contains("\"retrySafe\":true").doesNotContain("\"outputs\"");
        assertThat(live.rows("dubSchema")).as("UNKNOWN registered nothing").isEqualTo(beforeWorker);
        JsonNode retriedDub = live.ownerPost("/dev/v1/dubs", workerDub, 201);
        assertThat(live.rows("dubSchema")).as("exactly one dub (audio, captions, timing) on retry").isEqualTo(beforeWorker + 3);
        assertThat(live.ownerPost("/dev/v1/dubs", workerDub, 200).path("dubId").asString()).isEqualTo(retriedDub.path("dubId").asString());
        assertThat(live.rows("dubSchema")).isEqualTo(beforeWorker + 3);
        return retriedDub;
    }

    /** Compare persisted identity and lineage while allowing response-local replay flags to change. */
    static void assertSameDubOutputs(JsonNode actual, JsonNode expected) {
        for (String role : List.of("audio", "captions", "timing")) {
            JsonNode a = actual.path(role), e = expected.path(role);
            for (String field : List.of("outputId", "artifact", "lineage")) {
                assertThat(e.path(field).isMissingNode()).as("expected %s %s", role, field).isFalse();
                assertThat(a.path(field)).as("reopened %s %s", role, field).isEqualTo(e.path(field));
            }
        }
    }

    private static void requireProtectedMuxTools() throws Exception {
        if (MediaDevJ16OciFixture.enabled()) {
            MediaDevJ16OciFixture.prove();
            return;
        }
        Path ffmpegPath = Path.of(ffmpeg());
        Path ffprobePath = Path.of(ffprobe());
        ProtectedRecorderToolchain.prove(ffmpegPath, ffprobePath,
                sha256(Files.readAllBytes(ffmpegPath.toRealPath())),
                sha256(Files.readAllBytes(ffprobePath.toRealPath())));
    }

    // ---- helpers ----

    private static Map<String, Object> translateBody(String requestId, String transcriptId, String version, String source,
                                                     String target) {
        return Map.of("requestId", requestId, "transcriptArtifactId", transcriptId, "transcriptArtifactVersionId", version,
                "sourceLanguage", source, "targetLanguage", target);
    }

    private static Map<String, Object> dubBody(String requestId, String artifactId, String version, String voice, String policy) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("translatedArtifactId", artifactId);
        body.put("translatedArtifactVersionId", version);
        if (voice != null) body.put("voice", voice);
        if (policy != null) body.put("overflowPolicy", policy);
        return body;
    }

    private static Map<String, Object> time(long ticks, String clock) {
        return Map.of("ticks", Long.toString(ticks), "rateNumerator", "24", "rateDenominator", "1", "clock", clock);
    }

    private static Map<String, Object> clip(String clipId, String trackId, String artifactId, String version, long sourceTicks,
                                            long storyTicks) {
        return Map.of("type", "putClip", "clip", Map.of("clipId", clipId, "sceneId", "scene-main", "trackId", trackId,
                "source", Map.of("artifactId", artifactId, "artifactVersionId", version),
                "sourceIn", time(0, "SOURCE_PRESENTATION"), "sourceOut", time(sourceTicks, "SOURCE_PRESENTATION"),
                "storyStart", time(0, "STORY"), "storyDuration", time(storyTicks, "STORY")));
    }

    static String normalize(String text) {
        String folded = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFC);
        return " " + folded.replaceAll("[^\\p{L}\\p{N} ]", " ").replaceAll("\\s+", " ").trim() + " ";
    }

    private static int distance(String[] a, String[] b) {
        int[] previous = new int[b.length + 1];
        for (int j = 0; j <= b.length; j++) previous[j] = j;
        for (int i = 1; i <= a.length; i++) {
            int[] current = new int[b.length + 1];
            current[0] = i;
            for (int j = 1; j <= b.length; j++) {
                current[j] = Math.min(Math.min(previous[j] + 1, current[j - 1] + 1),
                        previous[j - 1] + (a[i - 1].equals(b[j - 1]) ? 0 : 1));
            }
            previous = current;
        }
        return previous[b.length];
    }

    static double wer(String reference, String hypothesis) {
        String[] ref = normalize(reference).trim().split(" ");
        String[] hyp = normalize(hypothesis).trim().split(" ");
        return distance(ref, hyp) / (double) ref.length;
    }

    static double cer(String reference, String hypothesis) {
        String[] ref = normalize(reference).trim().split("");
        String[] hyp = normalize(hypothesis).trim().split("");
        return distance(ref, hyp) / (double) ref.length;
    }

    /** Mono 24 kHz PCM16 samples of a RIFF WAV (chunk-walking, no assumption about the header length). */
    static short[] pcm24k(byte[] wav) {
        ByteBuffer buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        for (int at = 12; at + 8 <= wav.length; ) {
            String id = new String(wav, at, 4, StandardCharsets.US_ASCII);
            int size = buffer.getInt(at + 4);
            if (id.equals("data")) {
                short[] samples = new short[Math.min(size, wav.length - at - 8) / 2];
                for (int i = 0; i < samples.length; i++) samples[i] = buffer.getShort(at + 8 + i * 2);
                return samples;
            }
            at += 8 + size + (size & 1);
        }
        throw new AssertionError("WAV has no data chunk");
    }

    /** Milliseconds of the first sample at or after {@code fromMillis} whose magnitude is at least {@code threshold}. */
    static long firstAbove(short[] pcm, long fromMillis, int threshold) {
        for (int i = (int) (fromMillis * 24); i < pcm.length; i++) {
            if (Math.abs((int) pcm[i]) >= threshold) return i / 24;
        }
        return pcm.length / 24;
    }

    /** Milliseconds of the last sample whose magnitude is at least {@code threshold} after {@code fromMillis}, else 0. */
    static long lastAbove(short[] pcm, long fromMillis, int threshold) {
        for (int i = pcm.length - 1; i >= (int) (fromMillis * 24); i--) {
            if (Math.abs((int) pcm[i]) >= threshold) return i / 24;
        }
        return 0;
    }

    private record Source(byte[] wav, byte[] mp4, Path mp4File) { }

    /** One real launcher process, one real loopback vision sidecar and the harness around them. */
    private static final class Live implements AutoCloseable {
        final String run = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final String tenant = MediaDevJ16SourceFixture.TENANT;
        final String owner;
        final MediaDevJ16SourceFixture fixture;
        final String bucket = "media-dev-j16-" + run;
        final String schema = "media_dev_j16_" + run;
        final int port;
        final int sidecarPort;
        final String sidecarToken;
        final Path work;
        final Path services;
        final Path log;
        final Path python;
        final Path sidecarScript;
        final Path models;
        final String classpath;
        final Map<String, String> environment;
        Process launcher;
        Process sidecar;
        boolean passed;
        private final Map<String, long[]> tokenExpiry = new HashMap<>();
        private final Map<String, String> tokenCache = new HashMap<>();

        private Live() throws Exception {
            Path data = modelRoot();
            models = Path.of(System.getenv().getOrDefault("MEDIA_LOCAL_VISION_MODELS_ROOT", data.resolve("models").toString()));
            python = Path.of(System.getenv().getOrDefault("MEDIA_LOCAL_VISION_PYTHON",
                    data.resolve("runtimes/vision-venv/bin/python").toString()));
            sidecarScript = locate("tools/model-runtimes/vision/vision_sidecar.py");
            assertThat(sidecarScript).as("vision_sidecar.py").isNotNull();
            assertThat(python).as("vision venv python").isExecutable();
            assertThat(ffmpeg()).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
            assertThat(ffprobe()).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
            try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
            try (var socket = new java.net.ServerSocket(0)) { sidecarPort = socket.getLocalPort(); }
            byte[] tokenBytes = new byte[24];
            new SecureRandom().nextBytes(tokenBytes);
            sidecarToken = HexFormat.of().formatHex(tokenBytes);
            work = Files.createTempDirectory("media-dev-j16-work-");
            if (MediaDevJ16OciFixture.enabled()) {
                Path sharedBuild = Path.of(System.getenv("MEDIA_DEV_LICENSE_EVIDENCE_ROOT"), "integration-tests", "build");
                services = Files.createTempDirectory(sharedBuild, "media-dev-j16-services-");
            } else {
                services = Files.createTempDirectory("media-dev-j16-services-");
            }
            fixture = new MediaDevJ16SourceFixture(POSTGRES, services);
            owner = fixture.principal;
            log = Files.createTempFile("media-dev-j16-process-", ".log");
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            classpath = services + java.io.File.pathSeparator + childClasspath;
            environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            // This disposable fixture exercises core dubbing, not native product lifecycle admission.
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.putAll(kokoroEnvironment(data));
            environment.put("MEDIA_KOKORO_WORKER", "true");
            configureWhisper(environment, data, System.getenv("MEDIA_DEV_J16_WHISPER_SMALL_ROOT"));
            environment.put("MEDIA_LOCAL_VISION_MODELS_ROOT", models.toString());
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_URL", "http://127.0.0.1:" + sidecarPort);
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_TOKEN", sidecarToken);
            environment.put("MEDIA_LOCAL_VISION_TIMEOUT_SECONDS", "480");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            // The test host selects these exact local tools. The muxer independently verifies their hashes.
            if (MediaDevJ16OciFixture.enabled()) {
                MediaDevJ16OciFixture.configure(environment);
            } else {
                environment.put("MEDIA_DEV_RECORDER_FFMPEG_SHA256", sha256(Files.readAllBytes(Path.of(ffmpeg()).toRealPath())));
                environment.put("MEDIA_DEV_RECORDER_FFPROBE_SHA256", sha256(Files.readAllBytes(Path.of(ffprobe()).toRealPath())));
            }
            fixture.configure(environment);
            fixture.writeJavaOptionsArgFile(services.resolve("launcher-private.jvmargs"));
            environment.remove("JAVA_TOOL_OPTIONS");
        }

        static Live start() throws Exception {
            return start(false);
        }

        static Live start(boolean warmTranslation) throws Exception {
            Live live = new Live();
            try {
                live.startSidecar();
                if (warmTranslation && "fp32".equals(System.getenv("MEDIA_DEV_QWEN_CPU_PROFILE"))) {
                    MediaDevJ16SidecarWarmup.qwen(live.sidecarPort, live.sidecarToken);
                }
                live.launcher = live.startJ16Launcher();
                MediaDevJ16LauncherReadiness.await(live.launcher, live.port, live.log);
                MediaDevProjectTimelineRestartIT.selectWorkspaceContext(live.port, live.tenant,
                        live.ownerToken(), live.fixture.workspace);
                return live;
            } catch (Exception | AssertionError failure) {
                try { live.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        static Path locate(String relative) {
            for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
                Path candidate = dir.resolve(relative);
                if (Files.isRegularFile(candidate)) return candidate;
            }
            return null;
        }

        void startSidecar() throws Exception {
            String profile = System.getenv().getOrDefault("MEDIA_DEV_QWEN_CPU_PROFILE", "nf4");
            String memory = System.getenv().getOrDefault("MEDIA_DEV_QWEN_MEMORY_LIMIT", "20g");
            if (!(profile.equals("nf4") && memory.equals("20g"))
                    && !(profile.equals("fp32") && memory.equals("48g"))) {
                throw new IllegalStateException("Qwen profile and memory must be nf4/20g or fp32/48g");
            }
            List<String> command = new ArrayList<>(List.of(python.toString(), "-I", sidecarScript.toString(), "--port",
                    Integer.toString(sidecarPort), "--models-root", models.toString()));
            if (profile.equals("fp32")) command.addAll(List.of("--device", "cpu", "--qwen-cpu-profile", "fp32"));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(work.resolve("sidecar.log").toFile()));
            builder.environment().clear();
            builder.environment().putAll(Map.of("GHATANA_VISION_SIDECAR_TOKEN", sidecarToken,
                    "HOME", System.getProperty("user.home"), "PATH", "/usr/bin:/bin"));
            if (profile.equals("fp32")) {
                builder.environment().putAll(Map.of("OMP_NUM_THREADS", "6", "MKL_NUM_THREADS", "6",
                        "OPENBLAS_NUM_THREADS", "1"));
            }
            sidecar = builder.start();
            long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos();
            while (System.nanoTime() < deadline) {
                if (!sidecar.isAlive()) throw new AssertionError("vision sidecar exited: " + sidecar.exitValue());
                try {
                    HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + sidecarPort + "/v1/health"))
                            .header("Authorization", "Bearer " + sidecarToken).GET().build(), HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() == 200) return;
                } catch (java.io.IOException ignored) { }
                Thread.sleep(250);
            }
            throw new AssertionError("vision sidecar did not become healthy");
        }

        void killSidecar() throws Exception {
            sidecar.destroyForcibly();
            assertThat(sidecar.waitFor(15, TimeUnit.SECONDS)).isTrue();
        }

        List<ProcessHandle> workers() {
            if (MediaDevJ16OciFixture.enabled()) throw new IllegalStateException("OCI worker PIDs are container-local");
            List<ProcessHandle> workers = new ArrayList<>();
            launcher.toHandle().descendants().forEach(handle -> {
                if (handle.info().commandLine().orElse("").contains("kokoro_worker.py")) workers.add(handle);
            });
            return workers;
        }

        void restart() throws Exception {
            stopJ16Launcher();
            launcher = startJ16Launcher();
            MediaDevJ16LauncherReadiness.await(launcher, port, log);
            MediaDevProjectTimelineRestartIT.selectWorkspaceContext(port, tenant, ownerToken(), fixture.workspace);
        }

        String containerName() { return "media-dev-j16-" + run; }

        Process startJ16Launcher() throws Exception {
            if (MediaDevJ16OciFixture.enabled()) {
                return MediaDevJ16OciFixture.start(containerName(), classpath, environment, services, log);
            }
            Path options = services.resolve("launcher-private.jvmargs");
            if (!Files.isRegularFile(options)) throw new IllegalStateException("J16 private JVM options are unavailable");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            ProcessBuilder builder = new ProcessBuilder(java, "@" + options, "-cp", classpath,
                    "com.ghatana.media.launcher.MediaLauncher");
            builder.environment().putAll(environment);
            for (String key : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
                builder.environment().remove(key);
            }
            return builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
        }

        void stopJ16Launcher() throws Exception {
            if (MediaDevJ16OciFixture.enabled()) MediaDevJ16OciFixture.stop(containerName(), launcher);
            else stopLauncher(launcher);
        }

        String ownerToken() throws Exception { return fixture.ownerToken(); }

        HttpResponse<String> send(String token, String method, String path, Object body) throws Exception {
            return MediaDevLiveFixtures.send(port, tenant, token, method, path, body == null ? null : JSON.writeValueAsString(body));
        }
        HttpResponse<String> owner(String method, String path, Object body) throws Exception { return send(ownerToken(), method, path, body); }
        JsonNode get(String token, String path, int status) throws Exception { return MediaDevLiveFixtures.get(port, tenant, token, path, status); }
        JsonNode ownerGet(String path, int status) throws Exception { return get(ownerToken(), path, status); }
        JsonNode ownerPost(String path, Object body, int status) throws Exception {
            return MediaDevLiveFixtures.post(port, tenant, ownerToken(), path, body, status);
        }

        String upload(String fileName, String contentType, byte[] bytes) throws Exception {
            return MediaDevLiveFixtures.upload(port, tenant, owner, ownerToken(), run + "-" + fileName, fileName, contentType, bytes);
        }

        /** Durable artifact rows of the owner whose metadata carries one of the schema keys. */
        int rows(String... keys) throws Exception {
            StringBuilder where = new StringBuilder();
            for (int i = 0; i < keys.length; i++) where.append(i == 0 ? "" : " OR ").append("metadata_json LIKE ?");
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.prepareStatement("SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=? AND ("
                         + where + ")")) {
                statement.setString(1, tenant);
                statement.setString(2, owner);
                for (int i = 0; i < keys.length; i++) statement.setString(3 + i, "%" + keys[i] + "%");
                try (var row = statement.executeQuery()) {
                    row.next();
                    return row.getInt(1);
                }
            }
        }

        boolean requestInProgress(String requestId) throws Exception {
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.prepareStatement("""
                         SELECT state, outputs_json FROM media_dev_request_ledger
                         WHERE tenant_id=? AND principal_id=? AND lane='dub.create' AND request_id=?
                         """)) {
                statement.setString(1, tenant);
                statement.setString(2, owner);
                statement.setString(3, requestId);
                try (var row = statement.executeQuery()) {
                    return row.next() && "IN_PROGRESS".equals(row.getString("state"))
                            && "[]".equals(row.getString("outputs_json")) && !row.next();
                }
            }
        }

        /** Read the pinned stock source, preserving its exact decoded PCM clock. */
        Source buildSource() throws Exception {
            var pinned = MediaDevJ16SourceFixture.source();
            Path video = work.resolve("source.mp4");
            Files.write(video, pinned.mp4());
            return new Source(pinned.wav(), pinned.mp4(), video);
        }

        /** Measure actual decoded mouth pixels against decoded audio on both video clocks. */
        void measureVisualActivity(Source source, byte[] muxBytes) throws Exception {
            Path script = locate("scripts/qualification/measure-j16-visual-activity.py");
            assertThat(script).as("independent J16 visual activity measurement").isNotNull();
            Path rendered = work.resolve("visual-mux.mp4");
            Files.write(rendered, muxBytes);
            Process process = new ProcessBuilder("python3", script.toString(), source.mp4File.toString(),
                    rendered.toString(), "--ffmpeg", ffmpeg(), "--ffprobe", ffprobe())
                    .redirectErrorStream(true).start();
            if (!process.waitFor(240, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("J16 visual activity measurement timed out");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as("visual activity measurement: %s", output).isZero();
            JsonNode result = JSON.readTree(output);
            assertThat(result.path("source").path("frames").asInt()).isGreaterThan(1);
            assertThat(result.path("source").path("apertureEnergyCorrelation").asDouble())
                    .as("authored source has measurable visual activity").isGreaterThan(0.65);
            assertThat(result.path("rendered").path("frames").asInt())
                    .isEqualTo(result.path("source").path("frames").asInt());
            System.out.println("J16_SYNTHETIC_VISUAL_ACTIVITY " + result);
        }

        /** Independently measure the registered animated output on its decoded audio/video clock. */
        void measureAnimatedActivity(byte[] video) throws Exception {
            Path script = locate("scripts/qualification/measure-j16-visual-activity.py");
            assertThat(script).as("independent J16 visual activity measurement").isNotNull();
            Path rendered = Files.write(work.resolve("animated-activity.mp4"), video);
            JsonNode result = JSON.readTree(qualificationCommand(List.of("python3", script.toString(),
                    rendered.toString(), "--activity-only", "--ffmpeg", ffmpeg(), "--ffprobe", ffprobe())));
            assertThat(result.path("visualSyncQualification").asString()).isEqualTo("NOT_ESTABLISHED");
            JsonNode measurement = result.path("measurement");
            assertThat(measurement.path("frames").asInt()).isEqualTo(130);
            assertThat(measurement.path("apertureEnergyCorrelation").isNumber()).isTrue();
            assertThat(measurement.path("visualOnsets").asInt()).isPositive();
            assertThat(measurement.path("audioOnsets").asInt()).isPositive();
            System.out.println("J16_ANIMATED_DECODED_ACTIVITY " + result);
        }

        /**
         * Test-only authored derivative. The ordinary mux above retains its exact-video contract.
         * This candidate is never registered and does not claim phonetic or human synchronization.
         */
        void measureReanimatedCandidate(Source source, byte[] muxBytes, byte[] dubWav, byte[] timingBytes) throws Exception {
            measureReanimatedCandidate(source, muxBytes, dubWav, timingBytes, true);
        }

        void measureReanimatedCandidate(Source source, byte[] muxBytes, byte[] dubWav, byte[] timingBytes,
                boolean compareBaseline) throws Exception {
            Path generator = locate("scripts/qualification/reanimate-j16-authored-face.py");
            Path measurement = locate("scripts/qualification/measure-j16-reanimated-activity.py");
            assertThat(generator).isNotNull();
            assertThat(measurement).isNotNull();
            Path directory = Files.createDirectory(work.resolve("reanimated"));
            Path baseline = Files.write(directory.resolve("baseline.mp4"), muxBytes);
            Path audio = Files.write(directory.resolve("dub.wav"), dubWav);
            Path timing = Files.write(directory.resolve("timing.json"), timingBytes);
            Path output = Files.createDirectory(directory.resolve("candidate"));
            qualificationCommand(List.of("python3", generator.toString(), "--source-video", source.mp4File.toString(),
                    "--dub-wav", audio.toString(), "--timing", timing.toString(), "--baseline", baseline.toString(),
                    "--output-dir", output.toString(), "--ffmpeg", ffmpeg()));
            String measured = qualificationCommand(List.of("python3", measurement.toString(), "--baseline", baseline.toString(),
                    "--candidate", output.resolve("candidate.mp4").toString(), "--dub-wav", audio.toString(),
                    "--provenance", output.resolve("provenance.json").toString(), "--ffmpeg", ffmpeg(),
                    "--ffprobe", ffprobe()));
            JsonNode result = JSON.readTree(measured);
            System.out.println("J16_REANIMATED_CANDIDATE " + result);
            assertThat(result.path("audioReadback").asString()).isEqualTo("EXACT_PCM");
            assertThat(result.path("frameClock").asString()).isEqualTo("EXACT");
            assertThat(result.path("visualSyncQualification").asString()).isEqualTo("NOT_ESTABLISHED");
            if (!compareBaseline) return;
            JsonNode before = result.path("baseline"), after = result.path("candidate");
            assertThat(after.path("apertureEnergyCorrelation").asDouble()).isGreaterThan(0.85)
                    .isGreaterThan(before.path("apertureEnergyCorrelation").asDouble() + 0.30);
            assertThat(after.path("activeFrameJaccard").asDouble()).isGreaterThan(0.70);
            assertThat(after.path("nearestAudioOnsetMeanAbsoluteMs").asDouble())
                    .isLessThan(before.path("nearestAudioOnsetMeanAbsoluteMs").asDouble());
        }

        private String qualificationCommand(List<String> command) throws Exception {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(240, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("J16 authored-face qualification timed out");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as("J16 authored-face qualification: %s", output).isZero();
            return output;
        }

        /** A frame of the source MP4 (the on-screen content), extracted by FFmpeg. */
        byte[] extractFrame(Source source) throws Exception {
            Path png = work.resolve("source-frame.png");
            runFfmpeg(List.of("-ss", "0.5", "-i", source.mp4File.toString(), "-frames:v", "1", png.toString()));
            return Files.readAllBytes(png);
        }

        /** The mov_text subtitle stream of the rendered MP4 as SRT text. */
        String subtitleText(byte[] mp4) throws Exception {
            Path file = work.resolve("rendered.mp4");
            Path srt = work.resolve("rendered.srt");
            Files.write(file, mp4);
            runFfmpeg(List.of("-i", file.toString(), "-map", "0:s:0", "-f", "srt", srt.toString()));
            return Files.readString(srt);
        }

        private void runFfmpeg(List<String> arguments) throws Exception {
            List<String> command = new ArrayList<>(List.of(ffmpeg(), "-nostdin", "-v", "error", "-y"));
            command.addAll(arguments);
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.waitFor(3, TimeUnit.MINUTES)).isTrue();
            assertThat(process.exitValue()).as("ffmpeg " + arguments + ": " + output).isZero();
        }

        @Override public void close() throws Exception {
            if (launcher != null && launcher.isAlive()) stopJ16Launcher();
            if (sidecar != null) {
                sidecar.destroyForcibly();
                sidecar.waitFor(15, TimeUnit.SECONDS);
            }
            if (!passed) {
                System.out.println("J16 launcher log tail:\n" + MediaDevJ16LauncherReadiness.tail(log));
            }
            fixture.close();
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            deleteTree(work);
            Files.deleteIfExists(log);
        }
    }
}
