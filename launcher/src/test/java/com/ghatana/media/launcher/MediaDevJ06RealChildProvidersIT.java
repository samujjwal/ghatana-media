package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.GroundingDinoDetector;
import com.ghatana.audio.video.vision.local.LocalVisionSidecarProcess;
import com.ghatana.media.runtime.MediaRuntimeContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.runtime.MediaRuntimeContracts.*;
import static com.ghatana.media.runtime.MediaSourceAuthorizationContracts.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DEV-only provider-contract probe. The two real child results are observed independently.
 * The canonical parent remains unadmitted without an independently qualified authority.
 */
@EnabledIfEnvironmentVariable(named = "MEDIA_DINO_SMOKE_MODEL_DIR", matches = ".+")
class MediaDevJ06RealChildProvidersIT {
    private static final String VIDEO_SHA = "7c8b7066110f514a359a542e7747ffaeb66542e965281f3fad1599a9ee8b2e08";
    private static final String TENANT = "j06-dev-tenant", OWNER = "j06-dev-owner";
    private static final String PURPOSE = "grounded-answer";
    private static final String CAPABILITY = "media.multimodal.analyze.cross-modal";
    private static final String OPERATION = "media.operation.capability.media-multimodal-analyze-cross-modal";

    @TempDir Path scratch;

    @Test
    void realChildObservationsBindToGeneratedSourceClockWithoutAdmittingParent() throws Exception {
        Path repo = Path.of(System.getenv("MEDIA_DINO_SMOKE_REPO")).toAbsolutePath();
        Path python = Path.of(System.getenv("MEDIA_DINO_SMOKE_PYTHON")).toAbsolutePath();
        Path model = Path.of(System.getenv("MEDIA_DINO_SMOKE_MODEL_DIR")).toAbsolutePath();
        Path original = repo.resolve("examples/media-reference-pack/j06-generated-grounded-v1/prepared/j06-grounded-geometry.mp4");
        assertThat(sha(Files.readAllBytes(original))).isEqualTo(VIDEO_SHA);
        // Exercise the exact catalogued AAC bytes, including the padded final frame.
        Path videoFile = original;
        byte[] video = Files.readAllBytes(videoFile);
        String videoSha = sha(video);
        Path probe = scratch.resolve("probe.json"), frames = scratch.resolve("frames.json"), frameFile = scratch.resolve("first.png");
        run(probe, "/usr/bin/ffprobe", "-v", "error", "-show_entries",
                "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate",
                "-of", "json", videoFile.toString());
        var clock = MediaDevGroundedClock.parse(Files.readAllBytes(probe), videoSha);
        assertThat(clock.video().present()).isTrue();
        assertThat(clock.audio().present()).isTrue();
        assertThat(clock.containerStartMicros()).isZero();
        assertThat(clock.audio().startPts()).isZero();
        assertThat(clock.audio().timebase()).isEqualTo("1/24000");
        assertThat(clock.containerDurationMicros()).isEqualTo(15_000_000L);
        run(frames, "/usr/bin/ffprobe", "-v", "error", "-select_streams", "v:0", "-show_frames",
                "-show_entries", "frame=best_effort_timestamp", "-of", "json", videoFile.toString());
        var frameList = JsonMapper.builder().build().readTree(Files.readAllBytes(frames)).path("frames");
        assertThat(frameList.size()).isPositive();
        long pts = frameList.get(0).path("best_effort_timestamp").asLong();
        assertThat(pts).isEqualTo(clock.video().startPts());
        long frameMicros = MediaDevGroundedClock.ticksToMicros(pts, clock.video().timebaseNum(), clock.video().timebaseDen());
        assertThat(frameMicros).isZero();
        run(scratch.resolve("ffmpeg.log"), "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-i",
                videoFile.toString(), "-map", "0:v:0", "-frames:v", "1", "-y", frameFile.toString());
        byte[] frame = Files.readAllBytes(frameFile);
        String clockRef = "sha256:" + sha((VIDEO_SHA + "|" + videoSha + "|" + clock)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, Object> clockMetadata = Map.of("sourceClockId", clock.clockId(),
                "sourceClockTicksPerSecond", 1_000_000L, "sourceDurationTicks", clock.containerDurationMicros(),
                "sourceClockMappingEvidenceRef", clockRef, "sourceAudioPtsOrigin", 0L,
                "sourceAudioTimeBaseNumerator", 1L, "sourceAudioTimeBaseDenominator", 24_000L);
        var source = artifact("generated-video", "video/mp4", video, clockMetadata);
        var frameSource = artifact("generated-frame-0", "image/png", frame, clockMetadata);
        var actor = new AuthenticatedPrincipal(TENANT, OWNER, Instant.now());
        Path modelRoot = Path.of(System.getProperty("user.home"), ".local/share/ghatana-media");
        String whisper = System.getenv().getOrDefault("MEDIA_WHISPER_CPP_BIN",
                modelRoot.resolve("runtimes/whisper.cpp-src/build-vulkan/bin/whisper-cli").toString());
        try (var stt = LocalWhisperCppSttProvider.fromEnvironment(Map.of(
                     "MEDIA_LOCAL_MODEL_ROOT", modelRoot.toString(), "MEDIA_WHISPER_CPP_BIN", whisper,
                     "MEDIA_FFMPEG", "/usr/bin/ffmpeg", "MEDIA_FFPROBE", "/usr/bin/ffprobe"));
             var worker = LocalVisionSidecarProcess.start(python,
                     repo.resolve("tools/model-runtimes/vision/grounding_dino_sidecar.py"), model, Duration.ofMinutes(3));
             var vision = new GroundingDinoDetector(worker.client(Duration.ofMinutes(2)), "table").developmentProvider()) {
            assertThat(stt.ready()).isTrue();
            assertThat(vision.ready()).isTrue();
            assertThat(stt.speechToTextProfile().orElseThrow().qualification())
                    .isEqualTo(com.ghatana.media.runtime.MediaSpeechToTextAdmission.ProfileQualification.NOT_QUALIFIED);
            assertThat(vision.productionEligible()).isFalse();
            var children = List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("speech", JobType.SPEECH_TO_TEXT,
                            source.artifactId(), source.version().value(), source.sha256(), stt.providerId(), Map.of()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            frameSource.artifactId(), frameSource.version().value(), frameSource.sha256(),
                            vision.providerId(), Map.of()));
            var spec = new MultimodalOperationSpec(MultimodalOperationSpec.SPEC_VERSION, CAPABILITY, OPERATION, 1,
                    source.artifactId(), source.version().value(), source.sha256(), children,
                    new MultimodalOperationSpec.SourceClockBinding(clockRef, 1_000_000, 0,
                            clock.clockId(), clock.containerDurationMicros()),
                    Map.of("sourceVersionId", source.versionId(), "childVersionIds",
                            Map.of("speech", source.versionId(), "vision", frameSource.versionId()),
                            "analysisRequest", Map.of("dimensions", List.of("speech", "vision"), "criteria",
                                    Map.of("subjectRefs", List.of("generated-shapes"), "analysisMethodRef", "dev-observe",
                                            "profileRef", "dev-only", "configurationDigest", clockRef,
                                            "purposeRef", PURPOSE))));
            var parent = new ProcessingJobRequest("j06-parent", TENANT, OWNER, "j06-correlation",
                    source.artifactId(), source.version().value(), JobType.MULTIMODAL, "",
                    Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()), null, OPERATION, 1L);
            assertThat(spec.matchesRequest(parent, source)).isTrue();
            // No deployed multimodal qualification or grounded-publication authority is supplied.
            var unavailable = new SourceGroundedCrossModalResultPublisher.Authority() {
                @Override public java.util.Optional<SourceGroundedCrossModalResultPublisher.Resolved> resolve(
                        ProcessingContext c, ProviderAttemptContext a, List<ProcessingJob> jobs, int limit) {
                    return java.util.Optional.empty();
                }
                @Override public boolean current(ProcessingContext c, ProviderAttemptContext a,
                        AuthenticatedPrincipal p, com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ResultContent content) {
                    return false;
                }
            };
            var publisher = new SourceGroundedCrossModalResultPublisher(nullPort(), unavailable, 4096, 1024, Duration.ofMinutes(1));
            assertThat(publisher.admits(parent, source, MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID,
                    "multimodal-delegating-v1", actor, Instant.now())).isFalse();
            // Execute each actual typed provider independently under an exact, test-only source authority.
            var rights = new FixtureRights(actor, clockRef, Map.of(source.artifactId(), new Bound(source, video, stt),
                    frameSource.artifactId(), new Bound(frameSource, frame, vision)));
            var speechResult = observe(stt, source, video, JobType.SPEECH_TO_TEXT, rights, actor);
            assertThat(speechResult.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat((String) speechResult.result().get("text")).isNotBlank();
            var timed = (List<?>) speechResult.result().get("timedObservations");
            assertThat(timed).isEqualTo(List.of(MultimodalOperationSpec.timedObservation(
                    "transcript-span", 0, 15_000_000L, clock.clockId(), 1_000_000)));
            var visionResult = observe(vision, frameSource, frame, JobType.VISION, rights, actor);
            assertThat(visionResult.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(visionResult.provenanceDigest()).isEqualTo(frameSource.sha256());
            assertThat(visionResult.result().get("detections")).isInstanceOf(List.class);
            // The frame result is a single image observation at the decoded source PTS.
            assertThat(frameMicros).isBetween(0L, clock.containerDurationMicros() - 1);
            assertThat(spec.sourceClock().clockId()).isEqualTo(clock.clockId());
            var pin = clock.pin(source.versionId(), source.sha256());
            clock.requireBound(pin, pin, "VISION");
            assertThatThrownBy(() -> clock.requireBound(pin, new MediaDevGroundedClock.Pin(source.versionId(),
                    source.sha256(), "different-clock", 0, 1, 1_000_000), "VISION"))
                    .isInstanceOf(MediaDevGroundedClock.ClockBindingException.class);
            assertThatThrownBy(() -> observe(stt, source, frame, JobType.SPEECH_TO_TEXT, rights, actor))
                    .isInstanceOf(SecurityException.class);
            rights.revoked = true;
            assertThatThrownBy(() -> observe(vision, frameSource, frame, JobType.VISION, rights, actor))
                    .isInstanceOf(SecurityException.class);
        }
    }

    private record Bound(MediaArtifact artifact, byte[] bytes, MediaProcessingProvider provider) { }

    /** Restricted to these test-owned generated bytes. It never grants runtime qualification. */
    private static final class FixtureRights implements Authority {
        private final AuthenticatedPrincipal owner;
        private final String clockRef;
        private final Map<String, Bound> sources;
        private volatile boolean revoked;
        FixtureRights(AuthenticatedPrincipal owner, String clockRef, Map<String, Bound> sources) {
            this.owner = owner; this.clockRef = clockRef; this.sources = sources;
        }
        @Override public String authorityId() { return "j06-test-only-source-authority"; }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public Decision resolve(Request r, AuthenticatedPrincipal p) {
            Bound bound = sources.get(r.artifactId());
            if (revoked || !owner.equals(p) || bound == null || !TENANT.equals(r.tenantId())
                    || !OWNER.equals(r.principalId()) || !PURPOSE.equals(r.purpose())
                    || !bound.artifact.versionId().equals(r.sourceVersionId())
                    || !bound.artifact.version().equals(r.sourceVersion())
                    || !bound.artifact.sha256().equals(r.sourceSha256()) || !sha(bound.bytes).equals(r.sourceSha256())
                    || !bound.provider.providerId().equals(r.providerId())
                    || !bound.provider.providerVersion().equals(r.providerVersion())
                    || bound.provider.capabilities().stream().noneMatch(type -> type.name().equalsIgnoreCase(r.operation()))
                    || r.processingBoundary() != ProcessingBoundary.LOCAL || !"local".equals(r.processingRegion())
                    || r.providerRetention() != ProviderDataRetention.NONE
                    || !(r.operation().equalsIgnoreCase("speech_to_text") || r.operation().equalsIgnoreCase("vision"))) {
                return new Decision(Status.DENIED, null);
            }
            Instant now = Instant.now();
            var e = new Evidence(authorityId(), "test-rights-" + r.artifactId(), TENANT, OWNER, OWNER,
                    r.artifactId(), r.sourceVersion(), r.sourceSha256(), r.operation(), r.purpose(),
                    r.providerId(), r.providerVersion(), r.processingBoundary(), r.processingRegion(), r.providerRetention(),
                    Set.of(r.operation()), Set.of("local"), Set.of(ProviderDataRetention.NONE), "test-rights-" + r.artifactId(),
                    "test-policy", "", "test-v1", SourceKind.ORIGINAL_NONHUMAN,
                    HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "", clockRef, 0, now, now.plusSeconds(600),
                    r.sourceVersionId(), UseMode.PROCESSING, null);
            return new Decision(Status.ALLOWED, e);
        }
        @Override public Decision revalidate(Request r, Evidence e, AuthenticatedPrincipal p) {
            Decision fresh = resolve(r, p);
            return fresh.status() == Status.ALLOWED && e != null && e.matches(r) && e.expiresAt().isAfter(Instant.now())
                    && fresh.evidence().rightsDecisionId().equals(e.rightsDecisionId())
                    ? new Decision(Status.ALLOWED, e) : new Decision(Status.DENIED, null);
        }
    }

    private static ProviderSubmission observe(MediaProcessingProvider provider, MediaArtifact artifact, byte[] bytes,
            JobType type, FixtureRights rights, AuthenticatedPrincipal actor) throws Exception {
        var request = new ProcessingJobRequest("j06-" + type, TENANT, OWNER, "j06-correlation",
                artifact.artifactId(), artifact.version().value(), type, provider.providerId(), Map.of(),
                new MediaGovernanceContext("", PURPOSE, "local", Set.of("local"), false, false));
        var auth = new MediaSourceAuthorizationContracts.Request(TENANT, OWNER, artifact.artifactId(), artifact.version(),
                artifact.sha256(), type.name(), PURPOSE, provider.providerId(), provider.providerVersion(),
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, artifact.versionId());
        var decision = rights.resolve(auth, actor);
        if (decision.status() != Status.ALLOWED || !sha(bytes).equals(artifact.sha256())) {
            throw new SecurityException("exact test source is not currently authorized");
        }
        var evidence = decision.evidence();
        var context = new ProcessingContext(request, artifact, new Cancellation(), null, (out, limit) -> {
            if (bytes.length > limit || rights.revalidate(auth, evidence, actor).status() != Status.ALLOWED
                    || !sha(bytes).equals(artifact.sha256())) throw new SecurityException("source no longer authorized");
            out.write(bytes);
            return new ArtifactContentReadReceipt(artifact.version(), artifact.sha256(), bytes.length);
        }, evidence, null, Instant.now().plusSeconds(300));
        var fingerprint = com.ghatana.media.runtime.MediaJobRequestFingerprint.compute(request, List.of(
                new com.ghatana.media.runtime.MediaJobRequestFingerprint.ProviderDescriptor(
                        provider.providerId(), provider.providerVersion(), provider.modelVersion(type))));
        var attempt = new ProviderAttemptContext(TENANT, "j06-job-" + type, request.requestId(), 1, 1,
                fingerprint.substring("sha256:".length()));
        return provider.processAttempt(context, attempt).get(310, TimeUnit.SECONDS);
    }

    private static MediaArtifact artifact(String id, String type, byte[] bytes, Map<String, Object> metadata) {
        Instant now = Instant.now();
        return new MediaArtifact(TENANT, OWNER, id, MediaArtifact.issueVersionId(), id, type, bytes.length,
                sha(bytes), "test:" + id, "INTERNAL", now, now.plusSeconds(3600), metadata);
    }

    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void run(Path output, String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectOutput(output.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(45, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("source probe timed out");
        }
        assertThat(p.exitValue()).isZero();
    }

    /** A missing runtime port cannot be used by the absent publication authority. */
    private static com.ghatana.media.runtime.MediaProcessingRuntimePort nullPort() {
        return (com.ghatana.media.runtime.MediaProcessingRuntimePort) java.lang.reflect.Proxy.newProxyInstance(
                MediaDevJ06RealChildProvidersIT.class.getClassLoader(),
                new Class<?>[] {com.ghatana.media.runtime.MediaProcessingRuntimePort.class},
                (proxy, method, args) -> { throw new AssertionError("unadmitted parent must have no runtime effects"); });
    }
}
