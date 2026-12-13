package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.InMemoryMediaHeadLedger;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.InMemoryManagedStore;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.TENANT;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.base;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.object;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.read;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.send;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * J-19 DEV_ONLY bounded quality optimization over the real HTTP host, REAL FFmpeg/ffprobe encodes and the real artifact
 * store: reference metrics are cross-checked with FFmpeg's own ssim/psnr filters, every reported attempt is
 * re-encoded independently and must be byte-identical, bounds/rights/ownership/ledger/cancellation faults are typed.
 * The durable PostgreSQL/S3, restart and browser paths are covered by {@code MediaDevQualityOptimizationIT}.
 */
class MediaDevQualityOptimizationHttpTest {
    private static final String OWNER = "test-principal-owner";
    private static final String OTHER = "test-principal-other";
    private static final String OPTIMIZATIONS = "/dev/v1/quality/optimizations";
    private static final Set<String> PERMISSIONS = Set.of("media:project:dev:create", "media:project:dev:read",
            "media:project:dev:write", "media:artifact:read", "media:artifact:create");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Set<String> sourceUseDeniedArtifacts = ConcurrentHashMap.newKeySet();

    @Test
    void unreconciledCommittedHeadKeepsRequestLedgerOutcomeUnknown() {
        try (MediaDevRequestLedger requests = MediaDevRequestLedger.inMemory()) {
            try {
                requests.run(TENANT, OWNER, "quality", "recover-apply", "a".repeat(64),
                        outputs -> outputs, () -> {
                            throw new MediaDevRequestLedger.OutcomeUnknownException(
                                    "committed head APPLY outputs are not readable");
                        }, result -> List.of(), RuntimeException::new);
                throw new AssertionError("an unreconciled committed head must stay UNKNOWN");
            } catch (MediaDevRequestLedger.OutcomeUnknownException expected) {
                // The durable head may exist even though request completion could not be reconciled.
            }
            var entry = requests.find(TENANT, OWNER, "quality", "recover-apply").orElseThrow();
            assertThat(entry.state().name()).isEqualTo("IN_PROGRESS");
        }
    }

    private static Path ffmpeg;
    private static Path ffprobe;
    private static Path work;
    private static byte[] sourceBytes;
    private static Path sourceFile;
    private static byte[] referenceBytes;
    private static Path referenceFile;

    private final Set<String> admitted = ConcurrentHashMap.newKeySet();
    private final Set<String> revokedArtifacts = ConcurrentHashMap.newKeySet();
    private MediaArtifact referenceArtifact;
    private MediaDevProjectTimelineRuntime projects;
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final AtomicBoolean unavailable = new AtomicBoolean();
    private final RightsConsentResolver resolver = new RightsConsentResolver() {
        @Override public String resolverId() { return "test-resolver"; }
        @Override public boolean ready() { return true; }
        @Override public Resolution resolve(ResolutionRequest request) {
            if (unavailable.get()) return Resolution.unavailable(resolverId());
            if (!admitted.contains(request.artifactId())) {
                return new Resolution(Verdict.DENIED, Set.of(Reason.NO_ATTESTATION), List.of(), resolverId());
            }
            if (revoked.get() || revokedArtifacts.contains(request.artifactId())) {
                return new Resolution(Verdict.REVOKED, Set.of(Reason.REVOKED), List.of(), resolverId());
            }
            return new Resolution(Verdict.ADMITTED, Set.of(), List.of("att-" + request.artifactId()), resolverId());
        }
    };

    /** Counts real encodes and can hold the first one so a test can cancel or kill it mid-search. */
    private static final class Port implements MediaDevVideoRuntime.ProcessPort {
        final AtomicInteger encodes = new AtomicInteger();
        final AtomicBoolean holdFirstEncode = new AtomicBoolean();
        final AtomicBoolean killNextEncode = new AtomicBoolean();
        final CountDownLatch encodeStarted = new CountDownLatch(1);
        Runnable afterEncode = () -> { };

        @Override
        public BoundedProcessRunner.Result run(List<String> command, Path dir, Duration timeout, int maxStdout,
                                               Path watched, long watchedMax) throws IOException {
            return run(command, dir, timeout, maxStdout, watched, watchedMax, BoundedProcessRunner.CancellationToken.NEVER);
        }

        @Override
        public BoundedProcessRunner.Result run(List<String> command, Path dir, Duration timeout, int maxStdout,
                                               Path watched, long watchedMax,
                                               BoundedProcessRunner.CancellationToken token) throws IOException {
            if (command.contains("libx264")) {
                encodes.incrementAndGet();
                if (killNextEncode.getAndSet(false)) {
                    return new BoundedProcessRunner.Result(BoundedProcessRunner.End.EXITED, 137, new byte[0], 0, "");
                }
                if (holdFirstEncode.getAndSet(false)) {
                    encodeStarted.countDown();
                    return BoundedProcessRunner.run(List.of("/bin/sleep", "120"), dir, Map.of(), Duration.ofSeconds(150),
                            16, 16, token, null, 0);
                }
            }
            var result = BoundedProcessRunner.run(command, dir, Map.of(), timeout, maxStdout, 8192, token, watched, watchedMax);
            if (command.contains("libx264") && result.succeeded()) afterEncode.run();
            return result;
        }
    }

    @BeforeAll
    static void generate() throws Exception {
        String ff = System.getenv("MEDIA_DEV_RENDER_FFMPEG");
        String fp = System.getenv("MEDIA_DEV_RENDER_FFPROBE");
        assertThat(ff).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
        assertThat(fp).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
        ffmpeg = Path.of(ff);
        ffprobe = Path.of(fp);
        work = Files.createTempDirectory("media-dev-quality-http-");
        sourceBytes = QualityOptimizationFixture.noisySource(ffmpeg, work);
        referenceBytes = QualityOptimizationFixture.losslessReference(ffmpeg, work);
        sourceFile = work.resolve("p-source.mp4");
        Files.write(sourceFile, sourceBytes);
        referenceFile = work.resolve("p-reference.mkv");
        Files.write(referenceFile, referenceBytes);
    }

    @AfterAll
    static void cleanup() {
        if (work != null) deleteTree(work);
    }

    // ------------------------------------------------------------------ the journey

    @Test
    void searchDeadlineClampsChildTimeoutsAndFailsClosedInsideFinalizationReserve() {
        MediaDevQualityOptimizationRuntime.Run bounded =
                new MediaDevQualityOptimizationRuntime.Run(Duration.ofSeconds(30));
        Duration childTimeout = bounded.remainingProcessTimeout(Duration.ofMinutes(10));
        assertThat(childTimeout).isGreaterThan(Duration.ZERO).isLessThan(Duration.ofSeconds(20));

        MediaDevQualityOptimizationRuntime.Run exhausted =
                new MediaDevQualityOptimizationRuntime.Run(Duration.ofSeconds(1));
        assertThat(exhausted.token.isCancelled()).isTrue();
        try {
            exhausted.remainingProcessTimeout(Duration.ofSeconds(1));
            throw new AssertionError("an exhausted search budget must refuse child process startup");
        } catch (MediaDevQualityOptimizationRuntime.QualityRefusedException refused) {
            assertThat(refused.status()).isEqualTo(408);
            assertThat(refused.code()).isEqualTo("QUALITY_SEARCH_DEADLINE_EXCEEDED");
            assertThat(refused.details()).containsEntry("maxSearchDurationMillis", 300_000L);
        }

        MediaDevQualityOptimizationRuntime.Run publishedLate =
                new MediaDevQualityOptimizationRuntime.Run(Duration.ofNanos(1));
        try {
            publishedLate.markOutputPublished();
            throw new AssertionError("a late durable output must report an unknown outcome");
        } catch (MediaDevQualityOptimizationRuntime.QualityRefusedException refused) {
            assertThat(refused.status()).isEqualTo(503);
            assertThat(refused.code()).isEqualTo("QUALITY_SEARCH_OUTCOME_UNKNOWN");
            assertThat(refused.details()).containsEntry("publishedOutputCount", 1)
                    .containsEntry("storeCallTimeoutEnforced", false)
                    .containsEntry("mediaPersistencePerCallTimeoutsEnforced", true)
                    .containsEntry("endToEndHardCap", false);
        }
    }

    @Test
    void minBytesAtSsimSelectsAMeasuredAttemptAndUndoRestoresThePreviousHeadExactly() throws Exception {
        Path root = Files.createTempDirectory("media-dev-quality-http-store-");
        var store = spy(new LocalMediaRuntimeSupport.FileArtifactStore(root));
        MediaRuntime runtime = runtime(root, store);
        Port port = new Port();
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source.mp4", "video/mp4", sourceBytes);
            admitted.add(source.artifactId());
            int storedBefore = artifactCount(runtime);

            HttpResponse<String> created = send(base, "POST", OPTIMIZATIONS, body("opt-1", "lin-1", source,
                    minBytes("ssim", 0.90), 16, 40, 6), OWNER, PERMISSIONS);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            Map<String, Object> view = read(created.body());
            assertThat(view).containsEntry("outcome", "SELECTED").containsEntry("replayed", false);
            Map<String, Object> report = object(view.get("report"));
            assertThat(view.get("reportSha256")).isEqualTo(sha256(MediaDevVideoRuntime.jsonBytes(report)));
            List<Map<String, Object>> attempts = attemptsOf(report);
            assertThat(attempts.size()).isBetween(2, 6);
            assertThat(port.encodes.get()).as("one real encode per reported attempt").isEqualTo(attempts.size());
            assertThat(report).containsEntry("outcome", "SELECTED").containsEntry("stopReason", "RANGE_EXHAUSTED");
            assertThat(object(report.get("method")).get("lumaNormalization"))
                    .isEqualTo("YUV inputs use their decoded Y plane directly; RGB/GBR inputs are converted "
                            + "from full-range RGB to BT.709 limited-range YUV before Y extraction, preserving frame PTS");
            Map<String, Object> resourceConsumption = object(view.get("resourceConsumption"));
            List<Map<String, Object>> attemptResources = ((List<?>) resourceConsumption.get("attempts")).stream()
                    .map(row -> object(row)).toList();
            assertThat(resourceConsumption.get("scope"))
                    .isEqualTo("CHILD_SEARCH_AND_DEADLINE_AWARE_CANONICAL_PROVIDER_CALLS");
            assertThat(attemptResources).hasSize(attempts.size());
            assertThat(resourceConsumption.get("attemptCount")).isEqualTo(attempts.size());
            assertThat(((Number) resourceConsumption.get("totalSearchElapsedMillis")).longValue())
                    .isBetween(0L, 300_000L);
            assertThat(resourceConsumption.get("maxSearchDurationMillis")).isEqualTo(300_000L);
            assertThat(resourceConsumption.get("maxConcurrentSearches")).isEqualTo(1);
            assertThat(object(resourceConsumption.get("durableFinalization")))
                    .containsEntry("entryFence", "BEFORE_BEGIN_UPLOAD")
                    .containsEntry("storeCallTimeoutEnforced", false)
                    .containsEntry("mediaPersistencePerCallTimeoutsEnforced", true)
                    .containsEntry("endToEndHardCap", false)
                    .containsEntry("lateCompletionOutcome", "UNKNOWN");
            assertThat(((Number) object(report.get("bounds")).get("maxSearchDurationMillis")).longValue())
                    .isEqualTo(300_000L);
            assertThat(((Number) object(report.get("bounds")).get("maxConcurrentSearches")).longValue())
                    .isEqualTo(1L);
            assertThat(object(object(report.get("bounds")).get("durableFinalization")))
                    .containsEntry("storeCallTimeoutEnforced", false)
                    .containsEntry("mediaPersistencePerCallTimeoutsEnforced", true)
                    .containsEntry("endToEndHardCap", false);
            assertThat(((Number) resourceConsumption.get("totalEncodeElapsedMillis")).longValue())
                    .isGreaterThanOrEqualTo(0L);
            assertThat(((Number) resourceConsumption.get("totalCandidateOutputBytes")).longValue())
                    .isEqualTo(attempts.stream().mapToLong(row -> ((Number) row.get("bytes")).longValue()).sum());
            long maxCandidateStorageBytes = 64L * 1024L * 1024L;
            assertThat(((Number) resourceConsumption.get("maxCandidateStorageBytes")).longValue())
                    .isEqualTo(maxCandidateStorageBytes);
            assertThat(((Number) resourceConsumption.get("totalCandidateOutputBytes")).longValue())
                    .isLessThanOrEqualTo(maxCandidateStorageBytes);
            assertThat(((Number) object(report.get("bounds")).get("maxCandidateStorageBytes")).longValue())
                    .isEqualTo(maxCandidateStorageBytes);
            assertThat(((Number) resourceConsumption.get("peakCandidateOutputBytes")).longValue())
                    .isEqualTo(attempts.stream().mapToLong(row -> ((Number) row.get("bytes")).longValue()).max().orElse(0));
            assertThat(((Number) resourceConsumption.get("totalComparedFrames")).longValue())
                    .isEqualTo(attempts.stream().mapToLong(row -> ((Number) row.get("alignedFrames")).longValue()).sum());
            for (int attemptIndex = 0; attemptIndex < attempts.size(); attemptIndex++) {
                Map<String, Object> attempt = attempts.get(attemptIndex);
                Map<String, Object> attemptResource = attemptResources.get(attemptIndex);
                assertThat(attemptResource.get("attempt")).isEqualTo(attempt.get("attempt"));
                assertThat(((Number) attemptResource.get("encodeElapsedMillis")).longValue())
                        .isGreaterThanOrEqualTo(0L);
                assertThat(attemptResource.get("candidateOutputBytes")).isEqualTo(attempt.get("bytes"));
                assertThat(attemptResource.get("comparedFrames")).isEqualTo(attempt.get("alignedFrames"));
            }

            // The chosen attempt is a measured, feasible one with the fewest bytes among the feasible ones.
            int chosenIndex = (Integer) report.get("chosenAttempt");
            Map<String, Object> chosenAttempt = attempts.get(chosenIndex - 1);
            assertThat(chosenAttempt).containsEntry("feasible", true).containsEntry("verdict", "MEETS_TARGET");
            assertThat(num(chosenAttempt, "meanSsimY")).isGreaterThanOrEqualTo(0.90);
            assertThat(num(chosenAttempt, "bytes")).isLessThan(source.sizeBytes());
            for (Map<String, Object> attempt : attempts) {
                boolean meets = num(attempt, "meanSsimY") >= 0.90 && num(attempt, "bytes") < source.sizeBytes();
                assertThat(attempt.get("feasible")).as("attempt %s", attempt).isEqualTo(meets);
                if (meets) assertThat(num(attempt, "bytes")).isGreaterThanOrEqualTo(num(chosenAttempt, "bytes"));
            }
            // Bisection looked at a higher and a lower CRF than the chosen one before stopping.
            assertThat(attempts.stream().map(a -> (Integer) a.get("crf")).distinct().count()).isEqualTo(attempts.size());

            // Independent verification of EVERY attempt: re-encode with the documented command line (identical bytes
            // and identical video packets) and measure with FFmpeg's own filters (the product's Java metrics must agree).
            String comment = QualityOptimizationFixture.containerComment(TENANT, OWNER, "opt-1");
            assertThat(comment).isEqualTo(MediaDevQualityOptimizationRuntime.containerComment(TENANT, OWNER, "opt-1"));
            Map<Integer, byte[]> independentByCrf = new java.util.HashMap<>();
            for (Map<String, Object> attempt : attempts) {
                int crf = (Integer) attempt.get("crf");
                byte[] independent = QualityOptimizationFixture.independentEncode(ffmpeg, work, sourceFile, crf, comment);
                independentByCrf.put(crf, independent);
                Path encoded = work.resolve("p-attempt-" + crf + ".mp4");
                Files.write(encoded, independent);
                assertThat(QualityOptimizationFixture.streamSha256(ffmpeg, encoded))
                        .as("attempt crf %d is a real, reproducible encode", crf).isEqualTo(attempt.get("videoStreamSha256"));
                assertThat((long) independent.length).isEqualTo(((Number) attempt.get("bytes")).longValue());
                assertThat(num(attempt, "globalPsnrY")).isCloseTo(
                        VideoEnhancementFixture.ffmpegPsnrY(ffmpeg, encoded, referenceFile), offset(0.3));
                assertThat(num(attempt, "meanSsimY")).isCloseTo(
                        VideoEnhancementFixture.ffmpegSsimY(ffmpeg, encoded, referenceFile), offset(0.02));
            }

            // The chosen attempt became a NEW immutable version; the source is untouched.
            Map<String, Object> chosen = object(view.get("chosen"));
            String chosenId = (String) chosen.get("artifactId");
            String chosenVersion = (String) chosen.get("artifactVersionId");
            assertThat(chosenId).isNotEqualTo(source.artifactId());
            assertThat(chosen.get("sha256")).as("the registered file is exactly the independent encode")
                    .isEqualTo(sha256(independentByCrf.get((Integer) chosenAttempt.get("crf"))));
            assertThat(object(chosen.get("lineage"))).containsEntry("containerComment", comment);
            assertThat(chosen).containsEntry("contentType", "video/mp4");
            assertThat(content(runtime, chosenId)).hasSize(((Number) chosenAttempt.get("bytes")).intValue());
            assertThat(content(runtime, source.artifactId())).isEqualTo(sourceBytes);
            assertThat(runtime.artifact(TENANT, OWNER, source.artifactId()).orElseThrow().version())
                    .isEqualTo(source.version());
            assertThat(artifactCount(runtime)).as("exactly the chosen video and the report were added")
                    .isGreaterThan(storedBefore);
            Map<String, Object> chosenLineage = object(chosen.get("lineage"));
            assertThat(object(chosenLineage.get("source"))).containsEntry("artifactId", source.artifactId())
                    .containsEntry("sha256", source.sha256());
            assertThat(object(view.get("admission"))).containsEntry("verdict", "ADMITTED");
            assertThat(object(view.get("referenceAdmission"))).containsEntry("verdict", "ADMITTED");
            assertThat(object(report.get("source"))).containsEntry("artifactId", source.artifactId())
                    .containsEntry("artifactVersionId", source.versionId());
            assertThat(object(report.get("reference"))).containsEntry("artifactId", referenceArtifact.artifactId())
                    .containsEntry("artifactVersionId", referenceArtifact.versionId())
                    .containsEntry("codec", "ffv1");
            assertThat(object(report.get("objective"))).containsEntry("measurementMethodRef",
                    "media.dev.quality-measurement.luma.v1").containsEntry("metricScope", "LUMA_FRAME_SEQUENCE");
            assertThat(object(report.get("presentationClock"))).containsKey("exactPresentationInstants")
                    .containsKey("exactPresentationInstantsSha256");

            // The head moved to the chosen version (BASE then APPLY); the report is readable by its artifact id.
            Map<String, Object> lineage = object(view.get("lineage"));
            assertThat(object(lineage.get("head"))).containsEntry("artifactVersionId", chosenVersion)
                    .containsEntry("kind", "APPLY");
            assertThat(lineage).containsEntry("undoable", true);
            assertThat(events(lineage)).extracting(e -> e.get("kind")).containsExactly("BASE", "APPLY");
            String reportId = (String) object(view.get("reportArtifact")).get("artifactId");
            HttpResponse<String> reread = send(base, "GET", OPTIMIZATIONS + "/" + reportId, null, OWNER, PERMISSIONS);
            assertThat(reread.statusCode()).isEqualTo(200);
            assertThat(read(reread.body()).get("report")).isEqualTo(view.get("report"));
            assertThat(read(reread.body())).containsEntry("replayed", true).containsEntry("outcome", "SELECTED");

            // Replay: same requestId and request returns the same result without encoding again.
            int encodesBeforeReplay = port.encodes.get();
            HttpResponse<String> replay = send(base, "POST", OPTIMIZATIONS, body("opt-1", "lin-1", source,
                    minBytes("ssim", 0.90), 16, 40, 6), OWNER, PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("replayed", true);
            assertThat(object(read(replay.body()).get("reportArtifact")).get("artifactId")).isEqualTo(reportId);
            assertThat(port.encodes.get()).isEqualTo(encodesBeforeReplay);
            // A different request under the same requestId is a 409; a fresh requestId on the moved head is a 409 too.
            HttpResponse<String> reused = send(base, "POST", OPTIMIZATIONS, body("opt-1", "lin-1", source,
                    minBytes("ssim", 0.92), 16, 40, 6), OWNER, PERMISSIONS);
            assertThat(reused.statusCode()).as(reused.body()).isEqualTo(409);
            assertThat(reused.body()).contains("QUALITY_REQUEST_ID_REUSED");
            HttpResponse<String> moved = send(base, "POST", OPTIMIZATIONS, body("opt-moved", "lin-1", source,
                    minBytes("ssim", 0.90), 16, 40, 6), OWNER, PERMISSIONS);
            assertThat(moved.statusCode()).as(moved.body()).isEqualTo(409);
            assertThat(moved.body()).contains("LINEAGE_HEAD_MOVED").contains(chosenVersion);
            assertThat(port.encodes.get()).as("a refused request did not encode").isEqualTo(encodesBeforeReplay);

            // Undo restores the previous head EXACTLY: the very same artifact id and version, nothing copied.
            String undoPath = "/dev/v1/quality/lineages/lin-1/undo";
            HttpResponse<String> stale = send(base, "POST", undoPath, undoBody("undo-stale", source.versionId()),
                    OWNER, PERMISSIONS);
            assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
            assertThat(stale.body()).contains("LINEAGE_HEAD_MOVED");
            int storedBeforeUndo = artifactCount(runtime);
            HttpResponse<String> undone = send(base, "POST", undoPath, undoBody("undo-1", chosenVersion), OWNER,
                    PERMISSIONS);
            assertThat(undone.statusCode()).as(undone.body()).isEqualTo(201);
            Map<String, Object> undoView = read(undone.body());
            assertThat(object(undoView.get("head"))).containsEntry("artifactId", source.artifactId())
                    .containsEntry("artifactVersionId", source.versionId());
            assertThat(object(undoView.get("undone"))).containsEntry("artifactVersionId", chosenVersion);
            assertThat(undoView).containsEntry("undoable", false).containsEntry("replayed", false);
            assertThat(artifactCount(runtime)).as("undo moves a pointer; it copies and deletes nothing")
                    .isEqualTo(storedBeforeUndo);
            assertThat(content(runtime, chosenId)).as("the undone version is kept, immutable").isNotEmpty();
            assertThat(send(base, "POST", undoPath, undoBody("undo-1", chosenVersion), OWNER, PERMISSIONS).statusCode())
                    .as("replay of the same undo").isEqualTo(200);
            HttpResponse<String> nothing = send(base, "POST", undoPath, undoBody("undo-2", source.versionId()),
                    OWNER, PERMISSIONS);
            assertThat(nothing.statusCode()).as(nothing.body()).isEqualTo(409);
            assertThat(nothing.body()).contains("NOTHING_TO_UNDO");
            HttpResponse<String> after = send(base, "GET", "/dev/v1/quality/lineages/lin-1", null, OWNER, PERMISSIONS);
            assertThat(after.statusCode()).isEqualTo(200);
            Map<String, Object> afterView = read(after.body());
            assertThat(events(afterView)).extracting(e -> e.get("kind")).containsExactly("BASE", "APPLY", "UNDO");
            assertThat(object(afterView.get("head"))).containsEntry("artifactVersionId", source.versionId());
            // The original replayed request still answers with its recorded result (undo does not rewrite history).
            assertThat(send(base, "POST", OPTIMIZATIONS, body("opt-1", "lin-1", source, minBytes("ssim", 0.90), 16, 40, 6),
                    OWNER, PERMISSIONS).statusCode()).isEqualTo(200);
            // The undone lineage can be optimized again from the restored head.
            assertThat(send(base, "POST", OPTIMIZATIONS, body("opt-again", "lin-1", source, minBytes("ssim", 0.90), 16, 40,
                    6), OWNER, PERMISSIONS).statusCode()).isEqualTo(201);

            // Measurements are deterministic; each report also binds the distinct candidate version registered by
            // that request, so the complete report digest is expected to differ between independent runs.
            HttpResponse<String> twin = send(base, "POST", OPTIMIZATIONS, body("opt-twin", "lin-twin", source,
                    minBytes("ssim", 0.90), 16, 40, 6), OWNER, PERMISSIONS);
            assertThat(twin.statusCode()).as(twin.body()).isEqualTo(201);
            Map<String, Object> twinView = read(twin.body());
            Map<String, Object> firstReport = object(view.get("report"));
            Map<String, Object> twinReport = object(twinView.get("report"));
            assertThat(stableReport(twinReport)).isEqualTo(stableReport(firstReport));
            assertThat(twinView.get("reportSha256")).as("candidate-version-bound report digest")
                    .isNotEqualTo(view.get("reportSha256"));
            // The chosen encode is the same video packets; the stored files differ only by their request comment.
            Map<String, Object> twinChosen = object(twinView.get("chosen"));
            String twinChosenId = (String) twinChosen.get("artifactId");
            assertCandidateVersionBound(firstReport, chosen);
            assertCandidateVersionBound(twinReport, twinChosen);
            Path twinFile = work.resolve("p-twin-chosen.mp4");
            Files.write(twinFile, content(runtime, twinChosenId));
            assertThat(QualityOptimizationFixture.streamSha256(ffmpeg, twinFile))
                    .isEqualTo(chosenAttempt.get("videoStreamSha256"));
            assertThat(object(twinView.get("chosen")).get("sha256")).isNotEqualTo(chosen.get("sha256"));
            assertThat(object(twinView.get("chosen")).get("sizeBytes")).isEqualTo(chosen.get("sizeBytes"));
            HttpResponse<String> reopenedReport = send(base, "GET", OPTIMIZATIONS + "/" + reportId, null, OWNER, PERMISSIONS);
            Map<String, Object> reopenedView = read(reopenedReport.body());
            assertThat(reopenedView).containsEntry("reportSha256", view.get("reportSha256"));
            assertThat(reopenedView.get("resourceConsumption")).isEqualTo(view.get("resourceConsumption"));

            MediaArtifact exactChosen = runtime.artifact(TENANT, OWNER, chosenId).orElseThrow();
            var rebound = new MediaArtifact(exactChosen.tenantId(), exactChosen.principalId(), exactChosen.artifactId(),
                    "rebound-version", exactChosen.fileName(), exactChosen.contentType(), exactChosen.sizeBytes(),
                    exactChosen.sha256(), exactChosen.objectReference(), exactChosen.classification(),
                    exactChosen.createdAt(), exactChosen.expiresAt(), exactChosen.metadata());
            doReturn(Optional.of(rebound)).when(store).artifact(TENANT, chosenId);
            int encodesBeforeReboundReplay = port.encodes.get();
            HttpResponse<String> reboundReplay = send(base, "POST", OPTIMIZATIONS,
                    body("opt-1", "lin-1", source, minBytes("ssim", 0.90), 16, 40, 6), OWNER, PERMISSIONS);
            assertThat(reboundReplay.statusCode()).as(reboundReplay.body()).isEqualTo(409);
            assertThat(reboundReplay.body()).contains("REQUEST_OUTPUT_UNAVAILABLE");
            assertThat(port.encodes.get()).isEqualTo(encodesBeforeReboundReplay);

            MediaArtifact registeredReport = runtime.artifact(TENANT, OWNER, reportId).orElseThrow();
            var conflictingReportMetadata = new java.util.LinkedHashMap<>(registeredReport.metadata());
            conflictingReportMetadata.put("reportSha256", "0".repeat(64));
            var conflictingReport = new MediaArtifact(registeredReport.tenantId(), registeredReport.principalId(),
                    registeredReport.artifactId(), registeredReport.versionId(), registeredReport.fileName(),
                    registeredReport.contentType(), registeredReport.sizeBytes(), registeredReport.sha256(),
                    registeredReport.objectReference(), registeredReport.classification(), registeredReport.createdAt(),
                    registeredReport.expiresAt(), conflictingReportMetadata);
            doReturn(Optional.of(conflictingReport)).when(store).artifact(TENANT, reportId);
            var invalidReport = send(base, "GET", OPTIMIZATIONS + "/" + reportId, null, OWNER, PERMISSIONS);
            assertThat(invalidReport.statusCode()).as(invalidReport.body()).isEqualTo(409);
            assertThat(invalidReport.body()).contains("REQUEST_OUTPUT_UNAVAILABLE").doesNotContain("SELECTED");
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void maxQualityUnderAByteBudgetSelectsTheBestFittingAttemptAndAbstainsWhenNothingFits() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source.mp4", "video/mp4", sourceBytes);
            admitted.add(source.artifactId());
            int beforeSelected = artifactCount(runtime);
            HttpResponse<String> created = send(base, "POST", OPTIMIZATIONS, body("budget-1", "lin-b", source,
                    maxQuality("psnr", 200_000), 14, 44, 7), OWNER, PERMISSIONS);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            Map<String, Object> view = read(created.body());
            assertThat(view).containsEntry("outcome", "SELECTED");
            Map<String, Object> report = object(view.get("report"));
            List<Map<String, Object>> attempts = attemptsOf(report);
            Map<String, Object> chosenAttempt = attempts.get((Integer) report.get("chosenAttempt") - 1);
            assertThat(num(chosenAttempt, "bytes")).isLessThanOrEqualTo(200_000);
            for (Map<String, Object> attempt : attempts) {
                boolean fits = num(attempt, "bytes") <= 200_000;
                assertThat(attempt.get("feasible")).isEqualTo(fits);
                assertThat(attempt.get("verdict")).isEqualTo(fits ? "MEETS_TARGET" : "OVER_BYTE_BUDGET");
                if (fits) assertThat(num(attempt, "globalPsnrY")).isLessThanOrEqualTo(num(chosenAttempt, "globalPsnrY"));
            }
            assertThat(object(view.get("chosen")).get("sizeBytes")).isEqualTo(chosenAttempt.get("bytes"));
            int storedBySelection = artifactCount(runtime) - beforeSelected;
            assertThat(storedBySelection).as("the selected candidate and report are registered once each").isEqualTo(2);

            // The derived version has no attestation of its own: optimizing it again is refused for rights.
            String chosenId = (String) object(view.get("chosen")).get("artifactId");
            String chosenVersion = (String) object(view.get("chosen")).get("artifactVersionId");
            HttpResponse<String> chained = send(base, "POST", OPTIMIZATIONS, body("budget-2", "lin-b", chosenId,
                    chosenVersion, minBytes("ssim", 0.9), 16, 40, 4), OWNER, PERMISSIONS);
            assertThat(chained.statusCode()).as(chained.body()).isEqualTo(403);
            assertThat(chained.body()).contains("RIGHTS_DENIED");

            // Nothing fits in 4 KiB (the audio alone is larger): a typed abstention, never a failing pick.
            int storedBefore = artifactCount(runtime);
            HttpResponse<String> abstained = send(base, "POST", OPTIMIZATIONS, body("budget-none", "lin-none", source,
                    maxQuality("ssim", 4_096), 20, 40, 4), OWNER, PERMISSIONS);
            assertThat(abstained.statusCode()).as(abstained.body()).isEqualTo(201);
            Map<String, Object> noneView = read(abstained.body());
            assertThat(noneView).containsEntry("outcome", "ABSTAINED").containsEntry("chosen", null);
            Map<String, Object> noneReport = object(noneView.get("report"));
            assertThat(noneReport).containsEntry("outcome", "ABSTAINED").containsEntry("chosenAttempt", null)
                    .containsEntry("abstainReason", "NO_ATTEMPT_MET_TARGET");
            assertThat(attemptsOf(noneReport)).isNotEmpty().allSatisfy(a -> assertThat(a)
                    .containsEntry("feasible", false).containsEntry("verdict", "OVER_BYTE_BUDGET"));
            assertThat(noneReport).containsEntry("candidateDisposition", "INELIGIBLE_DECLINE_REVIEW_ONLY");
            int reviewAttemptIndex = (Integer) noneReport.get("declineCandidateAttempt");
            Map<String, Object> reviewAttempt = attemptsOf(noneReport).get(reviewAttemptIndex - 1);
            assertThat(reviewAttempt.get("candidateArtifactVersionRef")).isEqualTo(noneReport.get("candidateArtifactVersionRef"));
            assertThat(reviewAttempt.get("feasible")).isEqualTo(false);
            Map<String, Object> declineCandidate = object(noneView.get("declineCandidate"));
            assertThat(declineCandidate.get("sizeBytes")).isEqualTo(reviewAttempt.get("bytes"));
            assertThat(declineCandidate.get("sha256")).isEqualTo(
                    object(noneReport.get("candidateArtifactVersionRef")).get("sha256"));
            assertThat(noneView).doesNotContainKey("lineage").doesNotContainKey("applied");
            assertThat(artifactCount(runtime) - storedBefore)
                    .as("the report and measured decline candidate are registered without a head movement")
                    .isEqualTo(2);
            assertThat(send(base, "GET", "/dev/v1/quality/lineages/lin-none", null, OWNER, PERMISSIONS).statusCode())
                    .as("an abstention creates no lineage and moves no head").isEqualTo(404);
            String abstainedReportId = (String) object(noneView.get("reportArtifact")).get("artifactId");
            String abstainedReportVersion = (String) object(noneView.get("reportArtifact")).get("artifactVersionId");
            HttpResponse<String> declinedChoice = send(base, "POST",
                    OPTIMIZATIONS + "/" + abstainedReportId + "/local-choice",
                    JSON.writeValueAsString(Map.of("reportArtifactVersionId", abstainedReportVersion,
                            "choice", "DECLINE_SUCCESSOR")), OWNER, PERMISSIONS);
            assertThat(declinedChoice.statusCode()).as(declinedChoice.body()).isEqualTo(200);
            Map<String, Object> declineReceipt = read(declinedChoice.body());
            assertThat(declineReceipt).containsEntry("choice", "DECLINE_SUCCESSOR")
                    .containsEntry("selectedArtifactVersionRef", null)
                    .containsEntry("declinedCandidateArtifactVersionRef", noneReport.get("candidateArtifactVersionRef"))
                    .containsEntry("effect", "LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION");
            HttpResponse<String> invalidSelection = send(base, "POST",
                    OPTIMIZATIONS + "/" + abstainedReportId + "/local-choice",
                    JSON.writeValueAsString(Map.of("reportArtifactVersionId", abstainedReportVersion,
                            "choice", "SELECT_SUCCESSOR")), OWNER, PERMISSIONS);
            assertThat(invalidSelection.statusCode()).isEqualTo(409);
            assertThat(invalidSelection.body()).contains("QUALITY_CANDIDATE_UNAVAILABLE");
            HttpResponse<String> replay = send(base, "POST", OPTIMIZATIONS, body("budget-none", "lin-none", source,
                    maxQuality("ssim", 4_096), 20, 40, 4), OWNER, PERMISSIONS);
            assertThat(replay.statusCode()).isEqualTo(200);
            Map<String, Object> noneReplay = read(replay.body());
            assertThat(noneReplay).containsEntry("outcome", "ABSTAINED").containsEntry("replayed", true);
            assertThat(noneReplay.get("declineCandidate")).isEqualTo(noneView.get("declineCandidate"));
            HttpResponse<String> reopenedAbstention = send(base, "GET", OPTIMIZATIONS + "/" + abstainedReportId,
                    null, OWNER, PERMISSIONS);
            assertThat(reopenedAbstention.statusCode()).isEqualTo(200);
            assertThat(read(reopenedAbstention.body()).get("declineCandidate")).isEqualTo(noneView.get("declineCandidate"));

            // An unreachable quality target within the bounds abstains as well, and says why the search stopped.
            HttpResponse<String> unreachable = send(base, "POST", OPTIMIZATIONS, body("q-none", "lin-q", source,
                    minBytes("ssim", 0.9999), 30, 40, 6), OWNER, PERMISSIONS);
            assertThat(unreachable.statusCode()).as(unreachable.body()).isEqualTo(201);
            Map<String, Object> unreachableReport = object(read(unreachable.body()).get("report"));
            assertThat(unreachableReport).containsEntry("outcome", "ABSTAINED").containsEntry("stopReason", "RANGE_EXHAUSTED");
            assertThat(attemptsOf(unreachableReport)).allSatisfy(a -> assertThat(a).containsEntry("feasible", false)
                    .containsEntry("verdict", "BELOW_QUALITY_TARGET"));
            // A budget-limited search says so instead of claiming an optimum.
            HttpResponse<String> limited = send(base, "POST", OPTIMIZATIONS, body("q-limited", "lin-l", source,
                    minBytes("ssim", 0.9999), 12, 45, 2), OWNER, PERMISSIONS);
            assertThat(object(read(limited.body()).get("report"))).containsEntry("stopReason", "ATTEMPT_BUDGET_EXHAUSTED");
            assertThat(attemptsOf(object(read(limited.body()).get("report")))).hasSize(2);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void sourceRelativeEncodingFidelityIsExplicitReferenceFreeAndReplaysItsExactReport() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source-relative.mp4", "video/mp4", sourceBytes);
            admitted.add(source.artifactId());
            admitted.remove(referenceArtifact.artifactId());
            int artifactsBefore = artifactCount(runtime);

            List<Map<String, Object>> malformed = new java.util.ArrayList<>();
            Map<String, Object> missingBasis = new LinkedHashMap<>(sourceRelativeBodyMap("basis-missing", "basis-missing",
                    "missing-source", "missing-version", maxQuality("psnr", MediaDevVideoRuntime.MAX_OUTPUT_BYTES), 16, 40, 2));
            missingBasis.remove("comparisonBasis");
            malformed.add(missingBasis);
            Map<String, Object> sourceWithNullReference = new LinkedHashMap<>(sourceRelativeBodyMap("basis-ref-null",
                    "basis-ref-null", "missing-source", "missing-version",
                    maxQuality("psnr", MediaDevVideoRuntime.MAX_OUTPUT_BYTES), 16, 40, 2));
            sourceWithNullReference.put("reference", null);
            malformed.add(sourceWithNullReference);
            Map<String, Object> independentWithoutReference = new LinkedHashMap<>(missingBasis);
            independentWithoutReference.put("requestId", "basis-reference-missing");
            independentWithoutReference.put("comparisonBasis", "INDEPENDENT_REFERENCE");
            malformed.add(independentWithoutReference);
            Map<String, Object> unknownBasis = new LinkedHashMap<>(missingBasis);
            unknownBasis.put("requestId", "basis-unknown");
            unknownBasis.put("comparisonBasis", "INDEPENDENT_OR_WHATEVER");
            malformed.add(unknownBasis);
            for (Map<String, Object> request : malformed) {
                HttpResponse<String> refused = send(base, "POST", OPTIMIZATIONS, JSON.writeValueAsString(request), OWNER,
                        PERMISSIONS);
                assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
                assertThat(refused.body()).contains("QUALITY_PARAMETER_OUT_OF_RANGE");
            }
            assertThat(port.encodes.get()).as("comparison shape and unknown basis are rejected before reads or FFmpeg")
                    .isZero();
            assertThat(artifactCount(runtime)).isEqualTo(artifactsBefore);

            Map<String, Object> request = sourceRelativeBodyMap("source-relative-1", "source-relative-lineage", source,
                    maxQuality("psnr", MediaDevVideoRuntime.MAX_OUTPUT_BYTES), 16, 40, 3);
            String requestJson = JSON.writeValueAsString(request);
            HttpResponse<String> created = send(base, "POST", OPTIMIZATIONS, requestJson, OWNER, PERMISSIONS);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            Map<String, Object> view = read(created.body());
            assertThat(view).containsEntry("outcome", "SELECTED");
            assertThat(view).doesNotContainKey("referenceAdmission");
            Map<String, Object> report = object(view.get("report"));
            assertThat(object(report.get("referenceProcessingAdmission"))).containsEntry("status", "NOT_REQUESTED")
                    .containsEntry("reason", "NO_INDEPENDENT_REFERENCE_SUPPLIED");
            assertThat(report).containsEntry("comparisonBasis", "SOURCE_RELATIVE_ENCODING_FIDELITY")
                    .containsEntry("reference", null).doesNotContainKey("originalMeasurement");
            assertThat(object(report.get("objective"))).containsEntry("comparisonBasis", "SOURCE_RELATIVE_ENCODING_FIDELITY")
                    .containsEntry("reference", null)
                    .containsEntry("referenceProvenanceRef", null);
            assertThat(object(report.get("referenceImprovement"))).containsEntry("status", "UNAVAILABLE")
                    .containsEntry("reason", "NO_INDEPENDENT_REFERENCE_SUPPLIED");
            Map<String, Object> sourceRelative = object(report.get("sourceRelativeEncodingFidelity"));
            assertThat(sourceRelative).containsEntry("status", "MEASURED")
                    .containsEntry("sourceArtifactVersionRef", MediaDevVideoRuntime.sourceRef(source))
                    .containsEntry("candidateArtifactVersionRef", MediaDevVideoRuntime.sourceRef(
                            runtime.artifact(TENANT, OWNER, (String) object(view.get("chosen")).get("artifactId"))
                                    .orElseThrow()));
            assertThat(object(report.get("presentationClock"))).containsKey("exactPresentationInstants")
                    .containsKey("exactPresentationInstantsSha256");
            assertThat(attemptsOf(report)).allSatisfy(attempt -> assertThat(attempt)
                    .containsEntry("comparisonBasis", "SOURCE_RELATIVE_ENCODING_FIDELITY")
                    .containsEntry("presentationClockSha256",
                            object(report.get("presentationClock")).get("exactPresentationInstantsSha256")));
            Map<String, Object> chosen = object(view.get("chosen"));
            Map<String, Object> chosenAttempt = attemptsOf(report).stream()
                    .filter(attempt -> attempt.get("attempt").equals(report.get("chosenAttempt")))
                    .findFirst().orElseThrow();
            Path encoded = work.resolve("source-relative-chosen.mp4");
            Files.write(encoded, content(runtime, (String) chosen.get("artifactId")));
            assertThat(num(chosenAttempt, "globalPsnrY")).isCloseTo(
                    VideoEnhancementFixture.ffmpegPsnrY(ffmpeg, encoded, sourceFile), offset(0.3));
            assertThat(num(chosenAttempt, "meanSsimY")).isCloseTo(
                    VideoEnhancementFixture.ffmpegSsimY(ffmpeg, encoded, sourceFile), offset(0.02));

            Map<String, Object> abstentionRequest = sourceRelativeBodyMap("source-relative-abstain",
                    "source-relative-abstain-lineage", source, minBytes("ssim", 0.9999), 40, 40, 1);
            HttpResponse<String> abstained = send(base, "POST", OPTIMIZATIONS,
                    JSON.writeValueAsString(abstentionRequest), OWNER, PERMISSIONS);
            assertThat(abstained.statusCode()).as(abstained.body()).isEqualTo(201);
            Map<String, Object> abstentionReport = object(read(abstained.body()).get("report"));
            assertThat(abstentionReport).containsEntry("outcome", "ABSTAINED").containsEntry("candidateArtifactVersionRef", null);
            assertThat(object(abstentionReport.get("sourceRelativeEncodingFidelity")))
                    .containsEntry("status", "NOT_EVALUATED").containsEntry("reason", "NO_CANDIDATE_SELECTED")
                    .containsEntry("candidateArtifactVersionRef", null);

            String reportId = (String) object(view.get("reportArtifact")).get("artifactId");
            HttpResponse<String> reopened = send(base, "GET", OPTIMIZATIONS + "/" + reportId, null, OWNER, PERMISSIONS);
            assertThat(reopened.statusCode()).isEqualTo(200);
            assertThat(read(reopened.body()).get("report")).isEqualTo(report);
            int encodesAfterCreate = port.encodes.get();
            HttpResponse<String> replay = send(base, "POST", OPTIMIZATIONS, requestJson, OWNER, PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("replayed", true);
            assertThat(object(read(replay.body()).get("reportArtifact")).get("artifactId")).isEqualTo(reportId);
            assertThat(port.encodes.get()).isEqualTo(encodesAfterCreate);

            Map<String, Object> localChoiceRequest = Map.of("reportArtifactVersionId",
                    object(view.get("reportArtifact")).get("artifactVersionId"), "choice", "SELECT_SUCCESSOR");
            HttpResponse<String> choiceResponse = send(base, "POST", OPTIMIZATIONS + "/" + reportId + "/local-choice",
                    JSON.writeValueAsString(localChoiceRequest), OWNER, PERMISSIONS);
            assertThat(choiceResponse.statusCode()).as(choiceResponse.body()).isEqualTo(200);
            Map<String, Object> choice = read(choiceResponse.body());
            assertThat(choice).containsEntry("comparisonBasis", "SOURCE_RELATIVE_ENCODING_FIDELITY")
                    .containsEntry("referenceArtifactVersionRef", null);
            Map<String, Object> metric = object(((List<?>) choice.get("metricResults")).getFirst());
            assertThat(metric).containsEntry("sourceArtifactVersionRef", Map.of("artifactId", source.artifactId(),
                    "artifactVersionId", source.versionId(), "sha256", source.sha256()))
                    .containsEntry("referenceArtifactVersionRef", null);
            assertThat(object(metric.get("referenceImprovement"))).containsEntry("status", "UNAVAILABLE");
            assertThat(object(metric.get("sourceRelativeFidelity"))).containsEntry("rawValue",
                    chosenAttempt.get("qualityValue"));

            admitted.add(referenceArtifact.artifactId());
            Map<String, Object> modeConflict = new LinkedHashMap<>(request);
            modeConflict.put("comparisonBasis", "INDEPENDENT_REFERENCE");
            modeConflict.put("reference", Map.of("artifactId", referenceArtifact.artifactId(),
                    "artifactVersionId", referenceArtifact.versionId(),
                    "provenanceRef", "fixture.j19.lossless-reference.v1"));
            HttpResponse<String> conflict = send(base, "POST", OPTIMIZATIONS, JSON.writeValueAsString(modeConflict), OWNER,
                    PERMISSIONS);
            assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(409);
            assertThat(conflict.body()).contains("QUALITY_REQUEST_ID_REUSED");
            assertThat(port.encodes.get()).isEqualTo(encodesAfterCreate);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void explicitLocalChoiceProjectApplyAndExactUndoUseSeparateOwnerReceipts() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "project-source.mp4", "video/mp4", sourceBytes,
                    projects.workspaceId(TENANT, OWNER));
            admitted.add(source.artifactId());
            admitted.remove(referenceArtifact.artifactId());
            HttpResponse<String> unadmittedReference = send(base, "POST", OPTIMIZATIONS,
                    body("reference-rights-missing", "reference-rights-missing", source,
                            minBytes("ssim", 0.90), 16, 40, 6), OWNER, PERMISSIONS);
            assertThat(unadmittedReference.statusCode()).as(unadmittedReference.body()).isEqualTo(403);
            assertThat(unadmittedReference.body()).contains("RIGHTS_DENIED").contains(referenceArtifact.artifactId());
            assertThat(port.encodes.get()).isZero();
            admitted.add(referenceArtifact.artifactId());
            Map<String, Object> optimized = read(send(base, "POST", OPTIMIZATIONS,
                    body("project-opt", "project-lineage", source, minBytes("ssim", 0.90), 16, 40, 6),
                    OWNER, PERMISSIONS).body());
            assertThat(optimized).containsEntry("outcome", "SELECTED");
            Map<String, Object> optimizationReport = object(optimized.get("report"));
            assertThat(object(object(optimizationReport.get("objective")).get("presentationClockBinding")))
                    .containsEntry("source", "reference")
                    .containsEntry("candidate", "reference")
                    .containsEntry("pairing", "EXACT_RATIONAL_PRESENTATION_INSTANT")
                    .containsEntry("tolerance", "ZERO");
            Map<String, Object> reportArtifact = object(optimized.get("reportArtifact"));
            Map<String, Object> chosen = object(optimized.get("chosen"));
            assertThat(admitted).doesNotContain((String) chosen.get("artifactId"));

            var created = projects.createProject(TENANT, OWNER, projects.workspaceId(TENANT, OWNER),
                    "Quality project", "quality-project");
            String projectId = created.project().projectId();
            Revision withTimeline = projects.createTimeline(TENANT, OWNER, projectId,
                    created.initialRevision().revisionId(), "timeline-quality");
            RationalTime zeroSource = new RationalTime(0, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime oneSecondSource = new RationalTime(1, 1, 1, Clock.SOURCE_PRESENTATION);
            RationalTime zeroStory = new RationalTime(0, 1, 1, Clock.STORY);
            RationalTime oneSecondStory = new RationalTime(1, 1, 1, Clock.STORY);
            Clip originalClip = new Clip("clip-quality", "scene-quality", "track-quality",
                    new SourceVersion(source.artifactId(), source.versionId()), zeroSource, oneSecondSource,
                    zeroStory, oneSecondStory);
            Revision originalRevision = projects.editTimeline(TENANT, OWNER, projectId, "timeline-quality",
                    withTimeline.revisionId(), List.of(new AddScene(new Scene("scene-quality", 0)),
                            new AddTrack(new Track("track-quality", "scene-quality", TrackKind.VIDEO, 0)),
                            new PutClip(originalClip)), "quality-project-seed");

            String choicePath = OPTIMIZATIONS + "/" + reportArtifact.get("artifactId") + "/local-choice";
            Map<String, Object> selectBody = Map.of("reportArtifactVersionId", reportArtifact.get("artifactVersionId"),
                    "choice", "SELECT_SUCCESSOR");
            HttpResponse<String> selected = send(base, "POST", choicePath, JSON.writeValueAsString(selectBody), OWNER, PERMISSIONS);
            assertThat(selected.statusCode()).as(selected.body()).isEqualTo(200);
            Map<String, Object> choice = read(selected.body());
            assertThat(choice).containsEntry("effect", "LOCAL_ONLY_NO_PROJECT_OR_VERSIONED_OBJECT_MUTATION")
                    .containsEntry("choice", "SELECT_SUCCESSOR");
            assertThat(object(choice.get("originalArtifactVersionRef"))).containsEntry("artifactId", source.artifactId())
                    .containsEntry("artifactVersionId", source.versionId());
            assertThat(object(choice.get("referenceArtifactVersionRef"))).containsEntry("artifactId", referenceArtifact.artifactId())
                    .containsEntry("artifactVersionId", referenceArtifact.versionId());
            Map<String, Object> paired = object(((List<?>) choice.get("metricResults")).getFirst());
            assertThat(paired).containsEntry("metric", "ssim").containsEntry("scope", "LUMA_FRAME_SEQUENCE")
                    .containsKey("presentationClock").containsEntry("referenceArtifactVersionRef", choice.get("referenceArtifactVersionRef"));
            assertThat(object(paired.get("original"))).containsEntry("rawValue",
                    object(object(optimized.get("report")).get("originalMeasurement")).get("meanSsimY"));
            assertThat(object(paired.get("candidate"))).containsEntry("rawValue",
                    object(((List<?>) object(optimized.get("report")).get("attempts")).stream()
                            .map(row -> object(row))
                            .filter(attempt -> attempt.get("attempt").equals(object(optimized.get("report")).get("chosenAttempt")))
                            .findFirst().orElseThrow()).get("qualityValue"));
            assertThat(projects.currentRevision(TENANT, OWNER, projectId).revisionId())
                    .as("local selection does not mutate project state").isEqualTo(originalRevision.revisionId());

            Map<String, Object> secondOptimization = read(send(base, "POST", OPTIMIZATIONS,
                    body("project-opt-second", "project-lineage-second", source, minBytes("ssim", 0.90), 16, 40, 6),
                    OWNER, PERMISSIONS).body());
            Map<String, Object> secondReport = object(secondOptimization.get("reportArtifact"));
            HttpResponse<String> secondSelected = send(base, "POST",
                    OPTIMIZATIONS + "/" + secondReport.get("artifactId") + "/local-choice",
                    JSON.writeValueAsString(Map.of("reportArtifactVersionId", secondReport.get("artifactVersionId"),
                            "choice", "SELECT_SUCCESSOR")), OWNER, PERMISSIONS);
            assertThat(secondSelected.statusCode()).as(secondSelected.body()).isEqualTo(200);
            Map<String, Object> secondChoice = read(secondSelected.body());
            assertThat(secondChoice.get("receiptDigest")).isNotEqualTo(choice.get("receiptDigest"));

            HttpResponse<String> declined = send(base, "POST", choicePath,
                    JSON.writeValueAsString(Map.of("reportArtifactVersionId", reportArtifact.get("artifactVersionId"),
                            "choice", "DECLINE_SUCCESSOR")), OWNER, PERMISSIONS);
            assertThat(declined.statusCode()).isEqualTo(200);
            assertThat(read(declined.body())).containsEntry("choice", "DECLINE_SUCCESSOR")
                    .containsEntry("selectedArtifactVersionRef", null);
            Map<String, Object> applyBody = qualityProjectApplyBody("quality-apply", originalRevision.revisionId(), choice);
            String applyPath = qualityProjectClipPath(projectId, "timeline-quality", "clip-quality", "apply");
            HttpResponse<String> refusedWithoutCandidateRights = send(base, "POST", applyPath,
                    JSON.writeValueAsString(qualityProjectApplyBody("quality-decline-apply", originalRevision.revisionId(),
                            read(declined.body()))), OWNER, PERMISSIONS);
            assertThat(refusedWithoutCandidateRights.statusCode()).as(refusedWithoutCandidateRights.body()).isEqualTo(409);
            assertThat(refusedWithoutCandidateRights.body()).contains("QUALITY_SUCCESSOR_NOT_SELECTED");
            HttpResponse<String> deniedCandidateRights = send(base, "POST", applyPath,
                    JSON.writeValueAsString(applyBody), OWNER, PERMISSIONS);
            assertThat(deniedCandidateRights.statusCode()).as(deniedCandidateRights.body()).isEqualTo(403);
            assertThat(deniedCandidateRights.body()).contains("RIGHTS_DENIED");
            assertThat(projects.currentRevision(TENANT, OWNER, projectId).revisionId()).isEqualTo(originalRevision.revisionId());

            // The optimization output owns no inherited rights; this fixture grants an independent current decision.
            admitted.add((String) chosen.get("artifactId"));
            sourceUseDeniedArtifacts.add((String) chosen.get("artifactId"));
            HttpResponse<String> deniedCurrentSourceUse = send(base, "POST", applyPath,
                    JSON.writeValueAsString(qualityProjectApplyBody("quality-source-use-denied",
                            originalRevision.revisionId(), choice)), OWNER, PERMISSIONS);
            assertThat(deniedCurrentSourceUse.statusCode()).as(deniedCurrentSourceUse.body()).isEqualTo(404);
            assertThat(deniedCurrentSourceUse.body()).contains("SOURCE_VERSION_NOT_FOUND");
            sourceUseDeniedArtifacts.remove((String) chosen.get("artifactId"));
            HttpResponse<String> appliedResponse = send(base, "POST", applyPath, JSON.writeValueAsString(applyBody), OWNER, PERMISSIONS);
            assertThat(appliedResponse.statusCode()).as(appliedResponse.body()).isEqualTo(201);
            Map<String, Object> applied = read(appliedResponse.body());
            assertThat(applied).containsEntry("requestId", "quality-apply").containsEntry("replayed", false)
                    .containsKey("ownerRequestId");
            Revision applyRevision = projects.currentRevision(TENANT, OWNER, projectId);
            assertThat(applyRevision.revisionId()).isEqualTo(applied.get("applyRevisionId"));
            assertThat(applyRevision.parentRevisionId()).isEqualTo(originalRevision.revisionId());
            Clip appliedClip = applyRevision.timelines().getFirst().graph().clips().getFirst();
            assertThat(appliedClip).isEqualTo(new Clip(originalClip.clipId(), originalClip.sceneId(), originalClip.trackId(),
                    new SourceVersion((String) chosen.get("artifactId"), (String) chosen.get("artifactVersionId")),
                    originalClip.sourceIn(), originalClip.sourceOut(), originalClip.storyStart(), originalClip.storyDuration(),
                    originalClip.videoSourceProvenance(), originalClip.registeredCreditSource(), originalClip.fileNarrationSource()));

            // Exact durable receipt replay remains reconcilable after the candidate's rights are revoked.
            revokedArtifacts.add((String) chosen.get("artifactId"));
            HttpResponse<String> applyReplay = send(base, "POST", applyPath, JSON.writeValueAsString(applyBody), OWNER, PERMISSIONS);
            assertThat(applyReplay.statusCode()).as(applyReplay.body()).isEqualTo(200);
            assertThat(read(applyReplay.body())).containsEntry("replayed", true)
                    .containsEntry("applyRevisionId", applied.get("applyRevisionId"));
            Map<String, Object> sameCallerIdDifferentChoice = qualityProjectApplyBody("quality-apply",
                    originalRevision.revisionId(), secondChoice);
            HttpResponse<String> reusedApplyId = send(base, "POST", applyPath,
                    JSON.writeValueAsString(sameCallerIdDifferentChoice), OWNER, PERMISSIONS);
            assertThat(reusedApplyId.statusCode()).as(reusedApplyId.body()).isEqualTo(409);
            assertThat(reusedApplyId.body()).contains("QUALITY_APPLY_REQUEST_ID_REUSED");
            assertThat(projects.currentRevision(TENANT, OWNER, projectId).revisionId())
                    .as("a caller request ID cannot bind to a second local-choice digest")
                    .isEqualTo(applyRevision.revisionId());
            Map<String, Object> staleApply = qualityProjectApplyBody("quality-apply-stale", originalRevision.revisionId(), choice);
            HttpResponse<String> stale = send(base, "POST", applyPath, JSON.writeValueAsString(staleApply), OWNER, PERMISSIONS);
            assertThat(stale.statusCode()).isEqualTo(409);
            assertThat(stale.body()).contains("QUALITY_APPLY_HEAD_MOVED");

            Map<String, Object> undoBody = new LinkedHashMap<>();
            undoBody.put("requestId", "quality-undo");
            undoBody.put("expectedHeadRevisionId", applyRevision.revisionId());
            undoBody.put("applyRevisionId", applyRevision.revisionId());
            undoBody.put("previousRevisionId", originalRevision.revisionId());
            undoBody.put("applyRequestId", "quality-apply");
            undoBody.put("choiceReceipt", choice);
            String undoPath = qualityProjectClipPath(projectId, "timeline-quality", "clip-quality", "undo");
            revokedArtifacts.add(source.artifactId());
            Map<String, Object> freshUndoWithoutOriginalRights = new LinkedHashMap<>(undoBody);
            freshUndoWithoutOriginalRights.put("requestId", "quality-undo-without-original-rights");
            HttpResponse<String> deniedOriginalRightsUndo = send(base, "POST", undoPath,
                    JSON.writeValueAsString(freshUndoWithoutOriginalRights), OWNER, PERMISSIONS);
            assertThat(deniedOriginalRightsUndo.statusCode()).as(deniedOriginalRightsUndo.body()).isEqualTo(403);
            assertThat(deniedOriginalRightsUndo.body()).contains("RIGHTS_REVOKED");
            assertThat(projects.currentRevision(TENANT, OWNER, projectId).revisionId()).isEqualTo(applyRevision.revisionId());
            revokedArtifacts.remove(source.artifactId());
            HttpResponse<String> undoneResponse = send(base, "POST", undoPath, JSON.writeValueAsString(undoBody), OWNER, PERMISSIONS);
            assertThat(undoneResponse.statusCode()).as(undoneResponse.body()).isEqualTo(201);
            Map<String, Object> undone = read(undoneResponse.body());
            Revision restored = projects.currentRevision(TENANT, OWNER, projectId);
            assertThat(restored.revisionId()).isEqualTo(undone.get("restoredRevisionId"));
            assertThat(restored.parentRevisionId()).isEqualTo(applyRevision.revisionId());
            assertThat(restored.timelines().getFirst().graph().clips().getFirst()).isEqualTo(originalClip);
            revokedArtifacts.add(source.artifactId());
            HttpResponse<String> undoReplay = send(base, "POST", undoPath, JSON.writeValueAsString(undoBody), OWNER, PERMISSIONS);
            assertThat(undoReplay.statusCode()).as(undoReplay.body()).isEqualTo(200);
            assertThat(read(undoReplay.body())).containsEntry("replayed", true)
                    .containsEntry("restoredRevisionId", restored.revisionId());
            revokedArtifacts.remove(source.artifactId());
            Map<String, Object> mismatchedUndo = new LinkedHashMap<>(undoBody);
            mismatchedUndo.put("requestId", "quality-undo-replay-conflict");
            HttpResponse<String> undoConflict = send(base, "POST", undoPath, JSON.writeValueAsString(mismatchedUndo), OWNER, PERMISSIONS);
            assertThat(undoConflict.statusCode()).isEqualTo(409);
        } finally {
            sourceUseDeniedArtifacts.clear();
            server.stop(0);
            runtime.close();
        }
    }

    // ------------------------------------------------------------------ faults

    @Test
    void invalidBoundsAreRefusedWith422BeforeAnythingIsLookedUpOrRun() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            String missing = "no-such-artifact";
            String version = "sha256:" + "0".repeat(64);
            int baseline = artifactCount(runtime);
            List<Map<String, Object>> badTargets = List.of(
                    minBytes("ssim", 1.5), minBytes("ssim", 0.2), minBytes("ssim", 1.0), minBytes("psnr", 5.0),
                    minBytes("psnr", 200.0), maxQuality("psnr", 10), maxQuality("psnr", 1L << 40),
                    Map.of("type", "MIN_BYTES_AT_QUALITY", "metric", "vmaf", "minQuality", 0.9),
                    Map.of("type", "SMALLEST_POSSIBLE", "metric", "ssim", "minQuality", 0.9));
            int n = 0;
            for (Map<String, Object> target : badTargets) {
                HttpResponse<String> refused = send(base, "POST", OPTIMIZATIONS, body("bad-" + n++, "lin-bad", missing,
                        version, target, 16, 40, 4), OWNER, PERMISSIONS);
                assertThat(refused.statusCode()).as(target + " " + refused.body()).isEqualTo(422);
                assertThat(refused.body()).contains("QUALITY_PARAMETER_OUT_OF_RANGE");
            }
            int[][] badSearch = {{5, 40, 4}, {16, 99, 4}, {30, 20, 4}, {16, 40, 0}, {16, 40, 9}, {16, 40, 100}};
            for (int[] search : badSearch) {
                HttpResponse<String> refused = send(base, "POST", OPTIMIZATIONS, body("bad-" + n++, "lin-bad", missing,
                        version, minBytes("ssim", 0.9), search[0], search[1], search[2]), OWNER, PERMISSIONS);
                assertThat(refused.statusCode()).as(List.of(search[0], search[1], search[2]) + " " + refused.body())
                        .isEqualTo(422);
                assertThat(refused.body()).contains("QUALITY_PARAMETER_OUT_OF_RANGE");
            }
            Map<String, Object> hugeAttempts = new LinkedHashMap<>(bodyMap("bad-huge", "lin-bad", missing, version,
                    minBytes("ssim", 0.9), 16, 40, 4));
            hugeAttempts.put("search", Map.of("maxAttempts", 99_999_999_999L));
            assertThat(send(base, "POST", OPTIMIZATIONS, JSON.writeValueAsString(hugeAttempts), OWNER, PERMISSIONS)
                    .statusCode()).isEqualTo(422);
            for (String id : List.of("has space", "", "x".repeat(101))) {
                HttpResponse<String> refused = send(base, "POST", OPTIMIZATIONS, body(id, "lin-bad", missing, version,
                        minBytes("ssim", 0.9), 16, 40, 4), OWNER, PERMISSIONS);
                assertThat(refused.statusCode()).as("requestId '" + id + "'").isEqualTo(422);
            }
            assertThat(send(base, "POST", OPTIMIZATIONS, body("bad-lineage", "bad lineage!", missing, version,
                    minBytes("ssim", 0.9), 16, 40, 4), OWNER, PERMISSIONS).statusCode()).isEqualTo(422);
            // Shape errors are plain 400s: unknown fields are not ignored.
            Map<String, Object> extra = new LinkedHashMap<>(bodyMap("bad-extra", "lin-bad", missing, version,
                    minBytes("ssim", 0.9), 16, 40, 4));
            extra.put("principalId", "someone-else");
            assertThat(send(base, "POST", OPTIMIZATIONS, JSON.writeValueAsString(extra), OWNER, PERMISSIONS)
                    .statusCode()).isEqualTo(400);
            assertThat(port.encodes.get()).isZero();
            assertThat(artifactCount(runtime)).isEqualTo(baseline);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void rightsOwnershipPermissionsAndNonVideoSourcesAreRefusedWithNothingRunOrRegistered() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source.mp4", "video/mp4", sourceBytes);
            MediaArtifact text = upload(runtime, "note.txt", "text/plain", "not a video".getBytes());
            admitted.add(text.artifactId());
            int baseline = artifactCount(runtime);
            String request = body("r-1", "lin-r", source, minBytes("ssim", 0.9), 16, 40, 4);

            HttpResponse<String> noRights = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(noRights.statusCode()).as(noRights.body()).isEqualTo(403);
            assertThat(noRights.body()).contains("RIGHTS_DENIED").contains(source.artifactId());
            admitted.add(source.artifactId());
            unavailable.set(true);
            HttpResponse<String> down = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(down.statusCode()).as(down.body()).isEqualTo(503);
            assertThat(down.body()).contains("RIGHTS_AUTHORITY_UNAVAILABLE");
            unavailable.set(false);

            // Another principal of the same tenant cannot see the version: 404, never 403.
            HttpResponse<String> foreign = send(base, "POST", OPTIMIZATIONS, request, OTHER, PERMISSIONS);
            assertThat(foreign.statusCode()).as(foreign.body()).isEqualTo(404);
            assertThat(foreign.body()).contains("SOURCE_VERSION_NOT_FOUND");
            HttpResponse<String> stale = send(base, "POST", OPTIMIZATIONS, body("r-stale", "lin-r", source.artifactId(),
                    "sha256:" + "3".repeat(64), minBytes("ssim", 0.9), 16, 40, 4), OWNER, PERMISSIONS);
            assertThat(stale.statusCode()).isEqualTo(404);

            // Permissions: both artifact read and create, and the project write permission.
            for (Set<String> missing : List.of(
                    Set.of("media:project:dev:write", "media:artifact:read"),
                    Set.of("media:project:dev:write", "media:artifact:create"),
                    Set.of("media:project:dev:read", "media:artifact:read", "media:artifact:create"))) {
                assertThat(send(base, "POST", OPTIMIZATIONS, request, OWNER, missing).statusCode())
                        .as(missing.toString()).isEqualTo(403);
            }
            assertThat(send(base, "GET", "/dev/v1/quality/lineages/lin-r", null, OWNER,
                    Set.of("media:project:dev:read")).statusCode()).isEqualTo(403);

            HttpResponse<String> notVideo = send(base, "POST", OPTIMIZATIONS, body("r-text", "lin-t", text,
                    minBytes("ssim", 0.9), 16, 40, 4), OWNER, PERMISSIONS);
            assertThat(notVideo.statusCode()).as(notVideo.body()).isEqualTo(422);
            assertThat(notVideo.body()).contains("SOURCE_FORMAT_NOT_SUPPORTED");
            assertThat(port.encodes.get()).isZero();
            assertThat(artifactCount(runtime)).as("no refused request registered anything").isEqualTo(baseline);

            // A good run, then revocation: even the replay of the completed request is refused.
            assertThat(send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS).statusCode()).isEqualTo(201);
            int encodes = port.encodes.get();
            revoked.set(true);
            HttpResponse<String> afterRevocation = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(afterRevocation.statusCode()).as(afterRevocation.body()).isEqualTo(403);
            assertThat(afterRevocation.body()).contains("RIGHTS_REVOKED");
            assertThat(port.encodes.get()).isEqualTo(encodes);

            // The lineage and the report belong to their owner only.
            assertThat(send(base, "GET", "/dev/v1/quality/lineages/lin-r", null, OTHER, PERMISSIONS).statusCode())
                    .isEqualTo(404);
            assertThat(send(base, "POST", "/dev/v1/quality/lineages/lin-r/undo", undoBody("u-1", "sha256:" + "4".repeat(64)),
                    OTHER, PERMISSIONS).statusCode()).isEqualTo(404);
            assertThat(send(base, "GET", "/dev/v1/quality/lineages/lin-r", null, OWNER, PERMISSIONS).statusCode())
                    .isEqualTo(200);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void cancellingMidSearchKillsTheEncodeAndRegistersNothingAndTheRetryRunsAgain() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        port.holdFirstEncode.set(true);
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source.mp4", "video/mp4", sourceBytes);
            admitted.add(source.artifactId());
            int baseline = artifactCount(runtime);
            String request = body("cancel-1", "lin-c", source, minBytes("ssim", 0.9), 16, 40, 4);
            assertThat(send(base, "POST", "/dev/v1/quality/optimizations/cancel-1/cancel", "{}", OWNER, PERMISSIONS)
                    .statusCode()).as("nothing is running yet").isEqualTo(404);

            var running = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            assertThat(port.encodeStarted.await(60, TimeUnit.SECONDS)).as("first encode started").isTrue();
            // Another principal cannot cancel it; the owner can.
            assertThat(send(base, "POST", "/dev/v1/quality/optimizations/cancel-1/cancel", "{}", OTHER, PERMISSIONS)
                    .statusCode()).isEqualTo(404);
            HttpResponse<String> cancel = send(base, "POST", "/dev/v1/quality/optimizations/cancel-1/cancel", "{}",
                    OWNER, PERMISSIONS);
            assertThat(cancel.statusCode()).as(cancel.body()).isEqualTo(200);
            HttpResponse<String> cancelled = running.get(60, TimeUnit.SECONDS);
            assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(409);
            assertThat(cancelled.body()).contains("OPTIMIZATION_CANCELLED").contains("CANCELLED");
            assertThat(artifactCount(runtime)).as("a cancelled search registers nothing").isEqualTo(baseline);
            assertThat(send(base, "GET", "/dev/v1/quality/lineages/lin-c", null, OWNER, PERMISSIONS).statusCode())
                    .as("and the head never moved").isEqualTo(404);

            // The same requestId is free again: the retry runs the whole search and registers exactly once.
            HttpResponse<String> retry = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(201);
            assertThat(read(retry.body())).containsEntry("outcome", "SELECTED");
            assertThat(send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS).statusCode()).isEqualTo(200);
            // Once finished it can no longer be cancelled.
            assertThat(send(base, "POST", "/dev/v1/quality/optimizations/cancel-1/cancel", "{}", OWNER, PERMISSIONS)
                    .statusCode()).isEqualTo(404);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void onlyOneSearchCanOwnTheRuntimeOptimizerSlot() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        port.holdFirstEncode.set(true);
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source.mp4", "video/mp4", sourceBytes);
            admitted.add(source.artifactId());
            int artifactCountBeforeSearch = artifactCount(runtime);
            String firstRequest = body("single-flight-1", "lin-single-flight-1", source,
                    minBytes("ssim", 0.9), 16, 40, 4);
            var running = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return send(base, "POST", OPTIMIZATIONS, firstRequest, OWNER, PERMISSIONS); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            assertThat(port.encodeStarted.await(60, TimeUnit.SECONDS)).as("first encode started").isTrue();

            HttpResponse<String> status = send(base, "GET", "/dev/v1/quality/status", null, OWNER, PERMISSIONS);
            assertThat(status.statusCode()).isEqualTo(200);
            Map<String, Object> statusView = read(status.body());
            assertThat(statusView.get("activeSearches")).isEqualTo(1);
            assertThat(((Number) object(statusView.get("bounds")).get("maxConcurrentSearches")).intValue()).isEqualTo(1);
            assertThat(((Number) object(statusView.get("bounds")).get("maxSearchDurationMillis")).longValue())
                    .isEqualTo(300_000L);

            String secondRequest = body("single-flight-2", "lin-single-flight-2", source,
                    minBytes("ssim", 0.9), 16, 40, 4);
            HttpResponse<String> busy = send(base, "POST", OPTIMIZATIONS, secondRequest, OWNER, PERMISSIONS);
            assertThat(busy.statusCode()).as(busy.body()).isEqualTo(409);
            assertThat(busy.body()).contains("QUALITY_OPTIMIZATION_IN_PROGRESS");
            assertThat(port.encodes).hasValue(1);
            assertThat(artifactCount(runtime)).isEqualTo(artifactCountBeforeSearch);

            HttpResponse<String> cancel = send(base, "POST",
                    "/dev/v1/quality/optimizations/single-flight-1/cancel", "{}", OWNER, PERMISSIONS);
            assertThat(cancel.statusCode()).isEqualTo(200);
            assertThat(running.get(60, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
            assertThat(artifactCount(runtime)).isEqualTo(artifactCountBeforeSearch);
            HttpResponse<String> idleStatus = send(base, "GET", "/dev/v1/quality/status", null, OWNER, PERMISSIONS);
            assertThat(read(idleStatus.body()).get("activeSearches")).isEqualTo(0);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void revocationAfterAnEncodeRefusesOutputAndHeadRegistration() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        port.afterEncode = () -> revoked.set(true);
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source.mp4", "video/mp4", sourceBytes);
            admitted.add(source.artifactId());
            int baseline = artifactCount(runtime);
            String request = body("revoke-during-encode", "lin-race", source, minBytes("ssim", 0.9), 24, 24, 1);
            HttpResponse<String> refused = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(port.encodes).hasValue(1);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
            assertThat(refused.body()).contains("RIGHTS_REVOKED");
            assertThat(artifactCount(runtime)).isEqualTo(baseline);
            assertThat(send(base, "GET", "/dev/v1/quality/lineages/lin-race", null, OWNER, PERMISSIONS).statusCode())
                    .isEqualTo(404);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void aKilledEncodeIsAnUnknownOutcomeWithNothingRegisteredAndTheRetryRegistersExactlyOnce() throws Exception {
        MediaRuntime runtime = runtime();
        Port port = new Port();
        port.killNextEncode.set(true);
        HttpServer server = server(runtime, port);
        try {
            String base = base(server);
            MediaArtifact source = upload(runtime, "source.mp4", "video/mp4", sourceBytes);
            admitted.add(source.artifactId());
            int baseline = artifactCount(runtime);
            String request = body("kill-1", "lin-k", source, minBytes("ssim", 0.9), 16, 40, 4);
            HttpResponse<String> unknown = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(503);
            assertThat(unknown.body()).contains("OPTIMIZATION_OUTCOME_UNKNOWN").contains("\"outcome\":\"UNKNOWN\"");
            assertThat(artifactCount(runtime)).isEqualTo(baseline);
            HttpResponse<String> retry = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(201);
            HttpResponse<String> replay = send(base, "POST", OPTIMIZATIONS, request, OWNER, PERMISSIONS);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(object(read(replay.body()).get("reportArtifact")).get("artifactId"))
                    .isEqualTo(object(read(retry.body()).get("reportArtifact")).get("artifactId"));
            assertThat(send(base, "GET", "/dev/v1/quality/lineages/lin-k", null, OWNER, PERMISSIONS).statusCode())
                    .isEqualTo(200);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    // ------------------------------------------------------------------ helpers

    private HttpServer server(MediaRuntime runtime, MediaDevVideoRuntime.ProcessPort port) throws Exception {
        referenceArtifact = upload(runtime, "reference.mkv", "video/x-matroska", referenceBytes);
        admitted.add(referenceArtifact.artifactId());
        projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore(), true);
        HttpServer server = MediaDevProjectRenderHttpTest.server(runtime, projects, null);
        server.removeContext("/");
        MediaDevRequestLedger ledger = MediaDevRequestLedger.inMemory();
        MediaDevVideoRuntime video = new MediaDevVideoRuntime(runtime, ffmpeg, ffprobe, resolver,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), ledger, port, null);
        MediaDevQualityOptimizationRuntime quality = new MediaDevQualityOptimizationRuntime(video, ledger,
                new InMemoryMediaHeadLedger());
        MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, projects).withDevQuality(quality);
        server.createContext("/", new MediaSecurityFilter(handler, "dev", Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_DEV_JWT_HMAC_SECRET", "test-only-dev-project-secret-at-least-32-bytes"),
                java.time.Clock.fixed(java.time.Instant.parse("2026-11-13T20:00:00Z"), java.time.ZoneOffset.UTC)));
        return server;
    }

    private static MediaRuntime runtime() throws Exception {
        Path root = Files.createTempDirectory("media-dev-quality-http-store-");
        return runtime(root, new LocalMediaRuntimeSupport.FileArtifactStore(root));
    }

    private static MediaRuntime runtime(Path root, LocalMediaRuntimeSupport.FileArtifactStore store) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 64L * 1024 * 1024, Duration.ofSeconds(2),
                        2, "", "", true, false, root, 0, MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT,
                        MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT),
                store, new LocalMediaRuntimeSupport.JobStore(false), new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)), MediaLifecyclePublisher.disabled(),
                List.of(new MediaDevProjectRenderHttpTest.NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), sourceUseAuthority(), null,
                java.time.Clock.systemUTC());
    }

    private static MediaSourceAuthorizationContracts.Authority sourceUseAuthority() {
        return new MediaSourceAuthorizationContracts.Authority() {
            private final AtomicInteger decisions = new AtomicInteger();
            @Override public String authorityId() { return "j19-test-project-source-policy"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (sourceUseDeniedArtifacts.contains(request.artifactId())) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                if (authenticated == null || !authenticated.tenantId().equals(request.tenantId())
                        || !authenticated.principalId().equals(request.principalId())
                        || request.useMode() != MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE
                        || request.projectReferenceBinding() == null) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                String id = "j19-policy-" + decisions.incrementAndGet();
                java.time.Instant now = java.time.Instant.now();
                var evidence = new MediaSourceAuthorizationContracts.Evidence(authorityId(), id,
                        request.tenantId(), request.principalId(), "j19-test-source-owner", request.artifactId(),
                        request.sourceVersion(), request.sourceSha256(), request.operation(), request.purpose(), "", "",
                        request.processingBoundary(), request.processingRegion(), request.providerRetention(),
                        Set.of(request.operation()), Set.of(request.processingRegion()), Set.of(request.providerRetention()),
                        id + "-rights", id + "-policy", id + "-project-policy", "fixture-policy-v1",
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", "j19-test-source-clock", 0, now, now.plusSeconds(300), request.sourceVersionId(),
                        request.useMode(), request.projectReferenceBinding(), null);
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (expectedEvidence == null || !expectedEvidence.matches(request)) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence);
            }
        };
    }

    private static int artifactCount(MediaRuntime runtime) throws Exception {
        try (var files = Files.walk(Path.of(runtime.config().localStorageRoot().toString()))) {
            return (int) files.filter(Files::isRegularFile).count();
        }
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes)
            throws Exception {
        return upload(runtime, name, contentType, bytes, null);
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes,
                                        String workspaceId) throws Exception {
        String digest = sha256(bytes);
        var request = new UploadRequest(TENANT, OWNER, name, contentType, bytes.length, digest,
                "INTERNAL", Duration.ofMinutes(30), Map.of());
        if (workspaceId == null) {
            var session = runtime.beginUpload(request, "fixture-" + digest);
            int chunk = runtime.config().maximumChunkBytes();
            int index = 0;
            for (int offset = 0; offset < bytes.length; offset += chunk, index++) {
                runtime.appendChunk(TENANT, OWNER, session.uploadId(), index,
                        java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)));
            }
            return runtime.completeUpload(TENANT, OWNER, session.uploadId());
        }
        var actor = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(TENANT, OWNER,
                java.time.Instant.now(),
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
        var session = runtime.beginUpload(request, "fixture-" + digest, actor, "fixture-" + digest, workspaceId);
        int chunk = runtime.config().maximumChunkBytes();
        int index = 0;
        for (int offset = 0; offset < bytes.length; offset += chunk, index++) {
            runtime.appendUploadChunk(actor, session.uploadId(), index,
                    java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)));
        }
        return runtime.completeUpload(actor, session.uploadId());
    }

    private static byte[] content(MediaRuntime runtime, String artifactId) throws Exception {
        MediaArtifact artifact = runtime.artifact(TENANT, OWNER, artifactId).orElseThrow();
        var out = new java.io.ByteArrayOutputStream();
        runtime.copyArtifactContent(TENANT, OWNER, artifactId, artifact.version(), out, 64L << 20).orElseThrow();
        return out.toByteArray();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Map<String, Object> minBytes(String metric, double minQuality) {
        return Map.of("type", "MIN_BYTES_AT_QUALITY", "metric", metric, "minQuality", minQuality);
    }

    private static Map<String, Object> maxQuality(String metric, long maxBytes) {
        return Map.of("type", "MAX_QUALITY_UNDER_BYTES", "metric", metric, "maxBytes", maxBytes);
    }

    private static Map<String, Object> stableReport(Map<String, Object> report) {
        Map<String, Object> stable = new LinkedHashMap<>(report);
        stable.remove("candidateArtifactVersionRef");
        if (stable.get("attempts") instanceof List<?> attempts) {
            stable.put("attempts", attempts.stream().map(attemptValue -> {
                Map<String, Object> attempt = new LinkedHashMap<>(object(attemptValue));
                attempt.remove("candidateArtifactVersionRef");
                return attempt;
            }).toList());
        }
        return stable;
    }

    private static void assertCandidateVersionBound(Map<String, Object> report, Map<String, Object> chosen) {
        Map<String, Object> reference = object(report.get("candidateArtifactVersionRef"));
        assertThat(reference).containsEntry("artifactId", chosen.get("artifactId"))
                .containsEntry("artifactVersionId", chosen.get("artifactVersionId"))
                .containsEntry("sha256", chosen.get("sha256"));
        Map<String, Object> selectedAttempt = ((List<?>) report.get("attempts")).stream()
                .map(attempt -> object(attempt))
                .filter(attempt -> attempt.get("attempt").equals(report.get("chosenAttempt")))
                .findFirst().orElseThrow();
        assertThat(selectedAttempt.get("candidateArtifactVersionRef")).isEqualTo(reference);
    }

    private static String qualityProjectClipPath(String projectId, String timelineId, String clipId, String action) {
        return "/dev/v1/quality/projects/" + projectId + "/timelines/" + timelineId + "/clips/" + clipId + "/" + action;
    }

    private static Map<String, Object> qualityProjectApplyBody(String requestId, String expectedHead,
                                                                Map<String, Object> choice) {
        return Map.of("requestId", requestId, "expectedHeadRevisionId", expectedHead, "choiceReceipt", choice);
    }

    private String body(String requestId, String lineageId, MediaArtifact source, Map<String, Object> target,
                        int crfMin, int crfMax, int attempts) throws Exception {
        return body(requestId, lineageId, source.artifactId(), source.versionId(), target, crfMin, crfMax, attempts);
    }

    private String body(String requestId, String lineageId, String artifactId, String version,
                        Map<String, Object> target, int crfMin, int crfMax, int attempts) throws Exception {
        return JSON.writeValueAsString(bodyMap(requestId, lineageId, artifactId, version, target, crfMin, crfMax, attempts));
    }

    private Map<String, Object> bodyMap(String requestId, String lineageId, String artifactId, String version,
                                        Map<String, Object> target, int crfMin, int crfMax, int attempts) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("lineageId", lineageId);
        body.put("artifactId", artifactId);
        body.put("artifactVersionId", version);
        body.put("reference", Map.of("artifactId", referenceArtifact.artifactId(),
                "artifactVersionId", referenceArtifact.versionId(), "provenanceRef", "fixture.j19.lossless-reference.v1"));
        body.put("target", target);
        body.put("search", Map.of("crfMin", crfMin, "crfMax", crfMax, "maxAttempts", attempts));
        return body;
    }

    private static Map<String, Object> sourceRelativeBodyMap(String requestId, String lineageId, MediaArtifact source,
                                                              Map<String, Object> target, int crfMin, int crfMax,
                                                              int attempts) {
        return sourceRelativeBodyMap(requestId, lineageId, source.artifactId(), source.versionId(), target,
                crfMin, crfMax, attempts);
    }

    private static Map<String, Object> sourceRelativeBodyMap(String requestId, String lineageId,
                                                              String artifactId, String version,
                                                              Map<String, Object> target, int crfMin, int crfMax,
                                                              int attempts) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("lineageId", lineageId);
        body.put("artifactId", artifactId);
        body.put("artifactVersionId", version);
        body.put("comparisonBasis", "SOURCE_RELATIVE_ENCODING_FIDELITY");
        body.put("target", target);
        body.put("search", Map.of("crfMin", crfMin, "crfMax", crfMax, "maxAttempts", attempts));
        return body;
    }

    private static String undoBody(String requestId, String expectedHead) throws Exception {
        return JSON.writeValueAsString(Map.of("requestId", requestId, "expectedHeadArtifactVersionId", expectedHead));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> attemptsOf(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.get("attempts");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(Map<String, Object> lineage) {
        return (List<Map<String, Object>>) lineage.get("events");
    }

    private static double num(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).doubleValue();
    }

    private static void deleteTree(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (java.io.IOException ignored) { }
    }
}
