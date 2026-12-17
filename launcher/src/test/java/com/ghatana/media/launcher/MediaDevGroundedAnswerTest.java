package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceV1;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.ghatana.media.launcher.MediaDevGroundedEvidence.Box;
import static com.ghatana.media.launcher.MediaDevGroundedEvidence.Frame;
import static com.ghatana.media.launcher.MediaDevGroundedEvidence.Item;
import static com.ghatana.media.launcher.MediaDevGroundedEvidence.Kind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Grounded-answer lane: clock derivation and binding, evidence prompt and citation validation (pure), and the fault
 * suite through the real HTTP host with the real canonical artifact store, rights port and registrar. The children
 * here are FIXTURE children (declared as such): these tests prove the parent's refusal, binding, validation and
 * no-effect behavior against controlled child results, not model output. The process IT verifies that an unconfigured
 * DI child refuses across restart; a positive external DI journey remains open.
 */
class MediaDevGroundedAnswerTest {
    @Test
    void sceneTextUsesSourcePixelsOnEachAxis() {
        var frame = new MediaDevGroundedEvidence.Frame(1000, "1/1000", 640, 360, 24);
        org.junit.jupiter.api.Assertions.assertEquals(new MediaDevGroundedEvidence.Box(160, 180, 320, 90),
                MediaDevGroundedLocalChildren.pixelBox(new DocumentIntelligenceV1.Box(.25, .5, .5, .25), frame));
    }

    private static final String TENANT = "tenant-local";
    private static final String PRINCIPAL = "principal-local";
    private static final String OTHER = "principal-other";
    private static final String SOURCE_WORKSPACE = "workspace-grounded-fixture";
    private static final String SECRET = "test-only-dev-project-secret-at-least-32-bytes";
    private static final java.time.Clock CLOCK =
            java.time.Clock.fixed(Instant.parse("2026-11-13T20:00:00Z"), java.time.ZoneOffset.UTC);
    private static final Set<String> ALL = Set.of("media:project:dev:read", "media:project:dev:write",
            "media:artifact:read", "media:artifact:create");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String SHA = "ab".repeat(32);

    /** Real ffprobe output of an MP4 whose audio was delayed by 3 s (AAC priming makes it 2.957 s). */
    private static final String FFPROBE_OFFSET = """
            {"programs":[],"stream_groups":[],"streams":[
            {"index":0,"codec_type":"video","width":320,"height":240,"time_base":"1/10240","start_pts":0,"start_time":"0.000000"},
            {"index":1,"codec_type":"audio","sample_rate":"24000","time_base":"1/24000","start_pts":70968,"start_time":"2.957000"}],
            "format":{"start_time":"0.000000","duration":"4.000000"}}""";

    // ---------------- clock ----------------

    @Test
    void diSamplesOnlyExactMicrosecondOrdinalsWithoutDroppingUnknownFrames() throws Exception {
        var clock = MediaDevGroundedClock.parse(FFPROBE_OFFSET.replace("1/10240", "1/12288")
                .getBytes(StandardCharsets.UTF_8), SHA);
        assertThat(MediaDevGroundedLocalChildren.sampledFrames(
                new long[] {0, 512, 1024, 1536, 2048, 2560, 3072, 3584}, clock.video()))
                .containsExactly(0, 3, 6);
        assertThat(MediaDevGroundedLocalChildren.parseFrameIndex(
                "frames.frame.0.pts=0\nframes.frame.1.pts=512\n".getBytes(StandardCharsets.US_ASCII)))
                .containsExactly(0, 512);
        assertThatThrownBy(() -> MediaDevGroundedLocalChildren.parseFrameIndex(
                "frames.frame.0.pts=0\nframes.frame.2.pts=512\n".getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(java.io.IOException.class);
    }

    @Test
    void clockIsDerivedFromContainerStartTimeAndExactStreamTimebases() {
        MediaDevGroundedClock clock = MediaDevGroundedClock.parse(FFPROBE_OFFSET.getBytes(StandardCharsets.UTF_8), SHA);
        assertThat(clock.containerStartMicros()).isZero();
        assertThat(clock.containerDurationMicros()).isEqualTo(4_000_000L);
        assertThat(clock.video().timebase()).isEqualTo("1/10240");
        assertThat(clock.audio().timebase()).isEqualTo("1/24000");
        assertThat(clock.audio().startPts()).isEqualTo(70968);
        assertThat(clock.audio().startMicros()).isEqualTo(2_957_000L);
        assertThat(clock.video().width()).isEqualTo(320);
        assertThat(clock.clockId()).startsWith("container-clock:abababababababab:");
        // The same source facts give the same clock id; a different timebase gives a different one.
        assertThat(MediaDevGroundedClock.parse(FFPROBE_OFFSET.getBytes(StandardCharsets.UTF_8), SHA).clockId())
                .isEqualTo(clock.clockId());
        assertThat(MediaDevGroundedClock.parse(FFPROBE_OFFSET.replace("1/24000", "1/48000")
                .getBytes(StandardCharsets.UTF_8), SHA).clockId()).isNotEqualTo(clock.clockId());
    }

    @Test
    void containerStartTimeIsPartOfEveryPublishedTimeAndNeverDefaulted() {
        String shifted = FFPROBE_OFFSET.replace("\"format\":{\"start_time\":\"0.000000\"", "\"format\":{\"start_time\":\"1.400000\"");
        MediaDevGroundedClock clock = MediaDevGroundedClock.parse(shifted.getBytes(StandardCharsets.UTF_8), SHA);
        assertThat(clock.containerStartMicros()).isEqualTo(1_400_000L);
        assertThat(clock.containerEndMicros()).isEqualTo(5_400_000L);
        for (String broken : List.of(
                FFPROBE_OFFSET.replace("\"format\":{\"start_time\":\"0.000000\",", "\"format\":{"),
                FFPROBE_OFFSET.replace("\"duration\":\"4.000000\"", "\"x\":1"),
                FFPROBE_OFFSET.replace("\"time_base\":\"1/10240\"", "\"time_base\":\"0/0\""),
                FFPROBE_OFFSET.replace("\"start_pts\":0,", ""),
                "{\"streams\":[],\"format\":{\"start_time\":\"0\",\"duration\":\"3\"}}", "not json")) {
            assertThatThrownBy(() -> MediaDevGroundedClock.parse(broken.getBytes(StandardCharsets.UTF_8), SHA))
                    .isInstanceOfSatisfying(MediaDevGroundedClock.ClockBindingException.class,
                            e -> assertThat(e.code()).isEqualTo("SOURCE_CLOCK_UNDETERMINED"));
        }
    }

    @Test
    void rationalTickConversionRoundsHalfUpExactly() {
        assertThat(MediaDevGroundedClock.ticksToMicros(70968, 1, 24000)).isEqualTo(2_957_000L);
        assertThat(MediaDevGroundedClock.ticksToMicros(1, 1, 3)).isEqualTo(333_333L);
        assertThat(MediaDevGroundedClock.ticksToMicros(2, 1, 3)).isEqualTo(666_667L);
        assertThat(MediaDevGroundedClock.ticksToMicros(-1, 1, 90_000)).isEqualTo(-11L);
        assertThat(MediaDevGroundedClock.microsToTicks(2_957_000L, 1, 24000)).isEqualTo(70968L);
        assertThat(MediaDevGroundedClock.microsToTicks(-1, 1, 500_000)).isEqualTo(-1L);
        assertThat(MediaDevGroundedClock.microsToTicks(MediaDevGroundedClock.ticksToMicros(5120, 1, 10240), 1, 10240))
                .isEqualTo(5120L);
    }

    @Test
    void childResultRejectsDroppedItemCountOutsideContractBound() {
        for (int dropped : List.of(-1, MediaDevGroundedAnswerRuntime.MAX_CHILD_DROPPED_ITEMS + 1)) {
            assertThatThrownBy(() -> new MediaDevGroundedAnswerRuntime.ChildResult("STT",
                    MediaDevGroundedAnswerRuntime.ChildStatus.FAILED, null, List.of(), Map.of(), "fixture", dropped,
                    null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("droppedItems must be between 0 and 5000");
        }
    }

    @Test
    void childPinMustRepeatTheParentsVersionClockTimebaseAndContainerStart() {
        MediaDevGroundedClock clock = fixtureClock();
        var parent = clock.pin("sha256:" + SHA, SHA);
        clock.requireBound(parent, parent, "STT");
        for (var bad : Map.of(
                "SOURCE_CLOCK_MISMATCH", List.of(
                        new MediaDevGroundedClock.Pin(parent.sourceArtifactVersionId(), SHA, "other-clock",
                                parent.containerStartMicros(), 1, 1_000_000L),
                        new MediaDevGroundedClock.Pin(parent.sourceArtifactVersionId(), SHA, parent.clockId(),
                                parent.containerStartMicros() + 1, 1, 1_000_000L),
                        new MediaDevGroundedClock.Pin(parent.sourceArtifactVersionId(), SHA, parent.clockId(),
                                parent.containerStartMicros(), 1, 90_000L)),
                "STALE_CHILD_SOURCE_VERSION", List.of(
                        new MediaDevGroundedClock.Pin("sha256:" + "cd".repeat(32), SHA, parent.clockId(),
                                parent.containerStartMicros(), 1, 1_000_000L),
                        new MediaDevGroundedClock.Pin(parent.sourceArtifactVersionId(), "cd".repeat(32),
                                parent.clockId(), parent.containerStartMicros(), 1, 1_000_000L))).entrySet()) {
            for (var pin : bad.getValue()) {
                assertThatThrownBy(() -> clock.requireBound(parent, pin, "VISION"))
                        .isInstanceOfSatisfying(MediaDevGroundedClock.ClockBindingException.class,
                                e -> assertThat(e.code()).isEqualTo(bad.getKey()));
            }
        }
        assertThatThrownBy(() -> clock.requireBound(parent, null, "VISION"))
                .isInstanceOf(MediaDevGroundedClock.ClockBindingException.class);
    }

    @Test
    void sourceCleanupRemovesChildIntermediatesWithThePrivateStagingDirectory() throws Exception {
        Path directory = Files.createTempDirectory("media-dev-grounded-cleanup-");
        Path source = Files.writeString(directory.resolve("source.bin"), "source");
        Files.writeString(directory.resolve("audio.wav"), "extracted audio");
        Files.writeString(directory.resolve("frame-0.png"), "extracted frame");

        assertThat(MediaDevGroundedAnswerRuntime.cleanupStagedSource(source)).isNull();
        assertThat(Files.exists(directory)).isFalse();
    }

    // ---------------- prompt and validation ----------------

    @Test
    void promptStaysWithinTheBudgetAndNamesOnlyTheOfferedIds() {
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < 40; i++) items.add(transcript("T" + i, 1_000_000L + i * 100_000L, "word ".repeat(20)));
        var prompt = MediaDevGroundedEvidence.prompt("What is said?", items);
        assertThat(prompt.text().length()).isLessThanOrEqualTo(MediaDevGroundedEvidence.PROMPT_BUDGET);
        assertThat(prompt.omitted()).isPositive();
        assertThat(prompt.offeredIds().size() + prompt.omitted()).isEqualTo(40);
        for (String id : prompt.offeredIds()) assertThat(prompt.text()).contains(id + " [");
    }

    @Test
    void compactPromptPreservesEachModalityWhenSpeechIsLong() {
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < 40; i++) items.add(transcript("T" + i, i * 100_000L, "word ".repeat(20)));
        Frame frame = new Frame(0, "1/90000", 640, 360, 0);
        items.add(new Item("D0", Kind.FRAME_TEXT, 0, 0, frame, new Box(1, 1, 30, 10), "TITLE", "ocr"));
        items.add(new Item("F0", Kind.FRAME, 0, 0, frame, null, "a blue square", "vision"));
        var prompt = MediaDevGroundedEvidence.prompt("What is visible and spoken?", items);
        assertThat(prompt.offeredIds()).contains("T0", "D0", "F0");
        assertThat(prompt.text()).contains("select one supporting evidence ID", "If unsupported");
        assertThat(prompt.evidenceGroups()).containsKeys("speech", "frame", "screen");
        assertThat(prompt.evidenceGroups().get("speech")).contains("T0");
        assertThat(prompt.evidenceGroups().get("screen")).containsExactly("D0");
        assertThat(prompt.text().length()).isLessThanOrEqualTo(MediaDevGroundedEvidence.PROMPT_BUDGET);
        assertThat(prompt.offeredIds().size() + prompt.omitted()).isEqualTo(items.size());
    }

    @Test
    void validatorGroundsOnlyClaimsWhoseCitationsExistWereOfferedAndAreInRange() {
        MediaDevGroundedClock clock = fixtureClock();
        List<Item> all = List.of(transcript("T0", 1_000_000L, "hello"),
                new Item("F0.S0", Kind.FRAME_TEXT, 0, 0, new Frame(0, "1/90000", 640, 360, 0),
                        new Box(10, 10, 100, 40), "GHATANA", "fixture"),
                new Item("F0.O9", Kind.FRAME_OBJECT, 0, 0, new Frame(0, "1/90000", 640, 360, 0),
                        new Box(600, 10, 100, 40), "box that leaves the frame", "fixture"),
                transcript("T7", 99_000_000L, "after the end"));
        List<String> offered = List.of("T0", "F0.S0", "F0.O9", "T7");
        String reply = "Sure: {\"claims\":["
                + "{\"text\":\"Someone says hello\",\"evidence\":[\"T0\"]},"
                + "{\"text\":\"The screen reads GHATANA\",\"evidence\":[\"F0.S0\",\"T0\"]},"
                + "{\"text\":\"No citation at all\",\"evidence\":[]},"
                + "{\"text\":\"Invented id\",\"evidence\":[\"T99\"]},"
                + "{\"text\":\"Not offered\",\"evidence\":[\"F7\"]},"
                + "{\"text\":\"Box outside the frame\",\"evidence\":[\"F0.O9\"]},"
                + "{\"text\":\"Time outside the clock\",\"evidence\":[\"T7\"]},"
                + "{\"text\":\"Bad id type\",\"evidence\":[7]}]}";
        var answer = MediaDevGroundedEvidence.validate(reply, all, offered, clock);
        assertThat(answer.status()).isEqualTo("PARTIALLY_GROUNDED");
        assertThat(answer.claims()).extracting(MediaDevGroundedEvidence.Claim::text)
                .containsExactly("Someone says hello", "The screen reads GHATANA");
        assertThat(answer.flagged()).hasSize(6);
        assertThat(answer.flagged().get(0).flags()).containsExactly("UNCITED");
        assertThat(answer.flagged().get(1).flags()).containsExactly("UNKNOWN_EVIDENCE_ID:T99");
        assertThat(answer.flagged().get(2).flags()).containsExactly("UNKNOWN_EVIDENCE_ID:F7");
        // F7 does not exist at all; an existing item that was not offered is flagged separately.
        var notOffered = MediaDevGroundedEvidence.validate(
                "{\"claims\":[{\"text\":\"x\",\"evidence\":[\"T7\"]}]}", all, List.of("T0"), clock);
        assertThat(notOffered.flagged().get(0).flags()).containsExactly("EVIDENCE_NOT_OFFERED:T7");
        assertThat(answer.flagged().get(3).flags()).containsExactly("EVIDENCE_OUT_OF_RANGE:F0.O9");
        assertThat(answer.flagged().get(4).flags()).containsExactly("EVIDENCE_OUT_OF_RANGE:T7");
        assertThat(answer.flagged().get(5).flags()).containsExactly("MALFORMED_CITATION");
    }

    @Test
    void anAnswerWithOnlyInvalidClaimsIsUngroundedAndUnparseableRepliesCarryNoClaims() {
        MediaDevGroundedClock clock = fixtureClock();
        List<Item> all = List.of(transcript("T0", 1_000_000L, "hello"));
        var invented = MediaDevGroundedEvidence.validate("{\"claims\":[{\"text\":\"a\",\"evidence\":[\"X1\"]}]}", all,
                List.of("T0"), clock);
        assertThat(invented.status()).isEqualTo("UNGROUNDED");
        assertThat(invented.claims()).isEmpty();
        assertThat(MediaDevGroundedEvidence.validate("{\"claims\":[]}", all, List.of("T0"), clock).status())
                .isEqualTo("UNGROUNDED");
        for (String bad : List.of("", "no json here", "{\"claims\":\"x\"}", "{\"claims\":[", "{ not json }")) {
            var unparseable = MediaDevGroundedEvidence.validate(bad, all, List.of("T0"), clock);
            assertThat(unparseable.status()).as(bad).isEqualTo("ANSWER_UNPARSEABLE");
            assertThat(unparseable.claims()).isEmpty();
        }
        StringBuilder many = new StringBuilder("{\"claims\":[");
        for (int i = 0; i < 12; i++) many.append(i > 0 ? "," : "").append("{\"text\":\"c").append(i)
                .append("\",\"evidence\":[\"T0\"]}");
        var capped = MediaDevGroundedEvidence.validate(many.append("]}").toString(), all, List.of("T0"), clock);
        assertThat(capped.claims()).hasSize(MediaDevGroundedEvidence.MAX_CLAIMS);
        assertThat(capped.flagged().get(0).flags()).containsExactly("TOO_MANY_CLAIMS");
    }

    // ---------------- through the HTTP host ----------------

    @Test
    void anIdempotentArtifactRegistrationDoesNotReplayANewLedgerClaim() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.forceRegistrationReplay.set(true);
            HttpResponse<byte[]> created = f.ask("registration-recovery", false);
            assertThat(created.statusCode()).as(new String(created.body())).isEqualTo(201);
            assertThat(map(created)).containsEntry("replayed", false);
            int answerCalls = f.children.answerCalls.get();

            HttpResponse<byte[]> replay = f.ask("registration-recovery", false);
            assertThat(replay.statusCode()).as(new String(replay.body())).isEqualTo(200);
            assertThat(map(replay)).containsEntry("replayed", true)
                    .containsEntry("outputId", map(created).get("outputId"));
            assertThat(f.children.answerCalls.get()).isEqualTo(answerCalls);
            assertThat(f.registrations.get()).isEqualTo(1);
        } finally {
            f.close();
        }
    }

    @Test
    void groundedAnswerRegistersValidatedCitationsReadsBackAndReplays() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            HttpResponse<byte[]> created = f.ask("req-1", false);
            assertThat(created.statusCode()).as(new String(created.body())).isEqualTo(201);
            Map<String, Object> view = map(created);
            assertThat(view).containsEntry("scope", "DEV_ONLY").containsEntry("replayed", false);
            assertStagedSourceWasRemoved(f);
            Map<String, Object> document = castMap(view.get("document"));
            assertThat(castMap(document.get("answer"))).containsEntry("status", "GROUNDED");
            assertThat(castMap(document.get("claims"))).doesNotContainKey("confidenceCalibration");
            List<Map<String, Object>> claims = castList(castMap(document.get("answer")).get("claims"));
            assertThat(claims).hasSize(2);
            assertThat(claims.get(0).get("evidenceIds")).isEqualTo(List.of("T0"));
            List<Map<String, Object>> evidence = castList(document.get("evidence"));
            Map<String, Object> t0 = evidence.stream().filter(e -> "T0".equals(e.get("evidenceId"))).findFirst()
                    .orElseThrow();
            Map<String, Object> screenText = evidence.stream().filter(e -> "D0".equals(e.get("evidenceId")))
                    .findFirst().orElseThrow();
            assertThat(screenText).containsEntry("evidenceId", "D0").containsEntry("kind", "FRAME_TEXT")
                    .containsEntry("origin", "fixture-document-intelligence");
            // Transcript time is on the container clock: audio stream start (3 s) + segment time (0.5 s).
            assertThat(t0).containsEntry("evidenceId", "T0").containsEntry("startMicros", 3_500_000)
                    .containsEntry("kind", "TRANSCRIPT_SEGMENT");
            Map<String, Object> sourceClock = castMap(document.get("sourceClock"));
            assertThat(sourceClock).containsEntry("containerStartMicros", 0);
            assertThat(castMap(sourceClock.get("audio"))).containsEntry("timebase", "1/48000");
            assertThat(castList(document.get("children")).stream().map(c -> c.get("kind")).toList())
                    .containsExactly("STT", "VISION", "DOCUMENT_INTELLIGENCE");
            List<Map<String, Object>> children = castList(document.get("children"));
            assertThat(children.get(1)).containsEntry("droppedEvidenceItems", 1);
            assertThat(children.get(2)).containsEntry("status", "COMPLETED")
                    .containsEntry("droppedEvidenceItems", 0);
            assertThat(document).containsEntry("droppedEvidenceItems", 1);
            assertThat(f.frameIndexCalls.get()).isEqualTo(1);
            assertThat(castMap(view.get("lineage"))).containsEntry("answerStatus", "GROUNDED")
                    .containsEntry("sourceClockId", sourceClock.get("clockId"));
            assertThat(f.registrations.get()).isEqualTo(1);

            // The registered artifact's own bytes carry the document; reopen reads it back.
            String outputId = (String) view.get("outputId");
            Map<String, Object> reopened = map(f.get("/dev/v1/grounded-answers/" + outputId, PRINCIPAL));
            assertThat(castMap(reopened.get("document"))).isEqualTo(document);
            assertThat(f.get("/dev/v1/grounded-answers/" + outputId, OTHER).statusCode()).isEqualTo(404);

            // Replay with the same requestId re-derives identical bytes: 200, same artifact.
            HttpResponse<byte[]> replay = f.ask("req-1", false);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(map(replay)).containsEntry("replayed", true).containsEntry("outputId", outputId);
            // A different question under the same requestId is refused, not silently replayed.
            f.question.set("a different question?");
            assertThat(f.ask("req-1", false).statusCode()).isEqualTo(409);
            // A foreign principal cannot use the source at all.
            assertThat(f.askAs(OTHER, "req-foreign", false).statusCode()).isEqualTo(404);
            assertThat(f.children.speechCalls.get()).isGreaterThanOrEqualTo(1);
        } finally {
            f.close();
        }
    }

    @Test
    void stagedSourceIsDeletedWhenClockProbeFails() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.probeFailure = new IllegalStateException("fixture probe failure");
            HttpResponse<byte[]> failed = f.ask("probe-failure", false);
            assertThat(failed.statusCode()).isEqualTo(422);
            assertThat(new String(failed.body(), StandardCharsets.UTF_8)).contains("SOURCE_CLOCK_UNDETERMINED");
            assertStagedSourceWasRemoved(f);
        } finally {
            f.close();
        }
    }

    @Test
    void aRetryAfterSuccessReplaysTheStoredAnswerWithoutRunningTheModelsAndRightsAreRecheckedOnReplay() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            HttpResponse<byte[]> created = f.ask("replay-1", false);
            assertThat(created.statusCode()).as(new String(created.body())).isEqualTo(201);
            String outputId = (String) map(created).get("outputId");
            int speech = f.children.speechCalls.get();
            int vision = f.children.visionCalls.get();
            int answers = f.children.answerCalls.get();

            // The answering model is nondeterministic: a re-run would now produce different bytes. The ledger
            // replays the first registered answer instead of re-running anything.
            f.children.reply = "{\"claims\":[{\"text\":\"A different wording\",\"evidence\":[\"T0\"]}]}";
            HttpResponse<byte[]> replay = f.ask("replay-1", false);
            assertThat(replay.statusCode()).as(new String(replay.body())).isEqualTo(200);
            assertThat(map(replay)).containsEntry("replayed", true).containsEntry("outputId", outputId);
            assertThat(castMap(castMap(map(replay).get("document")).get("answer")).get("claims").toString())
                    .doesNotContain("A different wording");
            assertThat(f.children.speechCalls.get()).isEqualTo(speech);
            assertThat(f.children.visionCalls.get()).isEqualTo(vision);
            assertThat(f.children.answerCalls.get()).isEqualTo(answers);
            assertThat(f.registrations.get()).isEqualTo(1);

            // A different request under the same requestId is a conflict; nothing runs.
            f.question.set("a different question?");
            HttpResponse<byte[]> reused = f.ask("replay-1", false);
            assertThat(reused.statusCode()).isEqualTo(409);
            assertThat(new String(reused.body())).contains("GROUNDED_REQUEST_ID_REUSED");
            assertThat(f.children.answerCalls.get()).isEqualTo(answers);
            f.question.set("What does the speaker say and what is on screen?");

            // Rights are re-resolved on every call: a revoked source refuses even a replay.
            f.verdict.set(Verdict.REVOKED);
            HttpResponse<byte[]> revoked = f.ask("replay-1", false);
            assertThat(revoked.statusCode()).isEqualTo(403);
            assertThat(new String(revoked.body())).contains("RIGHTS_REVOKED");
            assertThat(f.children.answerCalls.get()).isEqualTo(answers);

            f.verdict.set(Verdict.ADMITTED);
            MediaArtifact registered = f.runtime.artifact(TENANT, PRINCIPAL, outputId).orElseThrow();
            var reboundLineage = new java.util.LinkedHashMap<>(registered.metadata());
            reboundLineage.put("sourceClockId", "another-source-clock");
            var rebound = new MediaArtifact(registered.tenantId(), registered.principalId(), registered.artifactId(),
                    registered.versionId(), registered.fileName(), registered.contentType(), registered.sizeBytes(),
                    registered.sha256(), registered.objectReference(), registered.classification(), registered.createdAt(),
                    registered.expiresAt(), reboundLineage);
            org.mockito.Mockito.doReturn(java.util.Optional.of(rebound)).when(f.store).artifact(TENANT, outputId);
            assertThat(f.get("/dev/v1/grounded-answers/" + outputId, PRINCIPAL).statusCode()).isEqualTo(404);
            var reboundReplay = f.ask("replay-1", false);
            assertThat(reboundReplay.statusCode()).isEqualTo(409);
            assertThat(new String(reboundReplay.body(), StandardCharsets.UTF_8)).contains("REQUEST_OUTPUT_UNAVAILABLE");
            assertThat(f.children.answerCalls.get()).isEqualTo(answers);
            assertThat(f.registrations.get()).isEqualTo(1);
        } finally {
            f.close();
        }
    }

    @Test
    void rightsMissingRevokedOrUnavailableRefuseBeforeAnyChildRunsOrAnythingIsRegistered() throws Exception {
        for (var entry : Map.of(Verdict.UNAVAILABLE, 503, Verdict.DENIED, 403, Verdict.REVOKED, 403,
                Verdict.STALE, 403, Verdict.MISMATCH, 403).entrySet()) {
            Fixture f = new Fixture(entry.getKey());
            try {
                HttpResponse<byte[]> refused = f.ask("rights-" + entry.getKey(), false);
                assertThat(refused.statusCode()).as(entry.getKey().name()).isEqualTo(entry.getValue());
                assertThat(new String(refused.body())).contains(entry.getKey() == Verdict.UNAVAILABLE
                        ? "RIGHTS_AUTHORITY_UNAVAILABLE" : "RIGHTS_" + entry.getKey().name());
                assertThat(f.children.documentIntelligenceCalls.get() + f.children.speechCalls.get()
                        + f.children.visionCalls.get() + f.children.answerCalls.get())
                        .isZero();
                assertThat(f.registrations.get()).isZero();
            } finally {
                f.close();
            }
        }
    }

    @Test
    void consentRevocationAfterVisionPreventsAnswerDispatchAndRegistration() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.afterVision = () -> f.children.sourceConsentCurrent = false;
            HttpResponse<byte[]> refused = f.ask("consent-revoked", false);
            assertThat(refused.statusCode()).isEqualTo(403);
            assertThat(new String(refused.body())).contains("SOURCE_AUTHORIZATION_DENIED");
            assertThat(f.children.answerCalls.get()).isZero();
            assertThat(f.registrations.get()).isZero();
        } finally {
            f.close();
        }
    }

    @Test
    void rightsRevokedWhileTheChildrenRanLeavesNoRegisteredEffect() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.afterVision = () -> f.verdict.set(Verdict.REVOKED);
            HttpResponse<byte[]> refused = f.ask("revoked-mid", false);
            assertThat(refused.statusCode()).isEqualTo(403);
            assertThat(new String(refused.body())).contains("RIGHTS_REVOKED");
            assertThat(f.children.answerCalls.get()).isEqualTo(1);
            assertThat(f.registrations.get()).isZero();
        } finally {
            f.close();
        }
    }

    @Test
    void aWrongClockOrStaleVersionChildIsRefusedWithoutAnyRegisteredAnswer() throws Exception {
        record Case(String name, java.util.function.BiConsumer<FixtureChildren, MediaDevGroundedClock.Pin> setup,
                    String code) { }
        List<Case> cases = List.of(
                new Case("stt-wrong-clock", (c, p) -> c.overrideStt(new MediaDevGroundedClock.Pin(
                        p.sourceArtifactVersionId(), p.sourceSha256(), "container-clock:someone-else",
                        p.containerStartMicros(), 1, 1_000_000L)), "SOURCE_CLOCK_MISMATCH"),
                new Case("vision-wrong-timebase", (c, p) -> c.overrideVision(new MediaDevGroundedClock.Pin(
                        p.sourceArtifactVersionId(), p.sourceSha256(), p.clockId(), p.containerStartMicros(), 1,
                        90_000L)), "SOURCE_CLOCK_MISMATCH"),
                new Case("stt-container-start-dropped", (c, p) -> c.overrideStt(new MediaDevGroundedClock.Pin(
                        p.sourceArtifactVersionId(), p.sourceSha256(), p.clockId(), p.containerStartMicros() + 40_000,
                        1, 1_000_000L)), "SOURCE_CLOCK_MISMATCH"),
                new Case("vision-stale-version", (c, p) -> c.overrideVision(new MediaDevGroundedClock.Pin(
                        "sha256:" + "cd".repeat(32), p.sourceSha256(), p.clockId(), p.containerStartMicros(), 1,
                        1_000_000L)), "STALE_CHILD_SOURCE_VERSION"),
                new Case("document-intelligence-stale-version", (c, p) -> c.overrideDocumentIntelligence(
                        new MediaDevGroundedClock.Pin("sha256:" + "cd".repeat(32), p.sourceSha256(), p.clockId(),
                                p.containerStartMicros(), 1, 1_000_000L)), "STALE_CHILD_SOURCE_VERSION"),
                new Case("document-intelligence-wrong-clock", (c, p) -> c.overrideDocumentIntelligence(
                        new MediaDevGroundedClock.Pin(p.sourceArtifactVersionId(), p.sourceSha256(),
                                "container-clock:someone-else", p.containerStartMicros(), 1, 1_000_000L)),
                        "SOURCE_CLOCK_MISMATCH"),
                new Case("stt-no-pin", (c, p) -> c.overrideStt(null), "SOURCE_CLOCK_MISMATCH"),
                new Case("stt-time-outside-the-clock", (c, p) -> c.sttSegmentStartMicros = 500_000_000L,
                        "SOURCE_CLOCK_MISMATCH"));
        for (Case scenario : cases) {
            Fixture f = new Fixture(Verdict.ADMITTED);
            try {
                scenario.setup().accept(f.children, fixtureClock().pin(f.source.versionId(), f.source.sha256()));
                HttpResponse<byte[]> refused = f.ask("clock-" + scenario.name(), false);
                assertThat(refused.statusCode()).as(scenario.name() + new String(refused.body())).isEqualTo(409);
                assertThat(new String(refused.body())).contains(scenario.code());
                assertThat(f.registrations.get()).as(scenario.name()).isZero();
                if (scenario.name().startsWith("document-intelligence-")) {
                    assertThat(f.children.speechCalls.get() + f.children.visionCalls.get()
                            + f.children.answerCalls.get())
                            .as("no local model is dispatched once DI binding fails").isZero();
                } else {
                    assertThat(f.children.answerCalls.get()).as("no answer model is called after child binding fails")
                            .isZero();
                }
                assertStagedSourceWasRemoved(f);
            } finally {
                f.close();
            }
        }
    }

    @Test
    void missingDocumentIntelligenceIsTypedUnavailableEvenWhenPartialIsAllowed() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.documentIntelligenceStatus = MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE;

            HttpResponse<byte[]> refused = f.ask("di-unavailable-partial", true);

            assertThat(refused.statusCode()).as(new String(refused.body())).isEqualTo(503);
            assertThat(new String(refused.body())).contains("GROUNDED_UNAVAILABLE", "DOCUMENT_INTELLIGENCE",
                    "UNAVAILABLE", "no local OCR fallback");
            assertThat(f.children.documentIntelligenceCalls.get()).isEqualTo(1);
            assertThat(f.children.speechCalls.get()).as("STT is not dispatched without DI").isZero();
            assertThat(f.children.visionCalls.get()).as("Vision is not dispatched without DI").isZero();
            assertThat(f.children.answerCalls.get()).as("the frame is never sent to the answerer without DI").isZero();
            assertThat(f.frameIndexCalls.get()).as("no frame-index ffprobe runs when DI is unavailable").isZero();
            assertThat(f.registrations.get()).isZero();
            assertStagedSourceWasRemoved(f);
        } finally {
            f.close();
        }
    }

    @Test
    void sceneTextOnlyBindsObservationsWithoutAnswerOrOtherChildrenAndRechecksRights() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.sampledCrops = List.of(new MediaDevGroundedAnswerRuntime.SceneTextFrame(
                    0, 0, "1/90000", 0, 640, 360, "a".repeat(64), "b".repeat(64)));
            var body = new java.util.LinkedHashMap<String, Object>(Map.of("requestId", "ocr-only",
                    "artifactId", f.source.artifactId(), "artifactVersionId", f.source.versionId(),
                    "question", "Read the scene", "sceneTextOnly", true));
            var result = f.post(body, PRINCIPAL);
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(castList(map(result).get("observations")).getFirst()).containsEntry("text", "GHATANA");
            assertThat(castList(map(result).get("frames")).getFirst()).containsEntry("cropSha256", "b".repeat(64));
            body.put("allowPartial", true);
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(400);
            body.remove("allowPartial");
            body.put("requestId", "ocr-revoked");
            f.children.afterRecognition = () -> f.verdict.set(Verdict.REVOKED);
            var revoked = f.post(body, PRINCIPAL);
            assertThat(revoked.statusCode()).isEqualTo(403);
            assertThat(new String(revoked.body())).doesNotContain("GHATANA", "cropSha256");
            assertThat(f.children.speechCalls.get() + f.children.visionCalls.get()
                    + f.children.answerCalls.get() + f.registrations.get()).isZero();
            assertStagedSourceWasRemoved(f);
        } finally {
            f.close();
        }
    }

    @Test
    void emptyCropMetadataRequiresCurrentOwnerRightsEvenAfterRecognition() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.documentIntelligenceItems = List.of();
            f.children.sampledCrops = List.of(new MediaDevGroundedAnswerRuntime.SceneTextFrame(
                    0, 0, "1/90000", 0, 640, 360, "a".repeat(64), "b".repeat(64)));
            var empty = f.ask("empty-readback", false);
            assertThat(empty.statusCode()).isEqualTo(422);
            var details = castMap(castMap(map(empty).get("error")).get("details"));
            var sceneText = castMap(details.get("sceneText"));
            assertThat(sceneText).containsEntry("artifactId", f.source.artifactId())
                    .containsEntry("artifactVersionId", f.source.versionId())
                    .containsEntry("sha256", f.source.sha256()).containsEntry("observationCount", 0)
                    .containsEntry("roi", "FULL_FRAME").containsEntry("requestId", "empty-readback");
            assertThat(castList(sceneText.get("frames")).getFirst()).containsOnlyKeys("ordinal", "pts", "ptsUs",
                    "timebase", "width", "height", "frameSha256", "cropSha256");
            f.children.afterRecognition = () -> f.verdict.set(Verdict.REVOKED);
            var revoked = f.ask("revoked-empty-readback", false);
            assertThat(revoked.statusCode()).isEqualTo(403);
            assertThat(new String(revoked.body())).contains("RIGHTS_REVOKED").doesNotContain("cropSha256", "sceneText");
            assertThat(f.registrations.get()).isZero();
            assertThat(f.children.answerCalls.get()).isZero();
        } finally {
            f.close();
        }
    }

    @Test
    void completedDocumentIntelligenceWithoutAcceptedTextRefusesBeforeLocalModels() throws Exception {
        Frame frame = new Frame(0, "1/90000", 640, 360, 0);
        Frame wrongDimensions = new Frame(0, "1/90000", 1280, 720, 0);
        Frame negativeOrdinal = new Frame(0, "1/90000", 640, 360, -1);
        List<Map.Entry<String, List<Item>>> scenarios = List.of(
                Map.entry("empty", List.of()),
                Map.entry("all-dropped", List.of(new Item("F0.BAD", Kind.FRAME_TEXT, 0, 0, frame,
                        new Box(600, 10, 100, 40), "outside-frame", "fixture-document-intelligence"))),
                Map.entry("wrong-dimensions", List.of(new Item("F0.DIM", Kind.FRAME_TEXT, 0, 0, wrongDimensions,
                        new Box(40, 40, 300, 50), "wrong-frame-size", "fixture-document-intelligence"))),
                Map.entry("negative-frame-ordinal", List.of(new Item("F0.ORD", Kind.FRAME_TEXT, 0, 0,
                        negativeOrdinal, new Box(40, 40, 300, 50), "invalid-frame-ordinal",
                        "fixture-document-intelligence"))),
                Map.entry("all-overlong", List.of(new Item("F0.LONG", Kind.FRAME_TEXT, 0, 0, frame,
                        new Box(40, 40, 300, 50), "x".repeat(MediaDevGroundedAnswerRuntime.MAX_SCENE_TEXT_CHARS + 1),
                        "fixture-document-intelligence"))));
        for (Map.Entry<String, List<Item>> scenario : scenarios) {
            Fixture f = new Fixture(Verdict.ADMITTED);
            try {
                f.children.documentIntelligenceItems = scenario.getValue();

                HttpResponse<byte[]> refused = f.ask("di-no-text-" + scenario.getKey(), false);

                assertThat(refused.statusCode()).as(scenario.getKey() + new String(refused.body())).isEqualTo(422);
                assertThat(new String(refused.body())).contains("GROUNDED_NO_EVIDENCE",
                        "NO_VALID_SCENE_TEXT_EVIDENCE", "DOCUMENT_INTELLIGENCE");
                Map<String, Object> error = castMap(map(refused).get("error"));
                List<Map<String, Object>> children = castList(castMap(error.get("details")).get("children"));
                int expectedDropped = scenario.getValue().isEmpty() ? 0 : 1;
                assertThat(children.getFirst()).containsEntry("droppedEvidenceItems", expectedDropped);
                assertThat(f.frameIndexCalls.get()).isEqualTo(scenario.getKey().equals("empty")
                        || scenario.getKey().equals("all-overlong") ? 0 : 1);
                assertThat(f.children.documentIntelligenceCalls.get()).isEqualTo(1);
                assertThat(f.children.speechCalls.get()).as("STT is not dispatched without accepted DI text").isZero();
                assertThat(f.children.visionCalls.get()).as("Vision is not dispatched without accepted DI text")
                        .isZero();
                assertThat(f.children.answerCalls.get()).as("no raw frame reaches the answerer without DI text")
                        .isZero();
                assertThat(f.registrations.get()).isZero();
                assertStagedSourceWasRemoved(f);
            } finally {
                f.close();
            }
        }
    }

    @Test
    void documentIntelligenceFrameTimestampAndTimebaseMustMatchSourceBeforeLocalModels() throws Exception {
        Frame wrongPts = new Frame(9_000, "1/90000", 640, 360, 0);
        Frame wrongTimebase = new Frame(0, "1/1000", 640, 360, 0);
        Frame validFrame = new Frame(0, "1/90000", 640, 360, 0);
        List<Map.Entry<String, Item>> scenarios = List.of(
                Map.entry("wrong-pts", new Item("F0.PTS", Kind.FRAME_TEXT, 0, 0, wrongPts,
                        new Box(40, 40, 300, 50), "GHATANA", "fixture-document-intelligence")),
                Map.entry("inconsistent-start-end", new Item("F0.RANGE", Kind.FRAME_TEXT, 0, 1, validFrame,
                        new Box(40, 40, 300, 50), "GHATANA", "fixture-document-intelligence")),
                Map.entry("wrong-timebase", new Item("F0.TB", Kind.FRAME_TEXT, 0, 0, wrongTimebase,
                        new Box(40, 40, 300, 50), "GHATANA", "fixture-document-intelligence")));
        for (Map.Entry<String, Item> scenario : scenarios) {
            Fixture f = new Fixture(Verdict.ADMITTED);
            try {
                f.children.documentIntelligenceItems = List.of(scenario.getValue());

                HttpResponse<byte[]> refused = f.ask("di-frame-clock-" + scenario.getKey(), false);

                assertThat(refused.statusCode()).as(scenario.getKey() + new String(refused.body())).isEqualTo(409);
                assertThat(new String(refused.body())).contains("SOURCE_CLOCK_MISMATCH");
                assertThat(f.children.documentIntelligenceCalls.get()).isEqualTo(1);
                assertThat(f.children.speechCalls.get()).as("STT is not dispatched on DI frame clock mismatch")
                        .isZero();
                assertThat(f.children.visionCalls.get()).as("Vision is not dispatched on DI frame clock mismatch")
                        .isZero();
                assertThat(f.children.answerCalls.get()).isZero();
                assertThat(f.registrations.get()).isZero();
                assertStagedSourceWasRemoved(f);
            } finally {
                f.close();
            }
        }
    }

    @Test
    void documentIntelligenceFrameMustNameAnOrdinalWithTheSameDecodedPts() throws Exception {
        Frame unlistedPts = new Frame(9_000, "1/90000", 640, 360, 0);
        Frame wrongOrdinal = new Frame(0, "1/90000", 640, 360, 1);
        List<Map.Entry<String, Item>> scenarios = List.of(
                Map.entry("internally-consistent-unlisted-pts", new Item("T0", Kind.FRAME_TEXT, 100_000, 100_000,
                        unlistedPts, new Box(40, 40, 300, 50), "GHATANA", "fixture-document-intelligence")),
                Map.entry("wrong-ordinal", new Item("T0", Kind.FRAME_TEXT, 0, 0, wrongOrdinal,
                        new Box(40, 40, 300, 50), "GHATANA", "fixture-document-intelligence")));
        for (Map.Entry<String, Item> scenario : scenarios) {
            Fixture f = new Fixture(Verdict.ADMITTED);
            try {
                f.children.documentIntelligenceItems = List.of(scenario.getValue());

                HttpResponse<byte[]> refused = f.ask("di-frame-membership-" + scenario.getKey(), false);

                assertThat(refused.statusCode()).as(scenario.getKey() + new String(refused.body())).isEqualTo(409);
                assertThat(new String(refused.body())).contains("SOURCE_CLOCK_MISMATCH");
                assertThat(f.frameIndexCalls.get()).isEqualTo(1);
                assertThat(f.children.speechCalls.get()).isZero();
                assertThat(f.children.visionCalls.get()).isZero();
                assertThat(f.children.answerCalls.get()).isZero();
                assertThat(f.registrations.get()).isZero();
                assertStagedSourceWasRemoved(f);
            } finally {
                f.close();
            }
        }
    }

    @Test
    void unavailableSourceFrameIndexRefusesBeforeLocalModels() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.indexedFramePts = new long[0];

            HttpResponse<byte[]> refused = f.ask("empty-source-frame-index", false);

            assertThat(refused.statusCode()).as(new String(refused.body())).isEqualTo(422);
            assertThat(new String(refused.body())).contains("SOURCE_FRAME_INDEX_UNAVAILABLE");
            assertThat(f.frameIndexCalls.get()).isEqualTo(1);
            assertThat(f.children.speechCalls.get()).isZero();
            assertThat(f.children.visionCalls.get()).isZero();
            assertThat(f.children.answerCalls.get()).isZero();
            assertThat(f.registrations.get()).isZero();
            assertStagedSourceWasRemoved(f);
        } finally {
            f.close();
        }
    }

    @Test
    void documentIntelligenceRowsAreCappedAndRawIdsCannotCollideWithTranscriptIds() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            Frame frame = new Frame(0, "1/90000", 640, 360, 0);
            List<Item> items = new ArrayList<>();
            for (int i = 0; i <= MediaDevGroundedAnswerRuntime.MAX_SCENE_TEXT_ITEMS; i++) {
                items.add(new Item("T0", Kind.FRAME_TEXT, 0, 0, frame, new Box(40, 40, 300, 50), "GHATANA",
                        "fixture-document-intelligence"));
            }
            f.children.documentIntelligenceItems = items;
            f.children.reply = "{\"claims\":[{\"text\":\"The speech says hello\",\"evidence\":[\"T0\"]},"
                    + "{\"text\":\"The screen text is visible\",\"evidence\":[\"D0\"]}]}";

            HttpResponse<byte[]> created = f.ask("di-item-cap", false);

            assertThat(created.statusCode()).as(new String(created.body())).isEqualTo(201);
            Map<String, Object> document = castMap(map(created).get("document"));
            List<Map<String, Object>> evidence = castList(document.get("evidence"));
            List<String> ids = evidence.stream().map(item -> (String) item.get("evidenceId")).toList();
            assertThat(ids).hasSize(MediaDevGroundedAnswerRuntime.MAX_SCENE_TEXT_ITEMS + 2)
                    .doesNotHaveDuplicates()
                    .contains("T0", "D0", "D4999");
            List<Map<String, Object>> children = castList(document.get("children"));
            assertThat(children.get(2)).containsEntry("evidenceCount",
                    MediaDevGroundedAnswerRuntime.MAX_SCENE_TEXT_ITEMS)
                    .containsEntry("droppedEvidenceItems", 1);
            assertThat(document).containsEntry("droppedEvidenceItems", 2);
            assertThat(f.registrations.get()).isEqualTo(1);
        } finally {
            f.close();
        }
    }

    @Test
    void aFailedChildGivesATypedFailureByDefaultAndAPartialAnswerOnlyOnExplicitRequest() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.sttStatus = MediaDevGroundedAnswerRuntime.ChildStatus.FAILED;
            HttpResponse<byte[]> failed = f.ask("child-failed", false);
            assertThat(failed.statusCode()).isEqualTo(502);
            Map<String, Object> error = map(failed);
            assertThat(error.toString()).contains("GROUNDED_CHILD_FAILED", "STT", "FAILED", "DOCUMENT_INTELLIGENCE");
            assertThat(f.registrations.get()).isZero();
            assertThat(f.children.answerCalls.get()).isZero();

            HttpResponse<byte[]> partial = f.ask("child-partial", true);
            assertThat(partial.statusCode()).as(new String(partial.body())).isEqualTo(201);
            Map<String, Object> document = castMap(map(partial).get("document"));
            assertThat(document).containsEntry("evidenceCompleteness", "PARTIAL");
            assertThat(castList(document.get("children")).get(0)).containsEntry("status", "FAILED")
                    .containsEntry("evidenceCount", 0);
            // The failed child's evidence is never invented: no transcript evidence exists.
            assertThat(castList(document.get("evidence")).stream().map(e -> e.get("kind")))
                    .doesNotContain("TRANSCRIPT_SEGMENT");

            // Vision failing leaves nothing to answer from: even a partial request gets a typed refusal.
            f.children.sttStatus = MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED;
            f.children.visionStatus = MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE;
            HttpResponse<byte[]> noVision = f.ask("child-no-vision", true);
            assertThat(noVision.statusCode()).isEqualTo(422);
            assertThat(new String(noVision.body())).contains("GROUNDED_NO_EVIDENCE");
        } finally {
            f.close();
        }
    }

    @Test
    void anUnavailableOrTimedOutChildIsATypedOutageNeverAFailureOrSuccessAndTheRetryRunsOnce() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            // Nothing ran for the speech child: UNAVAILABLE (503), not a generic 502 failure.
            f.children.sttStatus = MediaDevGroundedAnswerRuntime.ChildStatus.UNAVAILABLE;
            HttpResponse<byte[]> unavailable = f.ask("outage-unavailable", false);
            assertThat(unavailable.statusCode()).as(new String(unavailable.body())).isEqualTo(503);
            assertThat(new String(unavailable.body())).contains("GROUNDED_UNAVAILABLE", "\"outcome\":\"UNAVAILABLE\"",
                    "\"fallback\":\"NONE\"");
            assertThat(f.registrations.get()).isZero();
            assertThat(f.children.answerCalls.get()).as("no model is asked once an evidence child is down").isZero();

            // A child that exceeded its deadline: TIMEOUT (504) with nothing registered.
            f.children.sttStatus = MediaDevGroundedAnswerRuntime.ChildStatus.TIMED_OUT;
            HttpResponse<byte[]> timedOut = f.ask("outage-timeout", false);
            assertThat(timedOut.statusCode()).as(new String(timedOut.body())).isEqualTo(504);
            assertThat(new String(timedOut.body())).contains("GROUNDED_TIMEOUT", "\"outcome\":\"TIMEOUT\"");
            assertThat(f.registrations.get()).isZero();

            // Recovery: the same requestIds now run exactly once each, and a repeat replays instead of re-running.
            f.children.sttStatus = MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED;
            HttpResponse<byte[]> recovered = f.ask("outage-unavailable", false);
            assertThat(recovered.statusCode()).as(new String(recovered.body())).isEqualTo(201);
            int speechCalls = f.children.speechCalls.get();
            HttpResponse<byte[]> replay = f.ask("outage-unavailable", false);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(f.children.speechCalls.get()).as("a replay does not run the children again").isEqualTo(speechCalls);
            assertThat(f.registrations.get()).isEqualTo(1);
        } finally {
            f.close();
        }
    }

    @Test
    void anUnknownChildOutcomeOrALostAnswererIsOutcomeUnknownWithNothingRegisteredAndRetryResumes() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.visionStatus = MediaDevGroundedAnswerRuntime.ChildStatus.OUTCOME_UNKNOWN;
            HttpResponse<byte[]> unknownChild = f.ask("unknown-1", true);
            assertThat(unknownChild.statusCode()).isEqualTo(503);
            assertThat(new String(unknownChild.body())).contains("GROUNDED_OUTCOME_UNKNOWN");
            f.children.visionStatus = MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED;

            f.children.answerFailure = new MediaDevGroundedAnswerRuntime.GroundedRefusedException(503,
                    "GROUNDED_OUTCOME_UNKNOWN", "sidecar lost");
            HttpResponse<byte[]> lost = f.ask("unknown-2", false);
            assertThat(lost.statusCode()).isEqualTo(503);
            assertThat(new String(lost.body())).contains("GROUNDED_OUTCOME_UNKNOWN");
            assertThat(f.registrations.get()).isZero();

            // The sidecar is back: the same requestId resumes and registers exactly once.
            f.children.answerFailure = null;
            assertThat(f.ask("unknown-2", false).statusCode()).isEqualTo(201);
            assertThat(f.registrations.get()).isEqualTo(1);
        } finally {
            f.close();
        }
    }

    @Test
    void aHallucinatedCitationIsFlaggedAndNeverPresentedAsGrounded() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.reply = "{\"claims\":[{\"text\":\"The speaker is the CEO\",\"evidence\":[\"T42\"]},"
                    + "{\"text\":\"Uncited statement\",\"evidence\":[]}]}";
            HttpResponse<byte[]> created = f.ask("halluc-1", false);
            assertThat(created.statusCode()).isEqualTo(201);
            Map<String, Object> answer = castMap(castMap(map(created).get("document")).get("answer"));
            assertThat(answer).containsEntry("status", "UNGROUNDED");
            assertThat(castList(answer.get("claims"))).isEmpty();
            List<Map<String, Object>> flagged = castList(answer.get("flaggedClaims"));
            assertThat(flagged).hasSize(2);
            assertThat(flagged.get(0)).containsEntry("status", "NOT_GROUNDED");
            assertThat(flagged.get(0).get("flags").toString()).contains("UNKNOWN_EVIDENCE_ID:T42");
            assertThat(flagged.get(1).get("flags").toString()).contains("UNCITED");
            assertThat(castMap(map(created).get("lineage"))).containsEntry("answerStatus", "UNGROUNDED");
        } finally {
            f.close();
        }
    }

    @Test
    void invalidSourcesAndFieldsAreTypedRefusals() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            MediaArtifact image = f.upload("scene.png", "image/png", new byte[] {1, 2, 3, 4});
            HttpResponse<byte[]> format = f.post(Map.of("requestId", "fmt-1", "artifactId", image.artifactId(),
                    "artifactVersionId", image.versionId(), "question", "What?"), PRINCIPAL);
            assertThat(format.statusCode()).isEqualTo(422);
            assertThat(new String(format.body())).contains("SOURCE_FORMAT_NOT_SUPPORTED");
            f.probeFailure = new MediaDevGroundedClock.ClockBindingException("SOURCE_CLOCK_UNDETERMINED", "x");
            HttpResponse<byte[]> clock = f.ask("clk-1", false);
            assertThat(clock.statusCode()).isEqualTo(422);
            assertThat(new String(clock.body())).contains("SOURCE_CLOCK_UNDETERMINED");
            assertThat(f.post(Map.of("requestId", "x1", "artifactId", f.source.artifactId(),
                    "artifactVersionId", f.source.versionId(), "question", "q", "extra", 1), PRINCIPAL)
                    .statusCode()).isEqualTo(400);
            assertThat(f.post(Map.of("requestId", "x2", "artifactId", f.source.artifactId(),
                    "artifactVersionId", "sha256:" + "00".repeat(32), "question", "q"), PRINCIPAL).statusCode())
                    .isEqualTo(404);
            assertThat(f.children.speechCalls.get()).isZero();
            assertThat(f.registrations.get()).isZero();
        } finally {
            f.close();
        }
    }

    @Test
    void aFailingRegistrarSurfacesATypedFailureAndRetryResumes() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.failRegistration.set(true);
            HttpResponse<byte[]> failed = f.ask("reg-1", false);
            assertThat(failed.statusCode()).isEqualTo(502);
            assertThat(new String(failed.body())).contains("GROUNDED_OUTPUT_REGISTRATION_FAILED");
            f.failRegistration.set(false);
            assertThat(f.ask("reg-1", false).statusCode()).isEqualTo(201);
        } finally {
            f.close();
        }
    }

    @Test
    void routeAndPermissionContractIsDevOnlyAndNotInTheCanonicalManifest() {
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", "/dev/v1/grounded-answers"))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_WRITE);
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", "/dev/v1/grounded-answers/abc"))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_READ);
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", "/dev/v1/grounded-answers/status"))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_READ);
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("DELETE", "/dev/v1/grounded-answers/abc")).isNull();
    }

    // ---------------- fixtures ----------------

    private static MediaDevGroundedClock fixtureClock() {
        return new MediaDevGroundedClock("container-clock:fixture", 0L, 10_000_000L,
                new MediaDevGroundedClock.Stream(0, 1, 90_000, 0, 0, 640, 360, 0),
                new MediaDevGroundedClock.Stream(1, 1, 48_000, 144_000, 3_000_000L, 0, 0, 48_000));
    }

    private static Item transcript(String id, long startMicros, String text) {
        return new Item(id, Kind.TRANSCRIPT_SEGMENT, startMicros, startMicros + 500_000L, null, null, text, "fixture");
    }

    @Test
    void excerptsQuoteOnlyRequestedBoundObservationsWithoutInventingRelations() {
        var clock = fixtureClock();
        var frame = new Frame(90_000, "1/90000", 640, 360, 24);
        var items = List.of(transcript("T0", 3_000_000, "spoken words"),
                new Item("F0", Kind.FRAME, 1_000_000, 1_000_000, frame, null, "a scene", "vision"),
                new Item("D0", Kind.FRAME_TEXT, 1_000_000, 1_000_000, frame,
                        new Box(1, 1, 20, 20), "VISIBLE TEXT", "di"),
                new Item("bad", Kind.FRAME, 2_000_000, 2_000_000, frame, null, "wrong PTS", "vision"));
        var excerpts = MediaDevGroundedEvidence.excerpts(List.of(MediaDevGroundedAnswerRuntime.ExcerptModality.SCREEN,
                MediaDevGroundedAnswerRuntime.ExcerptModality.SPEECH), items, clock);
        assertThat(excerpts.offeredIds()).containsExactly("D0", "T0");
        assertThat(excerpts.answer().claims()).extracting(MediaDevGroundedEvidence.Claim::text)
                .containsExactly("On-screen OCR at 1 s: VISIBLE TEXT", "Speech transcript at 3–3.5 s: spoken words");
        assertThat(excerpts.answer().modelClaimCount()).isZero();
        var invalid = MediaDevGroundedEvidence.excerpts(List.of(MediaDevGroundedAnswerRuntime.ExcerptModality.FRAME),
                List.of(items.get(3)), clock);
        assertThat(invalid.answer().status()).isEqualTo("UNGROUNDED");
    }

    @Test
    void excerptsDiscloseMissingModalitiesAndRejectDuplicateOrUnboundEvidence() {
        var clock = fixtureClock();
        var frame = new Frame(90_000, "1/90000", 640, 360, 24);
        var items = List.of(transcript("duplicate", 3_000_000, "first"),
                transcript("duplicate", 4_000_000, "second"),
                transcript("too-early", 1_000_000, "before audio"),
                new Item("F0", Kind.FRAME, 1_000_000, 1_000_000, frame, null, "a scene", "vision"),
                new Item("D0", Kind.FRAME_TEXT, 1_000_000, 1_000_000, frame,
                        new Box(Double.NaN, 1, 20, 20), "invalid box", "di"));
        var result = MediaDevGroundedEvidence.excerpts(List.of(MediaDevGroundedAnswerRuntime.ExcerptModality.SPEECH,
                MediaDevGroundedAnswerRuntime.ExcerptModality.FRAME,
                MediaDevGroundedAnswerRuntime.ExcerptModality.SCREEN), items, clock);
        assertThat(result.answer().status()).isEqualTo("PARTIALLY_GROUNDED");
        assertThat(result.offeredIds()).containsExactly("F0");
        assertThat(result.missingModalities()).containsExactly(MediaDevGroundedAnswerRuntime.ExcerptModality.SPEECH,
                MediaDevGroundedAnswerRuntime.ExcerptModality.SCREEN);
    }

    @Test
    void corroboratedExcerptsRequireDifferentModalitiesAtTheSameSourceTime() {
        var clock = fixtureClock();
        var atThree = new Frame(270_000, "1/90000", 640, 360, 72);
        var atOne = new Frame(90_000, "1/90000", 640, 360, 24);
        var box = new Box(1, 1, 20, 20);
        var items = List.of(transcript("T0", 3_000_000, "the silver bicycle moves"),
                new Item("F0", Kind.FRAME, 3_000_000, 3_000_000, atThree, null, "silver bicycle", "vision"),
                new Item("D0", Kind.FRAME_TEXT, 3_000_000, 3_000_000, atThree, box, "SILVER BICYCLE", "di"),
                new Item("F1", Kind.FRAME, 1_000_000, 1_000_000, atOne, null, "silver bicycle", "vision"),
                new Item("D1", Kind.FRAME_TEXT, 1_000_000, 1_000_000, atOne, box, "the image", "di"));
        var result = MediaDevGroundedEvidence.excerpts(List.of(MediaDevGroundedAnswerRuntime.ExcerptModality.SPEECH,
                MediaDevGroundedAnswerRuntime.ExcerptModality.FRAME, MediaDevGroundedAnswerRuntime.ExcerptModality.SCREEN),
                items, clock, true);
        assertThat(result.answer().status()).isEqualTo("GROUNDED");
        assertThat(result.offeredIds()).containsExactly("T0", "F0", "D0");
        assertThat(result.corroboration().get("T0")).contains("F0", "D0");
        assertThat(result.corroboration()).doesNotContainKeys("F1", "D1");

        var missing = MediaDevGroundedEvidence.excerpts(List.of(MediaDevGroundedAnswerRuntime.ExcerptModality.SPEECH,
                MediaDevGroundedAnswerRuntime.ExcerptModality.SCREEN), List.of(items.get(0), items.get(3), items.get(4)), clock, true);
        assertThat(missing.answer().status()).isEqualTo("UNGROUNDED");
        assertThat(missing.missingModalities()).containsExactly(MediaDevGroundedAnswerRuntime.ExcerptModality.SPEECH,
                MediaDevGroundedAnswerRuntime.ExcerptModality.SCREEN);
    }

    @Test
    void explicitExcerptModeReplaysWithoutAnswerModelAndBindsModalities() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.documentIntelligenceItems = List.of(new Item("D0", Kind.FRAME_TEXT, 0, 0,
                    new Frame(0, "1/90000", 640, 360, 0), new Box(40, 40, 300, 50), "GHATANA", "fixture-di"));
            var body = new java.util.LinkedHashMap<String, Object>(Map.of("requestId", "excerpt-1",
                    "artifactId", f.source.artifactId(), "artifactVersionId", f.source.versionId(),
                    "question", "Quote the observed speech and screen text", "excerptModalities", List.of("SPEECH", "SCREEN")));
            var created = f.post(body, PRINCIPAL);
            assertThat(created.statusCode()).as(new String(created.body())).isEqualTo(201);
            var document = castMap(map(created).get("document"));
            assertThat(castMap(document.get("answerModel"))).containsEntry("execution", "DETERMINISTIC");
            assertThat(castList(castMap(document.get("answer")).get("claims"))).hasSize(2);
            assertThat(f.children.answerCalls.get()).isZero();
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(200);
            body.put("excerptModalities", List.of("FRAME"));
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(409);
            body.put("excerptModalities", List.of("SPEECH", "SPEECH"));
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(400);
            assertThat(f.children.answerCalls.get()).isZero();
        } finally { f.close(); }
    }

    @Test
    void ownedCompletedEvidenceCanBeExcerptedWithoutRepeatingChildren() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            f.children.documentIntelligenceItems = List.of(new Item("D0", Kind.FRAME_TEXT, 0, 0,
                    new Frame(0, "1/90000", 640, 360, 0), new Box(40, 40, 300, 50), "GHATANA", "fixture-di"));
            var original = f.ask("original-evidence", false);
            assertThat(original.statusCode()).as(new String(original.body())).isEqualTo(201);
            var output = castMap(map(original).get("artifact"));
            var ref = Map.of("artifactId", output.get("artifactId"), "artifactVersionId", output.get("artifactVersionId"),
                    "sha256", output.get("sha256"));
            var body = new java.util.LinkedHashMap<String, Object>(Map.of("requestId", "reuse-evidence",
                    "artifactId", f.source.artifactId(), "artifactVersionId", f.source.versionId(),
                    "question", "Quote the observed modalities", "excerptModalities", List.of("SPEECH", "FRAME", "SCREEN"),
                    "excerptSource", ref));
            int speech = f.children.speechCalls.get(), vision = f.children.visionCalls.get();
            int di = f.children.documentIntelligenceCalls.get(), answer = f.children.answerCalls.get();
            var created = f.post(body, PRINCIPAL);
            assertThat(created.statusCode()).as(new String(created.body())).isEqualTo(201);
            var view = map(created);
            assertThat(castMap(view.get("lineage"))).containsEntry("excerptSource", ref);
            assertThat(castMap(view.get("document"))).containsEntry("excerptSource", ref);
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(200);
            assertThat(f.get("/dev/v1/grounded-answers/" + view.get("outputId"), PRINCIPAL).statusCode()).isEqualTo(200);
            body.put("requestId", "reuse-corroborated-evidence");
            body.put("excerptContract", "source-excerpts-v2");
            var v2 = f.post(body, PRINCIPAL);
            assertThat(v2.statusCode()).as(new String(v2.body())).isEqualTo(201);
            var v2View = map(v2);
            assertThat(castMap(v2View.get("document"))).containsEntry("excerptContract", "source-excerpts-v2");
            assertThat(castMap(castMap(v2View.get("document")).get("claims")))
                    .containsEntry("quality", "NONE").containsEntry("confidenceCalibration", "UNCALIBRATED")
                    .containsEntry("confidenceScoreAvailable", false);
            assertThat(castMap(v2View.get("lineage"))).containsEntry("excerptContract", "source-excerpts-v2");
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(200);
            body.put("excerptContract", "unknown");
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(400);
            body.remove("excerptContract");
            body.put("requestId", "wrong-frame-index");
            f.indexedFramePts = new long[] { 1 };
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(409);
            f.indexedFramePts = new long[] { 0 };
            body.put("requestId", "wrong-evidence-digest");
            body.put("excerptSource", Map.of("artifactId", output.get("artifactId"),
                    "artifactVersionId", output.get("artifactVersionId"), "sha256", "0".repeat(64)));
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(409);
            f.verdict.set(Verdict.REVOKED);
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(403);
            assertThat(f.children.speechCalls.get()).isEqualTo(speech);
            assertThat(f.children.visionCalls.get()).isEqualTo(vision);
            assertThat(f.children.documentIntelligenceCalls.get()).isEqualTo(di);
            assertThat(f.children.answerCalls.get()).isEqualTo(answer);
        } finally { f.close(); }
    }

    @Test
    void guidedExcerptsReuseOnlyBoundSpeechAndExecuteNewVisualChildren() throws Exception {
        Fixture f = new Fixture(Verdict.ADMITTED);
        try {
            var original = f.ask("guided-original", false);
            assertThat(original.statusCode()).as(new String(original.body())).isEqualTo(201);
            var output = castMap(map(original).get("artifact"));
            var ref = Map.of("artifactId", output.get("artifactId"), "artifactVersionId", output.get("artifactVersionId"),
                    "sha256", output.get("sha256"));
            f.indexedFramePts = new long[] {0, 315000, 360000, 405000};
            f.children.guidedFixturePts = f.indexedFramePts;
            var body = new java.util.LinkedHashMap<String, Object>(Map.of("requestId", "guided-new",
                    "artifactId", f.source.artifactId(), "artifactVersionId", f.source.versionId(),
                    "question", "Quote speech and visual observations", "excerptModalities", List.of("SPEECH", "FRAME", "SCREEN"),
                    "excerptSource", ref, "excerptContract", "speech-guided-excerpts-v1"));
            int speech = f.children.speechCalls.get(), vision = f.children.visionCalls.get();
            int di = f.children.documentIntelligenceCalls.get();
            var result = f.post(body, PRINCIPAL);
            assertThat(result.statusCode()).as(new String(result.body())).isEqualTo(201);
            var view = map(result);
            var document = castMap(view.get("document"));
            assertThat(castMap(document.get("claims"))).containsEntry("confidenceCalibration", "UNCALIBRATED")
                    .containsEntry("confidenceScoreAvailable", false);
            var sampling = castMap(document.get("speechGuidedSampling"));
            assertThat(sampling).containsEntry("speechExecution", "REUSED_VERIFIED_RESULT").containsEntry("speechSource", ref);
            assertThat(castMap(view.get("lineage"))).containsEntry("speechGuidedSampling", sampling).containsEntry("excerptSource", ref);
            assertThat(f.children.observedGuidedFrames).containsExactly(new MediaDevGroundedSpeechFrames.Selection(2, 360000));
            assertThat(f.children.speechCalls.get()).isEqualTo(speech);
            assertThat(f.children.visionCalls.get()).isEqualTo(vision + 1);
            assertThat(f.children.documentIntelligenceCalls.get()).isEqualTo(di + 1);
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(200);
            body.put("requestId", "guided-wrong-language");
            body.put("language", "fr");
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(409);
            body.remove("language");
            body.put("requestId", "guided-invalid-pts");
            f.indexedFramePts = new long[] {0};
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(422);
            f.verdict.set(Verdict.REVOKED);
            assertThat(f.post(body, PRINCIPAL).statusCode()).isEqualTo(403);
            assertThat(f.children.speechCalls.get()).isEqualTo(speech);
        } finally { f.close(); }
    }

    /** FIXTURE children: controlled child results; external DI inference is not simulated as journey evidence. */
    private static final class FixtureChildren implements MediaDevGroundedAnswerRuntime.Children {
        boolean sourceConsentCurrent = true;
        @Override public void revalidateSource(com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact,
                com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal) {
            if (!sourceConsentCurrent) throw new MediaDevGroundedAnswerRuntime.GroundedRefusedException(
                    403, "SOURCE_AUTHORIZATION_DENIED", "consent revoked");
        }
        final AtomicInteger documentIntelligenceCalls = new AtomicInteger();
        final AtomicInteger speechCalls = new AtomicInteger();
        final AtomicInteger visionCalls = new AtomicInteger();
        final AtomicInteger answerCalls = new AtomicInteger();
        MediaDevGroundedAnswerRuntime.ChildStatus documentIntelligenceStatus =
                MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED;
        MediaDevGroundedAnswerRuntime.ChildStatus sttStatus = MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED;
        MediaDevGroundedAnswerRuntime.ChildStatus visionStatus = MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED;
        MediaDevGroundedClock.Pin documentIntelligencePin;
        MediaDevGroundedClock.Pin sttPin;
        MediaDevGroundedClock.Pin visionPin;
        boolean documentIntelligenceOverridden;
        boolean sttOverridden;
        boolean visionOverridden;
        List<Item> documentIntelligenceItems;
        void overrideDocumentIntelligence(MediaDevGroundedClock.Pin pin) {
            documentIntelligencePin = pin;
            documentIntelligenceOverridden = true;
        }
        void overrideStt(MediaDevGroundedClock.Pin pin) { sttPin = pin; sttOverridden = true; }
        void overrideVision(MediaDevGroundedClock.Pin pin) { visionPin = pin; visionOverridden = true; }
        long sttSegmentStartMicros = 3_500_000L;
        Runnable afterVision = () -> { };
        Runnable afterRecognition = () -> { };
        List<MediaDevGroundedAnswerRuntime.SceneTextFrame> sampledCrops = List.of();
        long[] guidedFixturePts = {0};
        List<MediaDevGroundedSpeechFrames.Selection> observedGuidedFrames = List.of();
        RuntimeException answerFailure;
        String reply = "{\"claims\":[{\"text\":\"The speaker greets the viewer\",\"evidence\":[\"T0\"]},"
                + "{\"text\":\"The screen shows GHATANA\",\"evidence\":[\"D0\",\"F0\"]}]}";

        @Override public MediaDevGroundedAnswerRuntime.ChildResult documentIntelligence(
                MediaDevGroundedAnswerRuntime.Source source, MediaDevGroundedClock clock,
                MediaDevGroundedClock.Pin pin) {
            documentIntelligenceCalls.incrementAndGet();
            if (!documentIntelligenceOverridden) documentIntelligencePin = pin;
            if (documentIntelligenceStatus != MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("DOCUMENT_INTELLIGENCE",
                        documentIntelligenceStatus, "FIXTURE_" + documentIntelligenceStatus);
            }
            var guided = source.guidedFrames(guidedFixturePts);
            if (guided != null) observedGuidedFrames = guided;
            var selected = guided == null ? new MediaDevGroundedSpeechFrames.Selection(0, 0) : guided.getFirst();
            Frame frame = new Frame(selected.pts(), "1/90000", 640, 360, selected.ordinal());
            long micros = MediaDevGroundedClock.ticksToMicros(selected.pts(), 1, 90000);
            List<Item> items = documentIntelligenceItems == null
                    ? List.of(new Item("T0", Kind.FRAME_TEXT, micros, micros, frame,
                            new Box(40, 40, 300, 50), "GHATANA", "fixture-document-intelligence"))
                    : documentIntelligenceItems;
            afterRecognition.run();
            return new MediaDevGroundedAnswerRuntime.ChildResult("DOCUMENT_INTELLIGENCE",
                    documentIntelligenceStatus, documentIntelligencePin, items,
                    Map.of("id", "fixture-document-intelligence"), "", 0, null, sampledCrops);
        }

        @Override public MediaDevGroundedAnswerRuntime.ChildResult speech(MediaDevGroundedAnswerRuntime.Source source,
                MediaDevGroundedClock clock, MediaDevGroundedClock.Pin pin, String language) {
            speechCalls.incrementAndGet();
            if (!sttOverridden) sttPin = pin;
            if (sttStatus != MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED) {
                return MediaDevGroundedAnswerRuntime.ChildResult.failed("STT", sttStatus, "FIXTURE_" + sttStatus);
            }
            return new MediaDevGroundedAnswerRuntime.ChildResult("STT", sttStatus, sttPin,
                    List.of(new Item("T0", Kind.TRANSCRIPT_SEGMENT, sttSegmentStartMicros, sttSegmentStartMicros + 1_000_000L,
                            null, null, "hello and welcome", "fixture-stt")),
                    Map.of("id", "fixture-stt", "language", language), "", 0, null);
        }

        @Override public MediaDevGroundedAnswerRuntime.ChildResult vision(MediaDevGroundedAnswerRuntime.Source source,
                MediaDevGroundedClock clock, MediaDevGroundedClock.Pin pin) {
            visionCalls.incrementAndGet();
            if (!visionOverridden) visionPin = pin;
            try {
                if (visionStatus != MediaDevGroundedAnswerRuntime.ChildStatus.COMPLETED) {
                    return MediaDevGroundedAnswerRuntime.ChildResult.failed("VISION", visionStatus,
                            "FIXTURE_" + visionStatus);
                }
                var guided = source.guidedFrames(guidedFixturePts);
                var selected = guided == null ? new MediaDevGroundedSpeechFrames.Selection(0, 0) : guided.getFirst();
                long micros = MediaDevGroundedClock.ticksToMicros(selected.pts(), 1, 90000);
                Frame frame = new Frame(selected.pts(), "1/90000", 640, 360, selected.ordinal());
                return new MediaDevGroundedAnswerRuntime.ChildResult("VISION", visionStatus, visionPin, List.of(
                        new Item("F0", Kind.FRAME, micros, micros, frame, null, "a title card", "fixture-vision"),
                        new Item("F0.O0", Kind.FRAME_OBJECT, micros, micros, frame, new Box(500, 300, 400, 100),
                                "a box that leaves the frame", "fixture-vision")),
                        Map.of("id", "fixture-vision"), "", 0, new byte[] {1});
            } finally {
                afterVision.run();
            }
        }

        @Override public MediaDevGroundedAnswerRuntime.Answered answer(byte[] framePng, String prompt,
                Map<String, List<String>> evidenceGroups) {
            answerCalls.incrementAndGet();
            if (answerFailure != null) throw answerFailure;
            return new MediaDevGroundedAnswerRuntime.Answered(reply, Map.of("id", "fixture-qwen"));
        }

        @Override public Map<String, Object> status() { return Map.of("fixture", true); }
    }

    private static final class Fixture {
        final MediaRuntime runtime;
        final LocalMediaRuntimeSupport.FileArtifactStore store;
        final HttpServer server;
        final FixtureChildren children = new FixtureChildren();
        final AtomicReference<Verdict> verdict;
        final AtomicInteger registrations = new AtomicInteger();
        final AtomicInteger frameIndexCalls = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean failRegistration = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean forceRegistrationReplay = new java.util.concurrent.atomic.AtomicBoolean();
        final AtomicReference<String> question = new AtomicReference<>("What does the speaker say and what is on screen?");
        final AtomicReference<Path> stagedSourceFile = new AtomicReference<>();
        final AtomicReference<byte[]> observedSourceBytes = new AtomicReference<>();
        volatile RuntimeException probeFailure;
        volatile long[] indexedFramePts = {0};
        final MediaArtifact source;

        Fixture(Verdict initial) throws Exception {
            Path root = Files.createTempDirectory("media-dev-grounded-");
            store = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.FileArtifactStore(root));
            runtime = new MediaRuntime(new MediaRuntimeConfig(true, "dev", 8093, 8_388_608, 1_048_576, 8_388_608,
                    Duration.ofSeconds(2), 2, "", "", true, false, root),
                    store, new LocalMediaRuntimeSupport.JobStore(false),
                    new LocalMediaRuntimeSupport.StreamStore(), null,
                    List.of(new NoEffectProvider()), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
            verdict = new AtomicReference<>(initial);
            source = upload("talk.mp4", "video/mp4", "fixture mp4 bytes".getBytes(StandardCharsets.UTF_8));
            var canonical = MediaDevProjectRenderRuntime.canonicalRegistrar(runtime);
            MediaDevProjectRenderRuntime.OutputRegistrar registrar = (context, upload, key, bytes) -> {
                if (failRegistration.get()) throw new IllegalStateException("fixture registration failure");
                registrations.incrementAndGet();
                return canonical.register(context, upload, key, bytes);
            };
            MediaDevGroundedAnswerRuntime.Probe probe = new MediaDevGroundedAnswerRuntime.Probe() {
                @Override public MediaDevGroundedClock probe(MediaDevGroundedAnswerRuntime.Source s)
                        throws IOException {
                    stagedSourceFile.set(s.file());
                    observedSourceBytes.set(Files.readAllBytes(s.file()));
                    if (probeFailure != null) throw probeFailure;
                    return fixtureClock();
                }

                @Override public long[] framePts(MediaDevGroundedAnswerRuntime.Source s,
                                                 MediaDevGroundedClock clock) {
                    frameIndexCalls.incrementAndGet();
                    return indexedFramePts == null ? null : indexedFramePts.clone();
                }
            };
            // A replay registers the same idempotent request again: count only first registrations.
            MediaDevProjectRenderRuntime.OutputRegistrar counting = (context, upload, key, bytes) -> {
                var result = registrar.register(context, upload, key, bytes);
                if (result.replayed()) registrations.decrementAndGet();
                return forceRegistrationReplay.get()
                        ? new MediaDevProjectRenderRuntime.Registered(result.artifact(), true, result.receipt())
                        : result;
            };
            var grounded = new MediaDevGroundedAnswerRuntime(runtime, probe, children, resolver(), counting);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, null, (MediaDevReviewRuntime) null)
                    .withDevGrounded(grounded, (exchange, tenantId, principalId, requestId,
                            artifactId, artifactVersionId) -> {
                        var authenticated = MediaSecurityFilter.authenticatedPrincipal(exchange);
                        if (!tenantId.equals(authenticated.tenantId())
                                || !principalId.equals(authenticated.principalId())) {
                            throw new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException();
                        }
                        var exactSource = runtime.artifact(tenantId, principalId, artifactId)
                                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
                        if (!exactSource.versionId().equals(artifactVersionId)) {
                            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
                        }
                        String workspaceId = runtime.artifactWorkspaceId(
                                        tenantId, principalId, artifactId, artifactVersionId)
                                .filter(SOURCE_WORKSPACE::equals)
                                .orElseThrow(MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException::new);
                        Set<String> fixtureScopes = Set.of(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE,
                                MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE,
                                MediaSharedWorkspaceMembership.APPEND_UPLOAD_CHUNK_SCOPE,
                                MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE);
                        return new MediaDevProjectRenderRuntime.RegistrationContext(authenticated, workspaceId,
                                requestId, operationScope -> {
                            if (!fixtureScopes.contains(operationScope)) {
                                throw new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException();
                            }
                            return new MediaDevProjectRenderRuntime.RegistrationAuthority(
                                    tenantId, principalId, workspaceId, operationScope,
                                    MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                                    null, null, null, null);
                        });
                    });
            server.createContext("/", new MediaSecurityFilter(handler, "dev",
                    Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_DEV_JWT_HMAC_SECRET", SECRET), CLOCK));
            server.start();
        }

        RightsConsentResolver resolver() {
            return new RightsConsentResolver() {
                @Override public String resolverId() { return "fixture-only-rights-resolver"; }
                @Override public boolean ready() { return true; }
                @Override public Resolution resolve(com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest r) {
                    Verdict current = verdict.get();
                    return current == Verdict.ADMITTED
                            ? new Resolution(current, Set.of(), List.of("fixture-attestation-1"), resolverId())
                            : new Resolution(current, Set.of(Reason.NO_ATTESTATION), List.of(), resolverId());
                }
            };
        }

        MediaArtifact upload(String name, String contentType, byte[] bytes) throws Exception {
            String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            var authenticated = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    TENANT, PRINCIPAL, CLOCK.instant(),
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
            var idempotencyKey = "key-" + name + bytes.length;
            var session = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, name, contentType, bytes.length,
                    digest, "INTERNAL", Duration.ofMinutes(30), Map.of()), idempotencyKey,
                    authenticated, idempotencyKey, SOURCE_WORKSPACE);
            runtime.appendUploadChunk(authenticated, session.uploadId(), 0, bytes);
            return runtime.completeUpload(authenticated, session.uploadId());
        }

        HttpResponse<byte[]> ask(String requestId, boolean allowPartial) throws Exception {
            return askAs(PRINCIPAL, requestId, allowPartial);
        }

        HttpResponse<byte[]> askAs(String principal, String requestId, boolean allowPartial) throws Exception {
            Map<String, Object> body = new java.util.LinkedHashMap<>(Map.of("requestId", requestId,
                    "artifactId", source.artifactId(), "artifactVersionId", source.versionId(),
                    "question", question.get()));
            if (allowPartial) body.put("allowPartial", true);
            return post(body, principal);
        }

        HttpResponse<byte[]> post(Map<String, Object> body, String principal) throws Exception {
            return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base() + "/dev/v1/grounded-answers"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + token(principal)).header("X-Tenant-Id", TENANT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
        }

        HttpResponse<byte[]> get(String path, String principal) throws Exception {
            return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base() + path))
                    .header("Authorization", "Bearer " + token(principal)).header("X-Tenant-Id", TENANT).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
        }

        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        void close() { server.stop(0); }
    }

    private static Map<String, Object> map(HttpResponse<byte[]> response) throws Exception {
        return JSON.readValue(response.body(), new TypeReference<>() { });
    }

    private static void assertStagedSourceWasRemoved(Fixture fixture) {
        Path stagedFile = fixture.stagedSourceFile.get();
        assertThat(stagedFile).isNotNull();
        assertThat(fixture.observedSourceBytes.get())
                .containsExactly("fixture mp4 bytes".getBytes(StandardCharsets.UTF_8));
        assertThat(Files.exists(stagedFile)).isFalse();
        assertThat(Files.exists(stagedFile.getParent())).isFalse();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) { return (Map<String, Object>) value; }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object value) { return (List<Map<String, Object>>) value; }

    private static String token(String principal) throws Exception {
        String permissionJson = ALL.stream().sorted().map(p -> "\"" + p + "\"")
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
        @Override public String providerId() { return "dev-grounded-http-no-effect"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public java.util.concurrent.CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return java.util.concurrent.CompletableFuture.failedFuture(new AssertionError("grounded lane must not use jobs"));
        }
    }
}
