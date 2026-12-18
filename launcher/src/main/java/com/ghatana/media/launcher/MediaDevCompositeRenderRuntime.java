package com.ghatana.media.launcher;

import com.ghatana.media.launcher.MediaDevCompositePlan.CaptionMode;
import com.ghatana.media.launcher.MediaDevCompositePlan.Color;
import com.ghatana.media.launcher.MediaDevCompositePlan.GapPolicy;
import com.ghatana.media.launcher.MediaDevCompositePlan.Planned;
import com.ghatana.media.launcher.MediaDevCompositePlan.Spec;
import com.ghatana.media.launcher.MediaDevCompositePlan.Timed;
import com.ghatana.media.launcher.MediaDevSpeechRuntime.SpeechRefusedException;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.production.rendering.ProtectedRecorderToolchain;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.CurrentRegisteredCreditAuthority;
import com.ghatana.media.production.rendering.RecorderToolchainMeasurement;
import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaJ18RenderContracts;
import com.ghatana.media.runtime.MediaTimebase;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.CurrentRightsReadback;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.VerifiedCaptionWebVttCompanion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptStart;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifactKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV_ONLY multitrack composite render (journey J-18, {@code media.dev.outcome-multitrack-finished-master}): one exact
 * immutable project revision is rendered by real FFmpeg into one MP4 (H.264 + AAC, optional mov_text subtitle track)
 * from real VIDEO clips (trimmed, placed, conformed to the output frame rate and geometry), AUDIO clips with per-clip
 * gain and exact placement, WebVTT captions (muxed and/or burned), PNG overlay graphics with position and opacity, and
 * a colour adjustment, registered as an immutable artifact whose {@code sources[]} lineage names every exact source
 * version (so erasure follows it).
 *
 * <p>Truthfulness and safety: every source needs a current ADMITTED PROCESSING rights decision (never self-approved);
 * nothing is retimed, resampled or rounded silently; the produced file is probed and refused unless frame count, codecs,
 * geometry, frame rate and duration match the plan; a cancelled, timed-out, killed or over-budget render registers
 * nothing and leaves no process or temp file behind (a launcher that is killed mid-render leaves an orphan that the next
 * start sweeps). Idempotency comes from the durable request ledger plus the canonical upload idempotency key. A video
 * clip's embedded audio is not used: sound comes only from explicit AUDIO-track clips.
 *
 * <p>Peak protection: the AUDIO tracks are summed to float PCM in a separate FFmpeg pass and measured with the J-17 master
 * DSP ({@link MediaDevMasterDsp}, 8x oversampled true peak). Policy LIMIT (default) caps that sum with the master peak
 * guard at {@code truePeakCeilingDbtp} before it is encoded; REFUSE returns a typed 422 {@code COMPOSITE_AUDIO_CLIPS}
 * instead. The pre- and post-limit true peaks and the gain reduction are recorded in the lineage. A quiet sum is passed
 * to the encoder sample for sample.
 */
final class MediaDevCompositeRenderRuntime implements AutoCloseable {
    private interface EncoderDispatch extends Runnable {
        Process start(ProcessBuilder builder) throws IOException;
    }
    private static final Logger log = LoggerFactory.getLogger(MediaDevCompositeRenderRuntime.class);

    static final String SCHEMA = "media.dev.composite-render.v1";
    static final String LANE = "composite-render";
    static final String ENGINE = "ffmpeg/filter_complex+libx264+aac";
    static final String RECORDER_FFMPEG_PIN_ENV = "MEDIA_DEV_RECORDER_FFMPEG_SHA256";
    static final String RECORDER_FFPROBE_PIN_ENV = "MEDIA_DEV_RECORDER_FFPROBE_SHA256";
    static final String TEMP_ROOT_ENV = "MEDIA_DEV_COMPOSITE_TEMP_ROOT";
    static final String PRESET_ENV = "MEDIA_DEV_COMPOSITE_X264_PRESET";
    static final String MAX_SECONDS_ENV = "MEDIA_DEV_COMPOSITE_MAX_SECONDS";
    static final String MAX_OUTPUT_ENV = "MEDIA_DEV_COMPOSITE_MAX_OUTPUT_BYTES";
    static final String SPACE_RESERVE_ENV = "MEDIA_DEV_COMPOSITE_SPACE_RESERVE_BYTES";
    static final String MAX_SOURCE_ENV = "MEDIA_DEV_COMPOSITE_MAX_SOURCE_BYTES";
    static final String WORK_PREFIX = "media-dev-composite-";
    static final int CANONICAL_AAC_BITRATE_BPS = 128_000;
    private static final int GENERIC_AAC_BITRATE_BPS = 160_000;
    private static final long CLAIM_FENCE_PROCESS_POLL_NANOS = Duration.ofMillis(100).toNanos();
    /**
     * Headroom kept below the requested ceiling when the sum is limited. The encoder (AAC) adds inter-sample overshoot after
     * the guard has measured the float mix; measured on the decoded master with ffmpeg ebur128=peak=true, a 0.1 dB margin
     * left the decoded true peak at -0.9 dBTP against a -1.0 ceiling, so the composite keeps 0.5 dB.
     */
    static final double ENCODE_OVERSHOOT_MARGIN_DB = 0.5;
    private static final Pattern WORK_DIR = Pattern.compile("^" + WORK_PREFIX + "(\\d+)-.*$");
    private static final Pattern READBACK_WEBVTT_TIMING = Pattern.compile(
            "^(?:(\\d{2,}):)?([0-5]\\d):([0-5]\\d)\\.(\\d{3})[ \\t]+-->[ \\t]+"
                    + "(?:(\\d{2,}):)?([0-5]\\d):([0-5]\\d)\\.(\\d{3})(?:[ \\t](.*))?$");
    private static final Set<String> VIDEO_TYPES = Set.of("video/mp4", "video/quicktime", "video/webm", "video/x-matroska");
    private static final Set<String> AUDIO_TYPES = Set.of("audio/wav", "audio/x-wav", "audio/wave", "audio/mpeg",
            "audio/mp4", "audio/aac", "audio/flac", "audio/ogg");
    private static final Set<String> PRESETS = Set.of("ultrafast", "superfast", "veryfast", "faster", "fast", "medium",
            "slow", "slower", "veryslow", "placebo");
    private static final List<String> LINEAGE_KEYS = List.of("renderSchema", "scope", "engine", "projectId", "revisionId",
            "timelineId", "timelineSemanticVersionId", "requestId", "width", "height", "framesPerSecond", "frameCount",
            "durationSeconds", "format", "sources", "parent", "composition", "segments", "encoding", "rightsDecision",
            "annotations", "note");

    /** Server-side ceilings and tool locations. */
    record Config(Path ffmpeg, Path ffprobe, Path tempRoot, Duration timeout, long maxSourceBytes, long maxTotalSourceBytes,
                  long maxOutputBytes, long spaceReserveBytes, int maxClips, double maxSeconds, String preset) {
        Config {
            Objects.requireNonNull(ffmpeg, "ffmpeg");
            Objects.requireNonNull(ffprobe, "ffprobe");
            Objects.requireNonNull(tempRoot, "tempRoot");
            if (!PRESETS.contains(preset)) throw new IllegalArgumentException("unsupported x264 preset");
        }
    }

    /** One composite render request; every parameter is part of the idempotency fingerprint. */
    record Request(String requestId, String projectId, String revisionId, String timelineId, Spec spec,
                   long maxOutputBytes, Map<String, Object> annotations) {
        Request(String requestId, String projectId, String revisionId, String timelineId, Spec spec, long maxOutputBytes) {
            this(requestId, projectId, revisionId, timelineId, spec, maxOutputBytes, Map.of());
        }

        Request {
            annotations = annotations == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(annotations));
            requestId = MediaDevDubSupport.boundedId(requestId, "requestId");
            projectId = MediaDevDubSupport.boundedId(projectId, "projectId");
            revisionId = MediaDevDubSupport.boundedId(revisionId, "revisionId");
            timelineId = MediaDevDubSupport.boundedId(timelineId, "timelineId");
            Objects.requireNonNull(spec, "spec");
        }
    }

    record Result(MediaArtifact artifact, Map<String, Object> lineage, boolean replayed)
            implements MediaDevRenderAdmission.ReplayAware {
        @Override public boolean replayedResult() { return replayed; }
    }

    private record Resolved(Clip clip, TrackKind kind, MediaArtifact artifact) { }

    private record PreparedRender(Revision revision, TimelineSnapshot timeline, Planned planned,
                                  List<Resolved> sources, String requestFingerprint, String sourcePurpose) {
        private PreparedRender {
            sources = List.copyOf(sources);
        }
    }

    /** Renderer-proven readback of one already registered local effect; it carries no upload or job mutation. */
    record RevalidatedRenderOutputEvidence(
            String requestId,
            String requestFingerprint,
            RenderPlanVersionRef resolvedPlan,
            String sourceSnapshotId,
            String sourceSnapshotDigest,
            List<RenderSourceArtifactVersionRef> exactSourceVersionRefs,
            RenderProfileVersionRef renderProfile,
            String outputSlotId,
            String sha256,
            long sizeBytes,
            Map<String, Object> verification,
            Optional<VerifiedCaptionWebVttCompanion> captionCompanion) {
        RevalidatedRenderOutputEvidence {
            exactSourceVersionRefs = List.copyOf(exactSourceVersionRefs);
            verification = Map.copyOf(verification);
            captionCompanion = Objects.requireNonNull(captionCompanion, "captionCompanion");
            if (sizeBytes < 1 || !sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("revalidated output must bind its exact SHA-256 and byte size");
            }
            captionCompanion.ifPresent(companion -> {
                if (!companion.playableOutputSha256().equals(sha256)
                        || !companion.expectedOutputSlotRef().equals(outputSlotId)) {
                    throw new IllegalArgumentException("revalidated companion does not bind the playable output slot and digest");
                }
            });
        }
    }

    private record StagedReadbackFile(Path path, String sha256, long sizeBytes) { }

    static final class RenderCancellationCleanupUnconfirmedException extends IllegalStateException {
        RenderCancellationCleanupUnconfirmedException() {
            super("cancelled render temporary workspace cleanup could not be confirmed");
        }
    }

    /**
     * Bridges durable job-lease/deadline loss into process cancellation while retaining user-cancel identity.
     * The store-backed fence is sampled immediately before each child starts and at most every 100 ms while it runs.
     */
    private static final class ClaimFencedCancellationToken implements BoundedProcessRunner.CancellationToken {
        private final BoundedProcessRunner.CancellationSource userCancellation;
        private final BooleanSupplier currentClaimFence;
        private volatile boolean claimFenceLost;
        private volatile RuntimeException claimFenceFailure;
        private long lastFenceCheckNanos;
        private boolean hasCheckedFence;

        private ClaimFencedCancellationToken(
                BoundedProcessRunner.CancellationSource userCancellation, BooleanSupplier currentClaimFence) {
            this.userCancellation = userCancellation;
            this.currentClaimFence = currentClaimFence;
        }

        @Override
        public boolean isCancelled() {
            if (userCancellation.isCancelled() || claimFenceLost || claimFenceFailure != null) return true;
            if (!refreshFence(false)) return true;
            return userCancellation.isCancelled();
        }

        private void checkBeforeProcess() {
            if (!userCancellation.isCancelled() && !claimFenceLost && claimFenceFailure == null) refreshFence(true);
            cancelled(this);
        }

        private boolean refreshFence(boolean force) {
            if (userCancellation.isCancelled() || claimFenceLost || claimFenceFailure != null) return false;
            long now = System.nanoTime();
            if (!force && hasCheckedFence && now - lastFenceCheckNanos < CLAIM_FENCE_PROCESS_POLL_NANOS) return true;
            lastFenceCheckNanos = now;
            hasCheckedFence = true;
            try {
                if (currentClaimFence.getAsBoolean()) return true;
                claimFenceLost = true;
            } catch (RuntimeException unavailable) {
                claimFenceFailure = unavailable;
            }
            return false;
        }
    }

    private record Probe(double durationSeconds, int width, int height, int channels, int sampleRate,
                         boolean hasVideo, boolean hasAudio, RationalTime audioDuration, String videoCodec,
                         MediaTimebase videoClock, String pixelFormat, String colorSpace, String colorPrimaries,
                         String colorTransfer, String colorRange) { }

    private record CaptionSidecarCandidate(
            Path file,
            RequiredCompanionArtifact requirement,
            String cueTimingDigest,
            int cueCount,
            String sha256,
            long sizeBytes) { }

    /**
     * Verified, temporary MP4 bytes produced inside an already claimed LOCAL_RENDER attempt.
     * The caller owns this handle and must close it after artifact registration/finalization.
     */
    final class VerifiedRenderOutput implements AutoCloseable {
        private final Path workDirectory;
        private final Path outputFile;
        private final String requestKey;
        private final BoundedProcessRunner.CancellationSource cancellation;
        private final String sha256;
        private final long sizeBytes;
        private final Map<String, Object> verification;
        private final Built built;
        private final int cueCount;
        private final Path captionCompanionFile;
        private final VerifiedCaptionWebVttCompanion captionCompanion;
        private final AtomicBoolean closed = new AtomicBoolean();

        private VerifiedRenderOutput(Path workDirectory, Path outputFile, String requestKey,
                                     BoundedProcessRunner.CancellationSource cancellation, String sha256,
                                     long sizeBytes, Map<String, Object> verification, Built built, int cueCount,
                                     Path captionCompanionFile, VerifiedCaptionWebVttCompanion captionCompanion) {
            this.workDirectory = workDirectory;
            this.outputFile = outputFile;
            this.requestKey = requestKey;
            this.cancellation = cancellation;
            this.sha256 = sha256;
            this.sizeBytes = sizeBytes;
            this.verification = Map.copyOf(verification);
            this.built = built;
            this.cueCount = cueCount;
            this.captionCompanionFile = captionCompanionFile;
            this.captionCompanion = captionCompanion;
        }

        Path file() {
            requireOpen();
            return outputFile;
        }

        String sha256() { return sha256; }

        long sizeBytes() { return sizeBytes; }

        Map<String, Object> verification() { return verification; }

        Optional<VerifiedCaptionWebVttCompanion> captionCompanion() {
            requireOpen();
            return Optional.ofNullable(captionCompanion);
        }

        Path captionCompanionFile() {
            requireOpen();
            requireCaptionCompanion();
            return captionCompanionFile;
        }

        byte[] captionCompanionBytes() {
            requireOpen();
            requireCaptionCompanion();
            try {
                byte[] bytes = Files.readAllBytes(captionCompanionFile);
                if (bytes.length != captionCompanion.sizeBytes()
                        || !HexFormat.of().formatHex(digest().digest(bytes)).equals(captionCompanion.sha256())) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException(
                            "CAPTION_COMPANION_CHANGED_AFTER_VERIFICATION");
                }
                return bytes;
            } catch (IOException failure) {
                throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_COMPANION_UNAVAILABLE");
            }
        }

        private void requireCaptionCompanion() {
            if (captionCompanionFile == null || captionCompanion == null) {
                throw new IllegalStateException("verified render output has no required caption companion");
            }
            try {
                if (!Files.isRegularFile(captionCompanionFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || Files.size(captionCompanionFile) != captionCompanion.sizeBytes()
                        || !MediaDevCompositeRenderRuntime.sha256(captionCompanionFile)
                                .equals(captionCompanion.sha256())) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException(
                            "CAPTION_COMPANION_CHANGED_AFTER_VERIFICATION");
                }
            } catch (IOException failure) {
                throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_COMPANION_UNAVAILABLE");
            }
        }

        private void requireOpen() {
            if (closed.get()) throw new IllegalStateException("verified render output is already closed");
            cancelled(cancellation);
            if (!Files.isRegularFile(outputFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("OUTPUT_UNAVAILABLE");
            }
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try {
                if (cancellation.isCancelled() && !deleteTreeAndConfirm(workDirectory)) {
                    throw new RenderCancellationCleanupUnconfirmedException();
                }
                if (!cancellation.isCancelled()) deleteTree(workDirectory);
            } finally {
                inFlight.remove(requestKey, cancellation);
            }
        }
    }

    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;
    private final MediaDevDubSupport support;
    private final MediaDevRequestLedger ledger;
    private final Config config;
    private final LongSupplier freeSpace;
    private final String recorderFfmpegPin;
    private final String recorderFfprobePin;
    private final ConcurrentHashMap<String, BoundedProcessRunner.CancellationSource> inFlight = new ConcurrentHashMap<>();
    private volatile MediaDevCaptionRuntime.CaptionUseGate captionUseGate;
    private volatile RecorderSourceOwners recorderSourceOwners;
    private volatile AutoCloseable recorderSourceOwnerLifecycle;
    private final AtomicBoolean recorderSourceOwnersClosed = new AtomicBoolean();

    private record RecorderSourceOwners(
            MediaCanonicalRecorderRenderPlanResolver.CurrentCaptureReceiptReader captureReader,
            Function<AuthenticatedPrincipal, CurrentRegisteredCreditAuthority> creditAuthority,
            MediaRecorderFileNarrationAuthority narrationAuthority, RecorderCaptionGate captionGate) { }

    @FunctionalInterface
    private interface RecorderCaptionGate {
        void require(AuthenticatedPrincipal authenticated, MediaDevRecorderSourceOwnerProvider.CaptionSourceUse use,
                     String tenantId, String principalId, MediaArtifact artifact);
    }
    private volatile String ffmpegVersion;

    MediaDevCompositeRenderRuntime(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects, MediaDevDubSupport support,
                                   MediaDevRequestLedger ledger, Config config, LongSupplier freeSpace) {
        this(runtime, projects, support, ledger, config, freeSpace, null, null);
    }

    private MediaDevCompositeRenderRuntime(MediaRuntime runtime,
            MediaDevProjectTimelineRuntime projects, MediaDevDubSupport support, MediaDevRequestLedger ledger,
            Config config, LongSupplier freeSpace, String recorderFfmpegPin, String recorderFfprobePin) {
        this.recorderFfmpegPin = recorderFfmpegPin;
        this.recorderFfprobePin = recorderFfprobePin;
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.projects = Objects.requireNonNull(projects, "projects");
        this.support = Objects.requireNonNull(support, "support");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.config = Objects.requireNonNull(config, "config");
        this.freeSpace = Objects.requireNonNull(freeSpace, "freeSpace");
    }

    /** Requires every CAPTION clip's exact version to pass the gate (reviewed, rights still admitted). */
    void requireReviewedCaptions(MediaDevCaptionRuntime.CaptionUseGate gate) {
        this.captionUseGate = gate;
    }

    /** Host-only composition. Neither request data nor environment switches can supply source-owner rights. */
    void bindRecorderSourceOwners(
            MediaCanonicalRecorderRenderPlanResolver.CurrentCaptureReceiptReader captureReader,
            CurrentRegisteredCreditAuthority creditAuthority,
            MediaRecorderFileNarrationAuthority narrationAuthority, MediaDevCaptionRuntime.CaptionUseGate captionGate) {
        bindRecorderSourceOwners(new RecorderSourceOwners(captureReader,
                creditAuthority == null ? null : authenticated -> creditAuthority, narrationAuthority,
                captionGate == null ? null : (authenticated, use, tenant, principal, artifact) ->
                        captionGate.requireReviewed(tenant, principal, artifact)));
    }

    private synchronized void bindRecorderSourceOwners(RecorderSourceOwners owners) {
        if (runtime.config().productionLike() || recorderSourceOwners != null) {
            throw new IllegalStateException("recorder source owners may be bound once to the DEV host");
        }
        if (owners.captureReader() == null && owners.creditAuthority() == null
                && owners.narrationAuthority() == null && owners.captionGate() == null) {
            throw new IllegalArgumentException("at least one explicitly authorized recorder source owner is required");
        }
        recorderSourceOwners = owners;
    }

    MediaCanonicalRecorderRenderPlanResolver.OwnerResolved prepareRecorderOwner(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision, AuthenticatedPrincipal actor,
            MediaDevProjectTimelineRuntime projects, String profileRef, String purposeRef) {
        if (this.projects != projects) throw new IllegalStateException("exact recorder project owner is unavailable");
        var owners = recorderSourceOwners;
        return MediaCanonicalRecorderRenderPlanResolver.resolveOwnerForProfileWithNarration(requestedRevision, actor,
                projects, profileRef, purposeRef, owners == null ? null : owners.narrationAuthority());
    }

    MediaCanonicalRecorderRenderPlanResolver.Resolved resolveCanonicalRecorderPlan(
            MediaCanonicalJobSubmitRequest request, AuthenticatedPrincipal authenticated,
            MediaDevProjectTimelineRuntime projectTimelineOwner, Instant observedAt) {
        var owners = recorderSourceOwners;
        if (owners == null) {
            return MediaCanonicalRecorderRenderPlanResolver.resolve(request, authenticated, projectTimelineOwner, observedAt);
        }
        if (projects != projectTimelineOwner) {
            throw new IllegalStateException("exact recorder project owner is unavailable");
        }
        return MediaCanonicalRecorderRenderPlanResolver.resolveWithRecorderSourceOwners(request, authenticated,
                projectTimelineOwner, observedAt, owners.captureReader(),
                owners.creditAuthority() == null ? null : owners.creditAuthority().apply(authenticated),
                owners.narrationAuthority());
    }

    void requireRecorderCaptionBindings(AuthenticatedPrincipal actor,
            MediaCanonicalRecorderRenderPlanResolver.Resolved plan, List<MediaArtifact> exactArtifacts) {
        for (int index = 0; index < plan.plan().orderedRoleSources().size(); index++) {
            if (plan.plan().orderedRoleSources().get(index).role().trackKind() != TrackKind.CAPTION) continue;
            try {
                var source = plan.plan().orderedRoleSources().get(index);
                requireRecorderCaptionBinding(actor, captionSourceUse(plan.rendererRequest(), source.clipId(),
                        plan.sourceRightsRequirements().purposeRef()), actor.tenantId(), actor.principalId(),
                        exactArtifacts.get(index));
            } catch (RuntimeException denied) {
                throw new MediaCanonicalRecorderRenderPlanResolver.ResolutionFailure(
                        "SOURCE_UNAVAILABLE", "the exact current caption source owner is unavailable", denied);
            }
        }
    }

    /** Rechecks every FILE narration approval and exact workspace immediately before encoder dispatch. */
    private void requireRecorderFileNarrationBindings(AuthenticatedPrincipal actor,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest) {
        if (ownerRequest == null) return;
        var acceptedTimeline = ownerRequest.exactTimelineSnapshot();
        List<Clip> narrationClips = acceptedTimeline.graph().clips().stream()
                .filter(clip -> clip.fileNarrationSource() != null).toList();
        if (narrationClips.isEmpty()) return;
        if (actor == null) {
            throw new MediaDevProjectRenderRuntime.RenderNotSupportedException(
                    "FILE_NARRATION_APPROVAL_UNAVAILABLE", "authenticated FILE narration actor is unavailable");
        }
        var owners = recorderSourceOwners;
        if (owners == null || owners.narrationAuthority() == null) {
            throw new MediaDevProjectRenderRuntime.RenderNotSupportedException(
                    "FILE_NARRATION_APPROVAL_UNAVAILABLE", "current FILE narration approval owner is unavailable");
        }
        try {
            var project = projects.project(actor.tenantId(), actor.principalId(), ownerRequest.projectId());
            var revision = projects.revision(actor.tenantId(), actor.principalId(), ownerRequest.projectId(),
                    ownerRequest.revisionId());
            List<TimelineSnapshot> timelines = revision.timelines().stream()
                    .filter(value -> value.semanticVersionId().equals(ownerRequest.timelineSemanticVersionId())
                            && value.timelineId().equals(ownerRequest.timelineId()))
                    .toList();
            if (!project.tenantId().equals(actor.tenantId()) || !project.projectId().equals(ownerRequest.projectId())
                    || !project.ownerPrincipalId().equals(actor.principalId())
                    || !revision.tenantId().equals(actor.tenantId())
                    || !revision.projectId().equals(ownerRequest.projectId())
                    || !revision.revisionId().equals(ownerRequest.revisionId()) || timelines.size() != 1
                    || !timelines.getFirst().equals(acceptedTimeline)) {
                throw new MediaDevProjectRenderRuntime.RenderNotSupportedException(
                        "FILE_NARRATION_TIMELINE_STALE", "the exact approved project workspace or timeline changed");
            }
            for (Clip clip : timelines.getFirst().graph().clips()) {
                if (clip.fileNarrationSource() == null) continue;
                if (!owners.narrationAuthority().permits(actor, project.workspaceId(), ownerRequest.projectId(),
                        ownerRequest.revisionId(), ownerRequest.timelineSemanticVersionId(),
                        clip.fileNarrationSource().purposeRef(), clip)) {
                    throw new MediaDevProjectRenderRuntime.RenderNotSupportedException(
                            "FILE_NARRATION_APPROVAL_STALE",
                            "current FILE narration approval and voice rights do not admit this exact clip");
                }
            }
        } catch (MediaDevProjectRenderRuntime.RenderNotSupportedException denied) {
            throw denied;
        } catch (RuntimeException unavailable) {
            throw new MediaDevProjectRenderRuntime.RenderNotSupportedException(
                    "FILE_NARRATION_APPROVAL_UNAVAILABLE", "current FILE narration approval could not be rechecked");
        }
    }

    private void requireRecorderCaptionBindings(AuthenticatedPrincipal authenticated, String tenantId, String principalId,
                                                List<Resolved> sources,
                                                MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
                                                RenderSubmissionSnapshot snapshot) {
        for (Resolved source : sources) {
            if (source.kind() == TrackKind.CAPTION) {
                String purpose = RenderPurposeBinding.fromSnapshot(snapshot).purposeRef();
                requireRecorderCaptionBinding(authenticated,
                        captionSourceUse(ownerRequest, source.clip().clipId(), purpose),
                        tenantId, principalId, source.artifact());
            }
        }
    }

    private static MediaDevRecorderSourceOwnerProvider.CaptionSourceUse captionSourceUse(
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest request, String clipId, String purposeRef) {
        return new MediaDevRecorderSourceOwnerProvider.CaptionSourceUse(request.projectId(), request.revisionId(),
                request.timelineId(), request.timelineSemanticVersionId(), clipId, purposeRef);
    }

    void requireRecorderCaptionBinding(AuthenticatedPrincipal authenticated,
                                       MediaDevRecorderSourceOwnerProvider.CaptionSourceUse use,
                                       String tenantId, String principalId, MediaArtifact artifact) {
        if (!artifact.metadata().containsKey("recorderCaption")) return;
        var owners = recorderSourceOwners;
        if (owners == null || owners.captionGate() == null) {
            throw new MediaDevProjectRenderRuntime.RenderNotSupportedException("CAPTION_NOT_REVIEWED",
                    "exact recorder caption ownership is unavailable");
        }
        owners.captionGate().require(authenticated, use, tenantId, principalId, artifact);
    }

    Config config() { return config; }

    /** Stable runtime-tool identity sourced from the configured executable, separate from the admitted profile digest. */
    String rendererProviderVersion() {
        String version = ffmpegVersion();
        if ("unknown".equals(version) || !version.startsWith("ffmpeg version ")) {
            throw new IllegalStateException("configured FFmpeg provider version is unknown");
        }
        return version;
    }

    record RecorderToolchainBinding(String providerVersion, Map<String, Object> identity) { }

    boolean protectedRecorderToolchainConfigured() {
        return recorderFfmpegPin != null || recorderFfprobePin != null;
    }

    /** Host-derived evidence for the explicitly pinned development recorder toolchain. */
    RecorderToolchainBinding measureRecorderToolchain(MediaCanonicalRecorderRenderPlanResolver.RendererRequest request) {
        if (recorderFfmpegPin == null && recorderFfprobePin == null) {
            return new RecorderToolchainBinding(rendererProviderVersion(), Map.of());
        }
        if (recorderFfmpegPin == null || recorderFfprobePin == null) {
            throw new IllegalStateException("both recorder toolchain pins are required");
        }
        try {
            var tools = ProtectedRecorderToolchain.prove(
                    config.ffmpeg(), config.ffprobe(), recorderFfmpegPin, recorderFfprobePin);
            String digest = request.profile().version().configurationDigest();
            if (!digest.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalArgumentException("recorder profile configuration digest is malformed");
            }
            boolean audio = request.orderedSourceClips().stream()
                    .anyMatch(source -> source.role().trackKind() == TrackKind.AUDIO);
            var observation = new RecorderToolchainMeasurement(tools.ffmpeg(), tools.ffprobe(),
                    config.tempRoot(), Map.of(), Duration.ofSeconds(5)).observe(
                            digest.substring("sha256:".length()), audio, request.captionSidecarRequired());
            if (!observation.ffmpeg().executableSha256().equals(recorderFfmpegPin)
                    || !observation.ffprobe().executableSha256().equals(recorderFfprobePin)) {
                throw new IOException("recorder executables do not match the host pins");
            }
            String banner = observation.ffmpeg().versionBanner();
            String providerVersion = banner.substring(0, Math.min(120, banner.length()));
            return new RecorderToolchainBinding(providerVersion, Map.of(
                    "ffmpeg", toolEvidence(observation.ffmpeg()), "ffprobe", toolEvidence(observation.ffprobe())));
        } catch (IOException unavailable) {
            throw new IllegalStateException("protected recorder toolchain evidence unavailable", unavailable);
        }
    }

    private static Map<String, String> toolEvidence(RecorderToolchainMeasurement.RecorderToolObservation tool) {
        return Map.of("executableSha256", tool.executableSha256(), "buildIdentitySha256", tool.buildIdentitySha256(),
                "capabilityEvidenceSha256", tool.capabilityEvidenceSha256());
    }

    // ---------------------------------------------------------------- composition

    /** Absent FFmpeg configuration yields null: the routes then do not exist, nothing is faked. */
    static MediaDevCompositeRenderRuntime compose(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
                                                  Map<String, String> environment,
                                                  com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver resolver,
                                                  MediaDevRequestLedger ledger) {
        return compose(runtime, projects, null, environment, resolver, ledger);
    }

    static MediaDevCompositeRenderRuntime compose(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
                                                  MediaCaptionRuntime captions, Map<String, String> environment,
                                                  com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver resolver,
                                                  MediaDevRequestLedger ledger) {
        String ffmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        String ffprobe = environment.get(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        if (projects == null || ledger == null || ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank()) {
            return null;
        }
        Path ffmpegPath = Path.of(ffmpeg);
        Path ffprobePath = Path.of(ffprobe);
        if (!ffmpegPath.isAbsolute() || !ffprobePath.isAbsolute()) {
            throw new IllegalArgumentException("MEDIA_DEV_RENDER_FFMPEG and MEDIA_DEV_RENDER_FFPROBE must be absolute paths");
        }
        String rootValue = environment.get(TEMP_ROOT_ENV);
        Path root = rootValue == null || rootValue.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath() : Path.of(rootValue);
        if (!root.isAbsolute()) throw new IllegalArgumentException(TEMP_ROOT_ENV + " must be an absolute path");
        try {
            Files.createDirectories(root);
        } catch (IOException failure) {
            throw new IllegalStateException(TEMP_ROOT_ENV + " is not usable", failure);
        }
        Config config = new Config(ffmpegPath, ffprobePath, root,
                MediaDevProjectRenderRuntime.renderTimeoutFrom(environment),
                longEnv(environment, MAX_SOURCE_ENV, 128L << 20, 1L << 10, 2L << 30),
                longEnv(environment, MAX_SOURCE_ENV, 128L << 20, 1L << 10, 2L << 30) * 4,
                longEnv(environment, MAX_OUTPUT_ENV, 64L << 20, 1L << 10, 2L << 30),
                longEnv(environment, SPACE_RESERVE_ENV, 512L << 20, 0, 1L << 50), 64,
                longEnv(environment, MAX_SECONDS_ENV, 120, 1, 3_600),
                environment.getOrDefault(PRESET_ENV, "medium"));
        MediaDevCompositeRenderRuntime composite = new MediaDevCompositeRenderRuntime(runtime, projects,
                new MediaDevDubSupport(runtime, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), resolver),
                ledger, config, () -> root.toFile().getUsableSpace(),
                environment.get(RECORDER_FFMPEG_PIN_ENV), environment.get(RECORDER_FFPROBE_PIN_ENV));
        composite.installRecorderSourceOwners(captions, resolver);
        composite.sweepOrphans();
        return composite;
    }

    private void installRecorderSourceOwners(MediaCaptionRuntime captions,
            com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver currentRights) {
        if (runtime.config().productionLike() || !runtime.recorderSourcePolicyReady()) return;
        try {
            var installed = java.util.ServiceLoader.load(MediaDevRecorderSourceOwnerProvider.class).stream().toList();
            if (installed.isEmpty()) {
                var provider = new MediaRuntimeRecorderSourceOwnerProvider(runtime, projects, captions,
                        this::rendererProviderVersion);
                if (!provider.ready()) {
                    provider.close();
                    return;
                }
                bindSourceOwnerProvider(provider, currentRights);
                return;
            }
            if (installed.size() != 1) {
                log.warn("Installed DEV recorder source owner binding refused: {} providers", installed.size());
                return;
            }
            var provider = installed.getFirst().get();
            if (!provider.ready()) {
                log.warn("Installed DEV recorder source owner binding refused: provider unavailable");
                closeSourceOwnerProvider(provider);
                return;
            }
            bindSourceOwnerProvider(provider, currentRights);
        } catch (RuntimeException | java.util.ServiceConfigurationError unavailable) {
            log.warn("Installed DEV recorder source owner binding refused (type={})",
                    unavailable.getClass().getSimpleName());
        }
    }

    private void bindSourceOwnerProvider(MediaDevRecorderSourceOwnerProvider provider,
            com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver currentRights) {
        try {
            var ports = Objects.requireNonNull(provider.ports(currentRights), "recorder source owner ports");
            bindRecorderSourceOwners(new RecorderSourceOwners(
                    ports.capture() == null ? null : ports.capture()::find,
                    ports.credit() == null ? null : authenticated -> runtime.recorderCreditOwner(ports.credit(), authenticated),
                    ports.narration() == null ? null : runtime.recorderNarrationOwner(ports.narration()),
                    ports.caption() == null ? null : (authenticated, use, tenant, principal, artifact) -> {
                        if (authenticated == null || !authenticated.tenantId().equals(tenant)
                                || !authenticated.principalId().equals(principal)
                                || !ports.caption().permits(authenticated, use, artifact)) {
                            throw new MediaDevProjectRenderRuntime.RenderNotSupportedException("CAPTION_NOT_REVIEWED",
                                    "the installed owner does not admit this exact recorder caption");
                        }
                    }));
            recorderSourceOwnerLifecycle = provider instanceof AutoCloseable closeable ? closeable : null;
        } catch (RuntimeException failure) {
            try { closeSourceOwnerProvider(provider); }
            catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    private static void closeSourceOwnerProvider(MediaDevRecorderSourceOwnerProvider provider) {
        if (provider instanceof AutoCloseable closeable) {
            try { closeable.close(); }
            catch (Exception failure) { throw new IllegalStateException("recorder source-owner close failed", failure); }
        }
    }

    @Override
    public void close() {
        if (!recorderSourceOwnersClosed.compareAndSet(false, true)) return;
        AutoCloseable owner = recorderSourceOwnerLifecycle;
        recorderSourceOwnerLifecycle = null;
        if (owner == null) return;
        try { owner.close(); }
        catch (Exception failure) { throw new IllegalStateException("recorder source-owner close failed", failure); }
    }

    private static long longEnv(Map<String, String> environment, String name, long fallback, long min, long max) {
        String raw = environment.get(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            long value = Long.parseLong(raw.trim());
            if (value < min || value > max) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(name + " must be an integer within [" + min + ", " + max + "]");
        }
    }

    Map<String, Object> capabilities() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("scope", "DEV_ONLY");
        view.put("schema", SCHEMA);
        view.put("engine", ENGINE);
        view.put("videoSourceTypes", new java.util.TreeSet<>(VIDEO_TYPES));
        view.put("audioSourceTypes", new java.util.TreeSet<>(AUDIO_TYPES));
        view.put("overlaySourceTypes", List.of("image/png"));
        view.put("captionSourceTypes", List.of("text/vtt"));
        view.put("captionModes", List.of("MUX", "BURN", "BOTH"));
        view.put("gapPolicies", List.of("REFUSE", "BLACK"));
        view.put("audioPeakPolicies", List.of("LIMIT", "REFUSE"));
        view.put("truePeakCeilingDbtp", Map.of("default", MediaDevCompositePlan.DEFAULT_TRUE_PEAK_CEILING_DBTP,
                "min", MediaDevCompositePlan.MIN_TRUE_PEAK_CEILING_DBTP, "max", MediaDevCompositePlan.MAX_TRUE_PEAK_CEILING_DBTP));
        view.put("limits", Map.of("maxClips", config.maxClips(), "maxTimelineSeconds", config.maxSeconds(),
                "maxOutputBytes", config.maxOutputBytes(), "maxSourceBytes", config.maxSourceBytes(),
                "maxFramesPerSecond", MediaDevCompositePlan.MAX_FPS, "maxWidth", 1920, "maxHeight", 1080));
        view.put("note", "A video clip's embedded audio is not used; sound comes only from AUDIO-track clips.");
        return view;
    }

    // ---------------------------------------------------------------- request path

    Result render(String tenantId, String principalId, Request request) {
        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                "composite rendering requires a server-resolved persisted project workspace context");
    }

    Result render(MediaDevProjectRenderRuntime.RegistrationContext context, Request request) {
        return render(context, request, "");
    }

    /** Storyboard source use is checked for its exact server-owned render purpose at every boundary. */
    Result renderStoryboard(MediaDevProjectRenderRuntime.RegistrationContext context, Request request) {
        return render(context, request, MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);
    }

    private Result render(MediaDevProjectRenderRuntime.RegistrationContext context, Request request, String purpose) {
        Objects.requireNonNull(request, "request");
        MediaDevDubSupport.requireContext(context, context == null ? "" : context.tenantId(),
                context == null ? "" : context.principalId(), request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
        io.micrometer.core.instrument.Timer.Sample renderSample = runtime.startWorkflowStage();
        try {
            return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_RENDER, "composite", context.tenantId(),
                    () -> renderAdmitted(context, request, purpose));
        } finally {
            runtime.stopWorkflowStage(renderSample,
                    com.ghatana.audiovideo.observability.MediaWorkflowMetrics.Stage.RENDER);
        }
    }

    private Result renderAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context, Request request, String purpose) {
        context.authorize(MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE);
        context.authorize(MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
        String tenantId = context.tenantId();
        String principalId = context.principalId();
        Project project = projects.project(tenantId, principalId, request.projectId());
        if (!context.workspaceId().equals(project.workspaceId())) {
            throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                    "composite project workspace differs from its server-resolved context");
        }
        PreparedRender prepared = prepare(tenantId, principalId, request, false, purpose);
        return ledger.run(tenantId, principalId, LANE, request.requestId(), prepared.requestFingerprint(),
                outputs -> replay(context, tenantId, principalId, request.requestId(), prepared, outputs),
                () -> produce(context, tenantId, principalId, request, prepared),
                result -> List.of(new OutputRef("render", result.artifact().artifactId(),
                        result.artifact().versionId())),
                () -> new MediaDevSpeechRuntime.SpeechRequestReusedException(
                        new IllegalArgumentException("requestId used with a different request")));
    }

    /**
     * Produces verified local output only after the caller has durably started the exact LOCAL_RENDER attempt.
     * This method does not claim a request, register an artifact, create an upload, or finalize a job. The returned
     * handle owns its bounded temporary workspace until closed by the caller.
     * The supplied fence check must freshly read the exact job lease from the canonical job store; it is checked
     * before source preparation, after preparation, and immediately before FFmpeg dispatch. The rights supplier
     * must freshly resolve each exact source version for the accepted purpose every time it is called; a prior
     * positive result is never reused across render stages.
     */
    VerifiedRenderOutput renderVerifiedOutput(
            AttemptStart claim,
            RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            BooleanSupplier currentClaimFence,
            Supplier<CurrentRightsReadback> currentRightsReadback) {
        return renderVerifiedOutput(claim, snapshot, ownerRequest, currentClaimFence, currentRightsReadback, () -> { });
    }

    VerifiedRenderOutput renderVerifiedOutput(
            AttemptStart claim,
            RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            BooleanSupplier currentClaimFence,
            Supplier<CurrentRightsReadback> currentRightsReadback,
            Runnable beforeFirstMutatingEncoderDispatch) {
        return renderVerifiedOutput(claim, snapshot, ownerRequest, currentClaimFence, currentRightsReadback,
                beforeFirstMutatingEncoderDispatch, null);
    }

    VerifiedRenderOutput renderVerifiedOutput(
            AttemptStart claim, RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest, BooleanSupplier currentClaimFence,
            Supplier<CurrentRightsReadback> currentRightsReadback, Runnable beforeFirstMutatingEncoderDispatch,
            AuthenticatedPrincipal authenticated) {
        return renderVerifiedOutput(claim, snapshot, ownerRequest, currentClaimFence, currentRightsReadback,
                beforeFirstMutatingEncoderDispatch, authenticated, null);
    }

    VerifiedRenderOutput renderVerifiedOutput(
            AttemptStart claim, RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest, BooleanSupplier currentClaimFence,
            Supplier<CurrentRightsReadback> currentRightsReadback, Runnable beforeFirstMutatingEncoderDispatch,
            AuthenticatedPrincipal authenticated, BoundedProcessRunner.CancellationSource cancellation) {
        Objects.requireNonNull(ownerRequest, "ownerRequest");
        Objects.requireNonNull(beforeFirstMutatingEncoderDispatch, "beforeFirstMutatingEncoderDispatch");
        long effectiveOutputBudget = effectiveCanonicalOutputBudget(
                snapshot, ownerRequest.maxOutputBytes(), config.maxOutputBytes());
        Spec seedSpec = ownerRequest.compositionSpec() == null
                ? new Spec(2, 2, ownerRequest.frameRateNumerator(), GapPolicy.REFUSE, CaptionMode.MUX,
                        Color.NEUTRAL, List.of(), List.of())
                : ownerRequest.compositionSpec();
        Request request = new Request(ownerRequest.requestId(), ownerRequest.projectId(), ownerRequest.revisionId(),
                ownerRequest.timelineId(), seedSpec, effectiveOutputBudget);
        return renderVerifiedOutput(claim, snapshot, request, ownerRequest, currentClaimFence,
                currentRightsReadback, beforeFirstMutatingEncoderDispatch, authenticated, cancellation);
    }

    VerifiedRenderOutput renderVerifiedOutput(
            AttemptStart claim,
            RenderSubmissionSnapshot snapshot,
            Request request,
            BooleanSupplier currentClaimFence,
            Supplier<CurrentRightsReadback> currentRightsReadback) {
        return renderVerifiedOutput(claim, snapshot, request, null, currentClaimFence, currentRightsReadback,
                () -> { }, null);
    }

    private VerifiedRenderOutput renderVerifiedOutput(
            AttemptStart claim,
            RenderSubmissionSnapshot snapshot,
            Request request,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            BooleanSupplier currentClaimFence,
            Supplier<CurrentRightsReadback> currentRightsReadback,
            Runnable beforeFirstMutatingEncoderDispatch, AuthenticatedPrincipal authenticated) {
        return renderVerifiedOutput(claim, snapshot, request, ownerRequest, currentClaimFence,
                currentRightsReadback, beforeFirstMutatingEncoderDispatch, authenticated, null);
    }

    private VerifiedRenderOutput renderVerifiedOutput(
            AttemptStart claim,
            RenderSubmissionSnapshot snapshot,
            Request request,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            BooleanSupplier currentClaimFence,
            Supplier<CurrentRightsReadback> currentRightsReadback,
            Runnable beforeFirstMutatingEncoderDispatch, AuthenticatedPrincipal authenticated,
            BoundedProcessRunner.CancellationSource cancellation) {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(currentClaimFence, "currentClaimFence");
        Objects.requireNonNull(currentRightsReadback, "currentRightsReadback");
        var running = claim.running();
        var attempt = claim.attempt();
        if (running.status() != JobStatus.RUNNING || running.jobType() != JobType.RENDER
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(running.canonicalTargetOperationRef())
                || !Long.valueOf(1L).equals(running.canonicalTargetOperationVersion())
                || !running.requestId().equals(request.requestId())
                || !running.requestId().equals(snapshot.requestId())
                || !running.requestFingerprint().equals(snapshot.requestFingerprint())
                || !RenderSubmissionSnapshot.OPERATION_REF.equals(snapshot.targetOperationRef())
                || snapshot.targetOperationVersion() != 1L
                || !running.tenantId().equals(snapshot.resolvedPlan().tenantId())
                || !snapshot.sourceSnapshot().projectBacked()
                || snapshot.sourceSnapshot().projectRevisionRef().isBlank()
                || !attempt.tenantId().equals(running.tenantId())
                || !attempt.jobId().equals(running.jobId())
                || !attempt.requestId().equals(running.requestId())
                || !attempt.requestFingerprint().equals(running.requestFingerprint())
                || attempt.executionKind() != AttemptExecutionKind.LOCAL_RENDER
                || attempt.finality() != AttemptFinality.UNKNOWN
                || attempt.outputSlotId().isBlank()
                || !attempt.outputSlotId().equals(snapshot.outputSlotId())) {
            throw new IllegalArgumentException("verified render output requires the matching durable LOCAL_RENDER attempt");
        }
        if (ownerRequest == null && (MediaCanonicalRecorderRenderPlanResolver.PROFILE_ID.equals(
                snapshot.renderProfile().profileRef()) || MediaJ18RenderContracts.isMultitrackProfile(
                snapshot.renderProfile().profileRef()))) {
            throw new IllegalArgumentException(
                    "the canonical final-playable profile requires its owner-derived renderer request");
        }
        if (ownerRequest != null && request.maxOutputBytes() != effectiveCanonicalOutputBudget(
                snapshot, ownerRequest.maxOutputBytes(), config.maxOutputBytes())) {
            throw new IllegalArgumentException(
                    "canonical output budget does not match the accepted execution bound and host/profile caps");
        }
        requireCurrentRenderFence(currentClaimFence);
        requireCurrentRenderRights(claim, snapshot, currentRightsReadback);
        io.micrometer.core.instrument.Timer.Sample renderSample = runtime.startWorkflowStage();
        try {
            PreparedRender prepared = prepare(running.tenantId(), running.principalId(), request, ownerRequest,
                    RenderPurposeBinding.fromSnapshot(snapshot).purpose());
            if (ownerRequest != null) {
                requireRecorderCaptionBindings(authenticated, running.tenantId(), running.principalId(), prepared.sources(),
                        ownerRequest, snapshot);
                validateOwnerRendererRequest(ownerRequest, snapshot, prepared);
            }
            List<RenderSourceArtifactVersionRef> resolvedSourceRefs = exactSourceVersionRefs(running.tenantId(), prepared.sources());
            if (!resolvedSourceRefs.equals(snapshot.sourceSnapshot().artifactVersionRefs())) {
                throw new IllegalArgumentException("verified render output sources do not match the accepted render snapshot");
            }
            if (ownerRequest == null && !snapshot.requiredCompanionArtifacts().isEmpty()) {
                throw new IllegalArgumentException(
                        "an owner-derived renderer request is required for accepted companion artifacts");
            }
            RequiredCompanionArtifact captionCompanionRequirement = ownerRequest == null ? null
                    : captionCompanionRequirement(snapshot, request, prepared.sources());
            requireCurrentRenderFence(currentClaimFence);
            requireCurrentRenderRights(claim, snapshot, currentRightsReadback);
            AtomicBoolean dispatchMarkerCommitted = new AtomicBoolean();
            EncoderDispatch beforeEncoderDispatch = new EncoderDispatch() {
                @Override public void run() {
                    requireCurrentRenderFence(currentClaimFence);
                    requireCurrentRenderRights(claim, snapshot, currentRightsReadback);
                    if (ownerRequest != null) {
                        requireRecorderCaptionBindings(authenticated, running.tenantId(), running.principalId(), prepared.sources(),
                                ownerRequest, snapshot);
                        requireRecorderFileNarrationBindings(authenticated, ownerRequest);
                    }
                }

                @Override public Process start(ProcessBuilder builder) throws IOException {
                    com.ghatana.media.runtime.internal.MediaRecorderFileNarrationApprovalReader.ProcessStarter launch = () -> {
                        if (dispatchMarkerCommitted.compareAndSet(false, true)) {
                            try {
                                beforeFirstMutatingEncoderDispatch.run();
                            } catch (RuntimeException dispatchDenied) {
                                if (cancellation != null && cancellation.isCancelled()) throw renderCancelled();
                                throw dispatchDenied;
                            }
                        }
                        return builder.start();
                    };
                    if (ownerRequest == null) return launch.start();
                    List<Clip> narrationClips = ownerRequest.exactTimelineSnapshot().graph().clips().stream()
                            .filter(clip -> clip.fileNarrationSource() != null).toList();
                    if (narrationClips.isEmpty()) return launch.start();
                    if (authenticated == null || recorderSourceOwners == null
                            || recorderSourceOwners.narrationAuthority() == null) {
                        throw new SecurityException("FILE narration dispatch permit is unavailable");
                    }
                    var project = projects.project(authenticated.tenantId(), authenticated.principalId(),
                            ownerRequest.projectId());
                    return recorderSourceOwners.narrationAuthority().startWithPermit(authenticated, project.workspaceId(),
                            ownerRequest.projectId(), ownerRequest.revisionId(), ownerRequest.timelineSemanticVersionId(),
                            narrationClips, launch);
                }
            };
            String outputIdentity = com.ghatana.media.runtime.MediaAttemptId.fromPersistedKey(
                    attempt.tenantId(), attempt.jobId(), attempt.attemptNumber());
            return produceVerifiedOutput(running.tenantId(), running.principalId(), request, prepared,
                    currentClaimFence, beforeEncoderDispatch, captionCompanionRequirement, ownerRequest,
                    outputIdentity, cancellation);
        } finally {
            runtime.stopWorkflowStage(renderSample,
                    com.ghatana.audiovideo.observability.MediaWorkflowMetrics.Stage.RENDER);
        }
    }

    /**
     * Revalidates already registered local output bytes without rendering, registering uploads, or changing job state.
     * Source versions are resolved only to reconstruct the accepted profile's expected geometry and mapped cues.
     */
    RevalidatedRenderOutputEvidence revalidateRegisteredOutput(
            RenderSubmissionSnapshot snapshot,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            String principalId,
            Path registeredMp4,
            Optional<Path> registeredCaptionVtt,
            BooleanSupplier currentLeaseFence) {
        return revalidateRegisteredOutput(snapshot, ownerRequest, principalId, registeredMp4, registeredCaptionVtt,
                currentLeaseFence, null);
    }

    RevalidatedRenderOutputEvidence revalidateRegisteredOutput(
            RenderSubmissionSnapshot snapshot, MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            String principalId, Path registeredMp4, Optional<Path> registeredCaptionVtt,
            BooleanSupplier currentLeaseFence, AuthenticatedPrincipal authenticated) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(ownerRequest, "ownerRequest");
        Objects.requireNonNull(registeredMp4, "registeredMp4");
        Objects.requireNonNull(registeredCaptionVtt, "registeredCaptionVtt");
        Objects.requireNonNull(currentLeaseFence, "currentLeaseFence");
        boolean j18 = MediaJ18RenderContracts.isMultitrackProfile(snapshot.renderProfile().profileRef());
        if (!(MediaCanonicalRecorderRenderPlanResolver.PROFILE_ID.equals(snapshot.renderProfile().profileRef()) || j18)
                || !snapshot.sourceSnapshot().projectBacked()
                || !snapshot.sourceSnapshot().projectRevisionRef().equals(canonicalProjectRevisionRef(
                        snapshot.resolvedPlan().tenantId(), ownerRequest.projectId(), ownerRequest.revisionId()))
                || !snapshot.resolvedPlan().tenantId().equals(snapshot.sourceSnapshot().artifactVersionRefs().getFirst().tenantId())) {
            throw new IllegalArgumentException("revalidation requires the exact accepted canonical project render snapshot");
        }
        long effectiveMaximumBytes = effectiveCanonicalOutputBudget(
                snapshot, ownerRequest.maxOutputBytes(), config.maxOutputBytes());
        Spec seedSpec = ownerRequest.compositionSpec() == null
                ? new Spec(2, 2, ownerRequest.frameRateNumerator(), GapPolicy.REFUSE, CaptionMode.MUX,
                        Color.NEUTRAL, List.of(), List.of())
                : ownerRequest.compositionSpec();
        Request verificationRequest = new Request(ownerRequest.requestId(), ownerRequest.projectId(),
                ownerRequest.revisionId(), ownerRequest.timelineId(), seedSpec, effectiveMaximumBytes);
        requireCurrentVerificationLease(currentLeaseFence);

        String tenantId = snapshot.resolvedPlan().tenantId();
        Revision revision = projects.revision(tenantId, principalId,
                verificationRequest.projectId(), verificationRequest.revisionId());
        TimelineSnapshot timeline = revision.timelines().stream()
                .filter(candidate -> candidate.timelineId().equals(verificationRequest.timelineId()))
                .findFirst().orElseThrow(() -> MediaDevCompositePlan.bad("timelineId", "TIMELINE_NOT_FOUND",
                        "timeline is not part of the accepted project revision"));
        Planned seedPlan = j18
                ? MediaDevCompositePlan.planCanonicalJ18(timeline, seedSpec,
                        new MediaDevCompositePlan.Limits(config.maxClips(), config.maxSeconds()))
                : MediaDevCompositePlan.planCanonicalFinalPlayable(timeline, seedSpec,
                        new MediaDevCompositePlan.Limits(config.maxClips(), config.maxSeconds()));
        Map<String, Track> sourceTracks = new LinkedHashMap<>();
        for (Track track : timeline.graph().tracks()) sourceTracks.put(track.trackId(), track);
        List<Resolved> exactSources = resolve(tenantId, principalId, timeline, sourceTracks);
        requireRecorderCaptionBindings(authenticated, tenantId, principalId, exactSources, ownerRequest, snapshot);
        PreparedRender prepared = new PreparedRender(revision, timeline, seedPlan, exactSources, "", "");
        validateOwnerRendererRequest(ownerRequest, snapshot, prepared);
        List<RenderSourceArtifactVersionRef> exactRefs = exactSourceVersionRefs(
                tenantId, prepared.sources());
        if (!exactRefs.equals(snapshot.sourceSnapshot().artifactVersionRefs())) {
            throw new IllegalArgumentException("revalidation sources do not match the exact accepted render snapshot");
        }
        RequiredCompanionArtifact companionRequirement = captionCompanionRequirement(
                snapshot, verificationRequest, prepared.sources());
        if ((companionRequirement == null && registeredCaptionVtt.isPresent())
                || (companionRequirement != null && registeredCaptionVtt.isEmpty())) {
            throw new IllegalArgumentException(
                    "registered caption sidecar presence does not match the accepted render snapshot");
        }

        Path work = null;
        try {
            requireCurrentVerificationLease(currentLeaseFence);
            long sourceStageBytes = uniqueCanonicalProbeSources(prepared.sources()).stream()
                    .mapToLong(source -> source.artifact().sizeBytes()).sum();
            long registeredMp4Bytes = requireBoundedRegularFile(registeredMp4, effectiveMaximumBytes,
                    "registered MP4");
            long registeredVttBytes = registeredCaptionVtt.isPresent()
                    ? requireBoundedRegularFile(registeredCaptionVtt.orElseThrow(), effectiveMaximumBytes,
                            "registered WebVTT") : 0;
            long demuxReadbackBytes = registeredVttBytes == 0 ? 0
                    : Math.min(config.maxOutputBytes(), Math.max(1L << 20,
                            Math.addExact(registeredVttBytes, 1L << 20)));
            long requiredSpace = Math.addExact(Math.addExact(Math.addExact(Math.addExact(
                    sourceStageBytes, registeredMp4Bytes), registeredVttBytes), demuxReadbackBytes),
                    config.spaceReserveBytes());
            long availableSpace = freeSpace.getAsLong();
            if (availableSpace < requiredSpace) {
                throw MediaDevCompositePlan.bad("limits.space", "RENDER_SPACE_BUDGET",
                        "not enough free space to revalidate exact registered render files");
            }
            work = Files.createTempDirectory(config.tempRoot(), WORK_PREFIX + ProcessHandle.current().pid() + "-verify-");
            Path readbackWork = work;
            ClaimFencedCancellationToken leaseCancellation = new ClaimFencedCancellationToken(
                    new BoundedProcessRunner.CancellationSource(), currentLeaseFence);
            Map<String, Path> sourceFiles = new LinkedHashMap<>();
            Map<String, Probe> sourceProbes = new LinkedHashMap<>();
            int sourceIndex = 0;
            for (Resolved source : uniqueCanonicalProbeSources(prepared.sources())) {
                requireCurrentVerificationLease(currentLeaseFence);
                Path staged = work.resolve("source-" + sourceIndex++ + extension(source));
                stage(snapshot.resolvedPlan().tenantId(), principalId, source.artifact(), staged, leaseCancellation);
                sourceFiles.put(ref(source), staged);
                sourceProbes.put(ref(source), probe(staged, leaseCancellation));
                requireCurrentVerificationLease(currentLeaseFence);
            }
            Spec exactSpec = exactOwnerGeometry(ownerRequest, prepared.sources(), sourceProbes);
            Planned exactPlan = j18
                    ? MediaDevCompositePlan.planCanonicalJ18(prepared.timeline(), exactSpec,
                            new MediaDevCompositePlan.Limits(config.maxClips(), config.maxSeconds()))
                    : MediaDevCompositePlan.planCanonicalFinalPlayable(prepared.timeline(), exactSpec,
                            new MediaDevCompositePlan.Limits(config.maxClips(), config.maxSeconds()));
            if (exactPlan.totalFrames() != ownerRequest.durationFrames()) {
                throw new IllegalArgumentException("accepted render duration does not match the current exact timeline plan");
            }
            if (j18) {
                validateCanonicalJ18ProbeSources(prepared.sources(), sourceProbes, exactSpec);
            } else {
                validateCanonicalProbeSources(exactPlan, prepared.sources(), sourceProbes, exactSpec, sourceFiles);
            }
            List<MediaDevWebVtt.Cue> cues = captions(tenantId, principalId,
                    exactPlan, prepared.sources(), exactSpec, true).stream()
                    .sorted(Comparator.comparingLong(MediaDevWebVtt.Cue::startMillis)
                            .thenComparingLong(MediaDevWebVtt.Cue::endMillis)).toList();
            if (companionRequirement != null && cues.isEmpty()) {
                throw MediaDevCompositePlan.bad("composition.captions", "CAPTION_COMPANION_CUES_EMPTY",
                        "the accepted caption sources produce no cues for the required companion");
            }

            StagedReadbackFile mp4 = stageRegisteredReadbackFile(registeredMp4,
                    work.resolve("registered-output.mp4"), effectiveMaximumBytes, "registered MP4");
            StagedReadbackFile vtt = registeredCaptionVtt.map(path -> {
                try {
                    return stageRegisteredReadbackFile(path, readbackWork.resolve("registered-caption.vtt"),
                            effectiveMaximumBytes, "registered WebVTT");
                } catch (IOException failure) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException(
                            "REGISTERED_CAPTION_READBACK_FAILED");
                }
            }).orElse(null);
            String expectedCueDigest = null;
            if (vtt != null) {
                requireCurrentVerificationLease(currentLeaseFence);
                expectedCueDigest = cueTimingDigest(cues);
                String sidecarCueDigest = readbackCueTimingDigest(vtt.path(), cues.size(), effectiveMaximumBytes);
                if (!expectedCueDigest.equals(sidecarCueDigest)) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException(
                            "CAPTION_SIDECAR_TIMING_MISMATCH");
                }
                requireCurrentVerificationLease(currentLeaseFence);
            }
            requireCurrentVerificationLease(currentLeaseFence);
            Built expected = new Built(List.of(), "", !exactPlan.audio().isEmpty(),
                    exactPlan.audio().isEmpty() ? 0 : CANONICAL_AAC_BITRATE_BPS, true, !cues.isEmpty(), false,
                    config.preset(), exactPlan.audio().size(), null);
            Map<String, Object> verification = verify(mp4.path(), exactSpec, exactPlan, expected,
                    leaseCancellation, true);
            requireCurrentVerificationLease(currentLeaseFence);

            Optional<VerifiedCaptionWebVttCompanion> captionEvidence = Optional.empty();
            if (vtt != null) {
                CaptionSidecarCandidate sidecar = new CaptionSidecarCandidate(vtt.path(), companionRequirement,
                        expectedCueDigest, cues.size(), vtt.sha256(), vtt.sizeBytes());
                requireCurrentVerificationLease(currentLeaseFence);
                captionEvidence = Optional.of(verifyCaptionCompanion(
                        sidecar, mp4.sha256(), mp4.path(), work, leaseCancellation));
                requireCurrentVerificationLease(currentLeaseFence);
            }

            requireReadbackUnchanged(registeredMp4, mp4, effectiveMaximumBytes, "registered MP4");
            if (registeredCaptionVtt.isPresent()) {
                requireReadbackUnchanged(registeredCaptionVtt.orElseThrow(), vtt,
                        effectiveMaximumBytes, "registered WebVTT");
            }
            requireCurrentVerificationLease(currentLeaseFence);
            return new RevalidatedRenderOutputEvidence(
                    snapshot.requestId(), snapshot.requestFingerprint(), snapshot.resolvedPlan(),
                    snapshot.sourceSnapshot().snapshotId(), snapshot.sourceSnapshot().snapshotDigest(), exactRefs,
                    snapshot.renderProfile(), snapshot.outputSlotId(), mp4.sha256(), mp4.sizeBytes(),
                    verification, captionEvidence);
        } catch (IOException failure) {
            requireCurrentVerificationLease(currentLeaseFence);
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException(
                    "REGISTERED_RENDER_OUTPUT_READBACK_FAILED");
        } catch (RuntimeException failure) {
            requireCurrentVerificationLease(currentLeaseFence);
            throw failure;
        } finally {
            deleteTree(work);
        }
    }

    private static List<Resolved> uniqueCanonicalProbeSources(List<Resolved> sources) {
        LinkedHashMap<String, Resolved> unique = new LinkedHashMap<>();
        for (Resolved source : sources) {
            if (source.kind() != TrackKind.VIDEO && source.kind() != TrackKind.OVERLAY) continue;
            unique.putIfAbsent(ref(source), source);
        }
        return List.copyOf(unique.values());
    }

    private static void validateCanonicalProbeSources(
            Planned planned, List<Resolved> sources, Map<String, Probe> probes, Spec spec, Map<String, Path> files) {
        String creditClipId = planned.creditSlate() == null ? "" : planned.creditSlate().clip().clipId();
        for (Resolved source : sources) {
            if (source.kind() == TrackKind.VIDEO) {
                Probe video = probes.get(ref(source));
                if (video == null || !video.hasVideo()) {
                    throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(source.clip(), "source"),
                            "SOURCE_NOT_VIDEO", "the exact VIDEO source no longer probes as video");
                }
                trimRange(source.clip(), video);
            } else if (source.kind() == TrackKind.OVERLAY) {
                Probe credit = probes.get(ref(source));
                if (!source.clip().clipId().equals(creditClipId) || credit == null
                        || credit.width() != spec.width() || credit.height() != spec.height()) {
                    throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(source.clip(), "source"),
                            "CREDIT_SLATE_NOT_FULL_FRAME",
                            "the exact CREDIT source must match the accepted output frame dimensions");
                }
                requireOpaqueFullFrameCredit(files.get(ref(source)), source.clip(), credit);
            }
        }
    }

    private static void validateCanonicalJ18ProbeSources(
            List<Resolved> sources, Map<String, Probe> probes, Spec spec) {
        for (Resolved source : sources) {
            if (source.kind() == TrackKind.VIDEO) {
                Probe video = probes.get(ref(source));
                if (video == null || !video.hasVideo()) {
                    throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(source.clip(), "source"),
                            "SOURCE_NOT_VIDEO", "the exact VIDEO source no longer probes as video");
                }
                trimRange(source.clip(), video);
            } else if (source.kind() == TrackKind.OVERLAY) {
                Probe graphic = probes.get(ref(source));
                int index = overlayIndex(spec, source.clip().clipId());
                var placement = spec.overlays().get(index);
                if (graphic == null || !"png".equals(graphic.videoCodec())
                        || graphic.width() < 1 || graphic.height() < 1
                        || placement.x() + graphic.width() > spec.width()
                        || placement.y() + graphic.height() > spec.height()) {
                    throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(source.clip(), "source"),
                            "OVERLAY_SOURCE_NOT_PNG", "the exact J18 graphic must remain a positioned PNG within the output frame");
                }
            }
        }
    }

    private static long requireBoundedRegularFile(Path file, long maximumBytes, String label) throws IOException {
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(label + " is missing or is not a regular non-symlink file");
        }
        long size = Files.size(file);
        if (size < 1 || size > maximumBytes) {
            throw new IllegalArgumentException(label + " is outside the accepted output byte bound");
        }
        return size;
    }

    private static StagedReadbackFile stageRegisteredReadbackFile(
            Path source, Path target, long maximumBytes, String label) throws IOException {
        long declaredSize = requireBoundedRegularFile(source, maximumBytes, label);
        MessageDigest digest = digest();
        long copied = 0;
        try (var input = Files.newInputStream(source, java.nio.file.StandardOpenOption.READ,
                     java.nio.file.LinkOption.NOFOLLOW_LINKS);
             OutputStream output = new DigestOutputStream(Files.newOutputStream(target,
                     java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE), digest)) {
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                int count = input.read(buffer);
                if (count < 0) break;
                copied = Math.addExact(copied, count);
                if (copied > maximumBytes) {
                    throw new IllegalArgumentException(label + " exceeds the accepted output byte bound");
                }
                output.write(buffer, 0, count);
            }
        }
        String sha256 = HexFormat.of().formatHex(digest.digest());
        if (copied != declaredSize || Files.size(source) != declaredSize
                || !sha256.equals(sha256NoFollow(source))) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException(label + " changed while being staged");
        }
        return new StagedReadbackFile(target, sha256, copied);
    }

    private static void requireReadbackUnchanged(
            Path source, StagedReadbackFile staged, long maximumBytes, String label) throws IOException {
        long currentSize = requireBoundedRegularFile(source, maximumBytes, label);
        if (currentSize != staged.sizeBytes() || !staged.sha256().equals(sha256NoFollow(source))) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException(
                    label + " changed during revalidation");
        }
    }

    private static String sha256NoFollow(Path file) throws IOException {
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("revalidation input is not a regular non-symlink file");
        }
        MessageDigest digest = digest();
        try (var input = Files.newInputStream(file, java.nio.file.StandardOpenOption.READ,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                int count = input.read(buffer);
                if (count < 0) break;
                digest.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void requireCurrentVerificationLease(BooleanSupplier fence) {
        final boolean current;
        try {
            current = fence.getAsBoolean();
        } catch (RuntimeException unavailable) {
            throw new IllegalStateException("registered render output revalidation lease is unavailable", unavailable);
        }
        if (!current) {
            throw new IllegalStateException("registered render output revalidation lease is stale or unavailable");
        }
    }

    private static List<RenderSourceArtifactVersionRef> exactSourceVersionRefs(String tenantId, List<Resolved> sources) {
        List<RenderSourceArtifactVersionRef> refs = new ArrayList<>(sources.size());
        for (Resolved source : sources) {
            refs.add(new RenderSourceArtifactVersionRef(tenantId, source.artifact().artifactId(),
                    source.artifact().versionId()));
        }
        return List.copyOf(refs);
    }

    private static String canonicalProjectRevisionRef(String tenantId, String projectId, String revisionId) {
        return com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(Map.of(
                "objectType", "media.domain.project-revision",
                "identity", Map.of("tenantId", tenantId, "projectId", projectId, "revisionId", revisionId)));
    }

    /**
     * All four output caps are immutable admission data except the current host cap. Keeping the persisted effective
     * cap in the minimum prevents a later host configuration increase from widening an already accepted job.
     */
    static long effectiveCanonicalOutputBudget(
            RenderSubmissionSnapshot snapshot, long profileMaximumBytes, long hostMaximumBytes) {
        Objects.requireNonNull(snapshot, "snapshot");
        if (profileMaximumBytes < 1 || hostMaximumBytes < 1) {
            throw new IllegalArgumentException("canonical profile and host output bounds must be positive");
        }
        Object rawBounds = snapshot.resolvedPurposeAndRightsDecisionRefs().get("renderExecutionBounds");
        if (!(rawBounds instanceof Map<?, ?> bounds)) {
            throw new IllegalArgumentException("accepted renderExecutionBounds are missing from the render snapshot");
        }
        long callerMaximum = exactPositiveLong(
                bounds.get("maximumOutputBytes"), "renderExecutionBounds.maximumOutputBytes");
        long persistedEffectiveMaximum = exactPositiveLong(
                bounds.get("effectiveMaximumOutputBytes"), "renderExecutionBounds.effectiveMaximumOutputBytes");
        return Math.min(Math.min(callerMaximum, persistedEffectiveMaximum),
                Math.min(profileMaximumBytes, hostMaximumBytes));
    }

    private static long exactPositiveLong(Object rawValue, String field) {
        final long value;
        try {
            if (rawValue instanceof Byte || rawValue instanceof Short
                    || rawValue instanceof Integer || rawValue instanceof Long) {
                value = ((Number) rawValue).longValue();
            } else if (rawValue instanceof java.math.BigInteger integer) {
                value = integer.longValueExact();
            } else if (rawValue instanceof BigDecimal decimal) {
                value = decimal.longValueExact();
            } else {
                throw new IllegalArgumentException(field + " must be an exact integer byte count");
            }
        } catch (ArithmeticException outsideRange) {
            throw new IllegalArgumentException(field + " must be an exact integer byte count", outsideRange);
        }
        if (value < 1) throw new IllegalArgumentException(field + " must be positive");
        return value;
    }

    private static RequiredCompanionArtifact captionCompanionRequirement(
            RenderSubmissionSnapshot snapshot, Request request, List<Resolved> sources) {
        List<RenderSourceArtifactVersionRef> exactCaptionSources = sources.stream()
                .filter(source -> source.kind() == TrackKind.CAPTION)
                .map(source -> new RenderSourceArtifactVersionRef(snapshot.resolvedPlan().tenantId(),
                        source.artifact().artifactId(), source.artifact().versionId()))
                .toList();
        List<RequiredCompanionArtifact> requirements = snapshot.requiredCompanionArtifacts();
        if (exactCaptionSources.isEmpty()) {
            if (!requirements.isEmpty()) {
                throw new IllegalArgumentException("render snapshot requires a caption companion without caption sources");
            }
            return null;
        }
        if (requirements.size() != 1) {
            throw new IllegalArgumentException("render snapshot must require exactly one caption companion for caption sources");
        }
        RequiredCompanionArtifact requirement = requirements.getFirst();
        if (requirement.kind() != RequiredCompanionArtifactKind.CAPTION_WEBVTT_SIDECAR
                || !requirement.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                || !requirement.exactOrderedCaptionSourceVersionRefs().equals(exactCaptionSources)) {
            throw new IllegalArgumentException("caption companion requirement does not match the exact ordered caption sources");
        }
        if (!request.spec().captions().mux()) {
            throw MediaDevCompositePlan.bad("composition.captions", "CAPTION_COMPANION_REQUIRES_MUX",
                    "caption sources in the canonical final-playable profile must be muxed into mov_text");
        }
        return requirement;
    }

    private void validateOwnerRendererRequest(
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            RenderSubmissionSnapshot snapshot,
            PreparedRender prepared) {
        boolean j18 = MediaJ18RenderContracts.isMultitrackProfile(ownerRequest.profile().version().profileRef());
        int expectedFps = j18 ? MediaCanonicalRecorderRenderPlanResolver.J18_FPS : 30;
        if (!ownerRequest.requestId().equals(snapshot.requestId())
                || !ownerRequest.projectId().equals(prepared.revision().projectId())
                || !ownerRequest.revisionId().equals(prepared.revision().revisionId())
                || !ownerRequest.timelineId().equals(prepared.timeline().timelineId())
                || !ownerRequest.timelineSemanticVersionId().equals(prepared.timeline().semanticVersionId())
                || !ownerRequest.exactTimelineSnapshot().equals(prepared.timeline())
                || !ownerRequest.profile().version().equals(snapshot.renderProfile())
                || ownerRequest.frameRateNumerator() != expectedFps || ownerRequest.frameRateDenominator() != 1
                || ownerRequest.durationFrames() != prepared.planned().totalFrames()
                || ownerRequest.maxOutputBytes() < 1
                || !ownerRequest.outputSlotId().equals(snapshot.outputSlotId())
                || ownerRequest.profile().outputSlots().size() != 1
                || !ownerRequest.profile().outputSlots().getFirst().slotId().equals(ownerRequest.outputSlotId())
                || !"final-playable-recording".equals(ownerRequest.profile().outputSlots().getFirst().kind())) {
            throw new IllegalArgumentException("owner-derived renderer request does not match the exact accepted plan and profile");
        }
        List<MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource> expectedSources = roleBoundSources(
                snapshot.resolvedPlan().tenantId(), prepared.timeline(), j18);
        if (!expectedSources.equals(ownerRequest.orderedSourceClips())) {
            throw new IllegalArgumentException("owner-derived source roles do not match the exact timeline snapshot");
        }
        List<RenderSourceArtifactVersionRef> expectedCaptionSources = expectedSources.stream()
                .filter(source -> source.role() == MediaCanonicalRecorderRenderPlanResolver.SourceRole.CAPTION)
                .map(MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource::sourceVersion).toList();
        List<MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource> expectedCaptionClips = expectedSources.stream()
                .filter(source -> source.role() == MediaCanonicalRecorderRenderPlanResolver.SourceRole.CAPTION).toList();
        if (!expectedCaptionClips.equals(ownerRequest.exactOrderedCaptionClipRefs())
                || ownerRequest.captionSidecarRequired() != !expectedCaptionSources.isEmpty()) {
            throw new IllegalArgumentException("owner-derived caption sidecar requirement does not match exact caption clips");
        }
        Spec expectedComposition = MediaCanonicalRecorderRenderPlanResolver.compositionSpec(
                ownerRequest.profile(), expectedSources);
        if (!Objects.equals(expectedComposition, ownerRequest.compositionSpec())) {
            throw new IllegalArgumentException("owner-derived composition controls do not match the immutable profile");
        }
        if (j18) {
            if (prepared.planned().creditSlate() != null || ownerRequest.creditSlate() != null) {
                throw new IllegalArgumentException("J18 profile does not admit a synthetic or dedicated CREDIT slate");
            }
            return;
        }
        var plannedCredit = prepared.planned().creditSlate();
        var ownerCredit = ownerRequest.creditSlate();
        if (plannedCredit == null || !ownerCredit.clipId().equals(plannedCredit.clip().clipId())
                || !ownerCredit.sourceVersion().equals(new RenderSourceArtifactVersionRef(
                        snapshot.resolvedPlan().tenantId(), plannedCredit.clip().source().artifactId(),
                        plannedCredit.clip().source().artifactVersionId()))
                || !ownerCredit.storyStart().equals(plannedCredit.clip().storyStart())
                || !ownerCredit.storyEnd().equals(plannedCredit.clip().storyStart()
                        .plus(plannedCredit.clip().storyDuration()))
                || !ownerCredit.fullFrame() || !ownerCredit.opaque()) {
            throw new IllegalArgumentException("owner-derived CREDIT binding does not match the exact planned final slate");
        }
    }

    private static List<MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource> roleBoundSources(
            String tenantId, TimelineSnapshot timeline, boolean j18) {
        Map<String, Track> tracks = new LinkedHashMap<>();
        for (Track track : timeline.graph().tracks()) tracks.put(track.trackId(), track);
        List<MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource> sources = new ArrayList<>();
        for (Clip clip : timeline.graph().clips()) {
            Track track = tracks.get(clip.trackId());
            MediaCanonicalRecorderRenderPlanResolver.SourceRole role = switch (track.kind()) {
                case VIDEO -> MediaCanonicalRecorderRenderPlanResolver.SourceRole.CAPTURE;
                case AUDIO -> MediaCanonicalRecorderRenderPlanResolver.SourceRole.NARRATION;
                case CAPTION -> MediaCanonicalRecorderRenderPlanResolver.SourceRole.CAPTION;
                case OVERLAY -> {
                    if (j18) {
                        if (track.semanticRole() != null) {
                            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "trackId"),
                                    "TRACK_ROLE_NOT_ADMITTED", "J18 does not admit a dedicated CREDIT track");
                        }
                        yield MediaCanonicalRecorderRenderPlanResolver.SourceRole.GRAPHIC;
                    }
                    if (track.semanticRole() != com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole.CREDIT) {
                        throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "trackId"),
                                "TRACK_ROLE_NOT_ADMITTED", "the canonical final-playable profile admits only CREDIT OVERLAY clips");
                    }
                    yield MediaCanonicalRecorderRenderPlanResolver.SourceRole.CREDIT;
                }
            };
            sources.add(new MediaCanonicalRecorderRenderPlanResolver.RoleBoundSource(role, clip.clipId(), clip.sceneId(),
                    clip.trackId(), new RenderSourceArtifactVersionRef(tenantId, clip.source().artifactId(),
                    clip.source().artifactVersionId()), clip.sourceIn(), clip.sourceOut(), clip.storyStart(),
                    clip.storyStart().plus(clip.storyDuration())));
        }
        return List.copyOf(sources);
    }

    private Spec exactOwnerGeometry(
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            List<Resolved> sources,
            Map<String, Probe> probes) {
        List<Probe> videoProbes = sources.stream().filter(source -> source.kind() == TrackKind.VIDEO)
                .map(source -> probes.get(ref(source))).toList();
        if (videoProbes.isEmpty()) {
            throw MediaDevCompositePlan.bad("timeline.clips", "TIMELINE_NO_VIDEO",
                    "the canonical final-playable profile requires VIDEO source versions");
        }
        if (MediaJ18RenderContracts.isMultitrackProfile(ownerRequest.profile().version().profileRef())) {
            for (Probe probe : videoProbes) {
                if (!probe.hasVideo() || probe.width() < 2 || probe.height() < 2
                        || probe.width() > 8192 || probe.height() > 8192) {
                    throw MediaDevCompositePlan.bad("timeline.videoSources", "VIDEO_GEOMETRY_NOT_ADMITTED",
                            "J18 VIDEO sources must have decodable dimensions within 2..8192 pixels");
                }
            }
            return Objects.requireNonNull(ownerRequest.compositionSpec(), "J18 compositionSpec");
        }
        Probe first = videoProbes.getFirst();
        int width = first.width();
        int height = first.height();
        if (!first.hasVideo() || width < 2 || height < 2 || width > 1920 || height > 1080
                || width % 2 != 0 || height % 2 != 0) {
            throw MediaDevCompositePlan.bad("timeline.videoSources", "VIDEO_GEOMETRY_NOT_ADMITTED",
                    "selected VIDEO source dimensions must be uniform, even, and within the DEV render profile");
        }
        for (Probe probe : videoProbes) {
            if (!probe.hasVideo() || probe.width() != width || probe.height() != height) {
                throw MediaDevCompositePlan.bad("timeline.videoSources", "VIDEO_GEOMETRY_NOT_ADMITTED",
                        "selected VIDEO source versions must have one exact shared geometry; cropping or stretching is unsupported");
            }
        }
        return new Spec(width, height, ownerRequest.frameRateNumerator(), GapPolicy.REFUSE, CaptionMode.MUX,
                Color.NEUTRAL, List.of(), List.of());
    }

    private CaptionSidecarCandidate prepareCaptionSidecar(
            Path work, List<MediaDevWebVtt.Cue> cues, RequiredCompanionArtifact requirement, long maxBytes,
            String outputIdentity) throws IOException {
        if (cues.isEmpty()) {
            throw MediaDevCompositePlan.bad("composition.captions", "CAPTION_COMPANION_CUES_EMPTY",
                    "caption sources produced no cues for the required mov_text track and WebVTT companion");
        }
        Path file = work.resolve("caption-companion.vtt");
        writeWebVtt(file, cues, outputIdentity);
        long size = Files.size(file);
        if (size < 1 || size > maxBytes) {
            throw MediaDevCompositePlan.bad("composition.captions", "CAPTION_COMPANION_SIZE_LIMIT",
                    "the required WebVTT companion exceeds the render output budget");
        }
        String digest = sha256(file);
        String cueDigest = cueTimingDigest(cues);
        if (!cueDigest.equals(readbackCueTimingDigest(file, cues.size(), size))) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_SIDECAR_TIMING_MISMATCH");
        }
        return new CaptionSidecarCandidate(file, requirement, cueDigest, cues.size(), digest, size);
    }

    private VerifiedCaptionWebVttCompanion verifyCaptionCompanion(
            CaptionSidecarCandidate sidecar, String playableDigest, Path mp4, Path work,
            BoundedProcessRunner.CancellationToken cancellation) throws IOException {
        checkBeforeProcess(cancellation);
        Path demuxed = work.resolve("muxed-caption-readback.vtt");
        long readbackLimit = Math.min(config.maxOutputBytes(), Math.max(1L << 20, sidecar.sizeBytes() + (1L << 20)));
        BoundedProcessRunner.Result decoded = BoundedProcessRunner.run(List.of(config.ffmpeg().toString(), "-nostdin",
                "-hide_banner", "-loglevel", "error", "-y", "-i", mp4.toString(), "-map", "0:s:0",
                "-c:s", "webvtt", "-f", "webvtt", demuxed.toString()), work, Map.of(), Duration.ofSeconds(60),
                1 << 16, 1 << 16, cancellation, demuxed, readbackLimit);
        cancelled(cancellation);
        if (!decoded.succeeded()) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_FAILED");
        }
        String decodedDigest = readbackCueTimingDigest(demuxed, sidecar.cueCount(), readbackLimit);
        if (!sidecar.cueTimingDigest().equals(decodedDigest)) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_MISMATCH");
        }
        return new VerifiedCaptionWebVttCompanion(
                sidecar.requirement().kind(), sidecar.requirement().expectedOutputSlotRef(),
                sidecar.requirement().exactOrderedCaptionSourceVersionRefs(), sidecar.requirement().timingBinding(),
                MediaRecorderRenderContracts.CAPTION_CUE_TIMING_SCHEMA_ID, sidecar.cueTimingDigest(),
                sidecar.cueCount(), "text/vtt", sidecar.sha256(), playableDigest, sidecar.sizeBytes());
    }

    private static void writeWebVtt(
            Path target, List<MediaDevWebVtt.Cue> cues, String outputIdentity) throws IOException {
        try (var writer = Files.newBufferedWriter(target, StandardCharsets.UTF_8)) {
            writer.write("WEBVTT\n\n");
            if (outputIdentity != null && !outputIdentity.isBlank()) {
                writer.write("NOTE media.dev.composite-render attempt=");
                writer.write(outputIdentity);
                writer.write("\n\n");
            }
            for (MediaDevWebVtt.Cue cue : cues) {
                writer.write(MediaDevWebVtt.timingLine(cue));
                writer.write('\n');
                writer.write(cue.text());
                writer.write("\n\n");
            }
        }
    }

    private static String cueTimingDigest(List<MediaDevWebVtt.Cue> cues) {
        MessageDigest digest = digest();
        digest.update((byte) '[');
        for (int index = 0; index < cues.size(); index++) {
            if (index > 0) digest.update((byte) ',');
            updateCueDigest(digest, index, cues.get(index));
        }
        digest.update((byte) ']');
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    private static String readbackCueTimingDigest(Path vtt, int expectedCueCount, long maximumBytes) throws IOException {
        if (!Files.isRegularFile(vtt, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.size(vtt) < 1 || Files.size(vtt) > maximumBytes) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_SIZE_INVALID");
        }
        MessageDigest digest = digest();
        digest.update((byte) '[');
        int cueCount = 0;
        try (var reader = Files.newBufferedReader(vtt, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header != null && header.startsWith("\ufeff")) header = header.substring(1);
            if (header == null || !header.startsWith("WEBVTT")) {
                throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_INVALID");
            }
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) { }
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (line.equals("NOTE") || line.startsWith("NOTE ")) {
                    while ((line = reader.readLine()) != null && !line.isEmpty()) { }
                    continue;
                }
                String timing = line;
                java.util.regex.Matcher matcher = READBACK_WEBVTT_TIMING.matcher(timing);
                if (!matcher.matches()) {
                    timing = reader.readLine();
                    if (timing == null) {
                        throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_INVALID");
                    }
                    matcher = READBACK_WEBVTT_TIMING.matcher(timing);
                }
                if (!matcher.matches() || matcher.group(9) != null && !matcher.group(9).isBlank()) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_INVALID");
                }
                long start = readbackMillis(matcher, 1);
                long end = readbackMillis(matcher, 5);
                if (end <= start || cueCount >= expectedCueCount) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_MISMATCH");
                }
                StringBuilder text = new StringBuilder();
                String cueText;
                while ((cueText = reader.readLine()) != null && !cueText.isEmpty()) {
                    if (cueText.length() > MediaDevWebVtt.MAX_LINE_CHARS) {
                        throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_INVALID");
                    }
                    int nextLength = text.length() + cueText.length() + (text.isEmpty() ? 0 : 1);
                    if (nextLength > MediaDevWebVtt.MAX_CUE_TEXT_CHARS) {
                        throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_INVALID");
                    }
                    if (text.length() > 0) text.append('\n');
                    text.append(cueText);
                }
                if (text.isEmpty()) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_INVALID");
                }
                if (cueCount > 0) digest.update((byte) ',');
                updateCueDigest(digest, cueCount, new MediaDevWebVtt.Cue(start, end, text.toString()));
                cueCount++;
                if (cueText == null) break;
            }
        }
        digest.update((byte) ']');
        if (cueCount != expectedCueCount) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_MISMATCH");
        }
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    private static void updateCueDigest(MessageDigest digest, int index, MediaDevWebVtt.Cue cue) {
        RationalTime start = new RationalTime(cue.startMillis(), 1000, 1, Clock.STORY);
        RationalTime end = new RationalTime(cue.endMillis(), 1000, 1, Clock.STORY);
        Map<String, Object> value = Map.of(
                "cueOrder", index,
                "storyStart", Map.of("ticks", Long.toString(start.ticks()),
                        "rateNumerator", Long.toString(start.rateNumerator()),
                        "rateDenominator", Long.toString(start.rateDenominator()), "clock", start.clock().name()),
                "storyEnd", Map.of("ticks", Long.toString(end.ticks()),
                        "rateNumerator", Long.toString(end.rateNumerator()),
                        "rateDenominator", Long.toString(end.rateDenominator()), "clock", end.clock().name()),
                "text", cue.text());
        digest.update(com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(value)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static long readbackMillis(java.util.regex.Matcher matcher, int group) {
        try {
            long hours = matcher.group(group) == null ? 0 : Long.parseLong(matcher.group(group));
            if (hours > 10_000) throw new ArithmeticException("caption cue time exceeds the renderer limit");
            long minutes = Math.addExact(Math.multiplyExact(hours, 60), Long.parseLong(matcher.group(group + 1)));
            long seconds = Math.addExact(Math.multiplyExact(minutes, 60), Long.parseLong(matcher.group(group + 2)));
            return Math.addExact(Math.multiplyExact(seconds, 1000), Long.parseLong(matcher.group(group + 3)));
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_TIMING_READBACK_INVALID");
        }
    }

    private PreparedRender prepare(String tenantId, String principalId, Request request) {
        return prepare(tenantId, principalId, request, false);
    }

    private PreparedRender prepare(String tenantId, String principalId, Request request,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest, String purpose) {
        if (ownerRequest == null) return prepare(tenantId, principalId, request, false);
        String profileRef = ownerRequest.profile().version().profileRef();
        Planned planned = preparePlan(request, ownerRequest.exactTimelineSnapshot(), true, profileRef);
        Revision revision = projects.revision(tenantId, principalId, request.projectId(), request.revisionId());
        TimelineSnapshot timeline = revision.timelines().stream()
                .filter(snapshot -> snapshot.timelineId().equals(request.timelineId())).findFirst()
                .orElseThrow(() -> MediaDevCompositePlan.bad("timelineId", "TIMELINE_NOT_FOUND",
                        "timeline is not part of the requested revision"));
        if (!timeline.equals(ownerRequest.exactTimelineSnapshot())) {
            throw new IllegalArgumentException("owner-derived renderer timeline no longer matches the exact project revision");
        }
        PreparedRender prepared = prepareResolved(tenantId, principalId, request, revision, timeline, planned, purpose);
        if (MediaJ18RenderContracts.isMultitrackProfile(profileRef)) {
            Map<String, MediaArtifact> byClip = new LinkedHashMap<>();
            for (Resolved source : prepared.sources()) byClip.put(source.clip().clipId(), source.artifact());
            List<MediaArtifact> ordered = ownerRequest.orderedSourceClips().stream()
                    .map(role -> byClip.get(role.clipId())).toList();
            if (ordered.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("generated creative source manifest is incomplete");
            }
            MediaCanonicalRecorderRenderPlanResolver.validateCreativeSources(
                    profileRef, ownerRequest.orderedSourceClips(), ordered);
        }
        return prepared;
    }

    private PreparedRender prepare(String tenantId, String principalId, Request request,
                                   boolean canonicalFinalPlayableProfile) {
        return prepare(tenantId, principalId, request, canonicalFinalPlayableProfile, "");
    }

    private PreparedRender prepare(String tenantId, String principalId, Request request,
                                   boolean canonicalFinalPlayableProfile, String purpose) {
        Revision revision = projects.revision(tenantId, principalId, request.projectId(), request.revisionId());
        TimelineSnapshot timeline = revision.timelines().stream()
                .filter(snapshot -> snapshot.timelineId().equals(request.timelineId())).findFirst()
                .orElseThrow(() -> MediaDevCompositePlan.bad("timelineId", "TIMELINE_NOT_FOUND",
                        "timeline is not part of the requested revision"));
        if (request.maxOutputBytes() < 1 || request.maxOutputBytes() > config.maxOutputBytes()) {
            throw MediaDevCompositePlan.bad("limits.maxOutputBytes", "RENDER_OUTPUT_BUDGET_EXCEEDED",
                    "maxOutputBytes must be within [1, " + config.maxOutputBytes() + "]");
        }
        Planned planned = preparePlan(request, timeline, canonicalFinalPlayableProfile,
                canonicalFinalPlayableProfile ? MediaCanonicalRecorderRenderPlanResolver.PROFILE_ID : null);
        return prepareResolved(tenantId, principalId, request, revision, timeline, planned, purpose);
    }

    private Planned preparePlan(Request request, TimelineSnapshot timeline,
            boolean canonicalProfile, String profileRef) {
        MediaDevCompositePlan.Limits limits = new MediaDevCompositePlan.Limits(config.maxClips(), config.maxSeconds());
        if (!canonicalProfile) return MediaDevCompositePlan.plan(timeline, request.spec(), limits);
        if (MediaJ18RenderContracts.isMultitrackProfile(profileRef)) {
            return MediaDevCompositePlan.planCanonicalJ18(timeline, request.spec(), limits);
        }
        return MediaDevCompositePlan.planCanonicalFinalPlayable(timeline, request.spec(), limits);
    }

    private PreparedRender prepareResolved(String tenantId, String principalId, Request request,
            Revision revision, TimelineSnapshot timeline, Planned planned, String purpose) {
        if (request.maxOutputBytes() < 1 || request.maxOutputBytes() > config.maxOutputBytes()) {
            throw MediaDevCompositePlan.bad("limits.maxOutputBytes", "RENDER_OUTPUT_BUDGET_EXCEEDED",
                    "maxOutputBytes must be within [1, " + config.maxOutputBytes() + "]");
        }
        Map<String, Track> tracks = new LinkedHashMap<>();
        for (Track track : timeline.graph().tracks()) tracks.put(track.trackId(), track);
        List<Resolved> sources = resolve(tenantId, principalId, timeline, tracks);
        currentSourceUseEvidence(tenantId, principalId, sources, false, purpose);
        List<Object> fingerprintParts = new ArrayList<>(List.of(request.projectId(), request.revisionId(),
                request.timelineId(), timeline.semanticVersionId(), request.spec().width(), request.spec().height(),
                request.spec().fps(), request.spec().gap(), request.spec().captions(), request.spec().color(),
                request.spec().overlays(), request.spec().gains(), request.maxOutputBytes(),
                request.spec().audioPeakPolicy().name(), request.spec().truePeakCeilingDbtp()));
        if (!request.annotations().isEmpty()) fingerprintParts.add("annotations=" + request.annotations());
        if (!purpose.isEmpty()) fingerprintParts.add("sourcePurpose=" + purpose);
        for (Resolved source : sources) {
            fingerprintParts.add(source.clip().clipId() + "|" + source.artifact().artifactId() + "|"
                    + source.artifact().versionId() + "|" + source.artifact().sha256());
        }
        String fingerprint = MediaDevRequestLedger.fingerprint(SCHEMA, fingerprintParts.toArray());
        return new PreparedRender(revision, timeline, planned, sources, fingerprint, purpose);
    }

    private List<String> currentSourceUseEvidence(
            String tenantId, String principalId, List<Resolved> sources, boolean rereadExactVersion, String purpose) {
        List<String> evidence = new ArrayList<>();
        Set<String> checked = new LinkedHashSet<>();
        for (Resolved source : sources) {
            MediaArtifact original = source.artifact();
            if (checked.add(original.artifactId() + "@" + original.versionId())) {
                MediaArtifact current = rereadExactVersion
                        ? support.exact(tenantId, principalId, original.artifactId(), original.versionId())
                        : original;
                if (!original.sha256().equals(current.sha256())) {
                    throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
                }
                evidence.add(support.requireProcessing(tenantId, principalId, current, purpose).evidenceRef());
            }
        }
        if (captionUseGate != null) {
            for (Resolved source : sources) {
                if (source.kind() == TrackKind.CAPTION) captionUseGate.requireReviewed(tenantId, principalId, source.artifact());
            }
        }
        return evidence;
    }

    private List<Resolved> resolve(String tenantId, String principalId, TimelineSnapshot timeline,
                                   Map<String, Track> tracks) {
        List<Clip> ordered = timeline.graph().clips();
        List<Resolved> resolved = new ArrayList<>();
        long total = 0;
        for (Clip clip : ordered) {
            TrackKind kind = tracks.get(clip.trackId()).kind();
            MediaArtifact artifact = support.exact(tenantId, principalId, clip.source().artifactId(),
                    clip.source().artifactVersionId());
            if (!supportsSourceType(kind, artifact.contentType())) {
                throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"), "SOURCE_FORMAT_NOT_SUPPORTED",
                        "the " + kind + " source type " + baseType(artifact.contentType())
                                + " is not supported by the composite render");
            }
            if (artifact.sizeBytes() > config.maxSourceBytes()) {
                throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"), "RENDER_LIMIT_EXCEEDED",
                        "the source exceeds the " + config.maxSourceBytes() + " byte ceiling");
            }
            total += artifact.sizeBytes();
            resolved.add(new Resolved(clip, kind, artifact));
        }
        if (total > config.maxTotalSourceBytes()) {
            throw MediaDevCompositePlan.bad("timeline.clips", "RENDER_LIMIT_EXCEEDED",
                    "the sources exceed the aggregate " + config.maxTotalSourceBytes() + " byte budget");
        }
        return resolved;
    }

    static boolean supportsSourceType(TrackKind kind, String contentType) {
        String type = baseType(contentType);
        return switch (kind) {
            case VIDEO -> VIDEO_TYPES.contains(type);
            case AUDIO -> AUDIO_TYPES.contains(type);
            case OVERLAY -> type.equals("image/png");
            case CAPTION -> type.equals("text/vtt");
        };
    }

    private static String baseType(String contentType) {
        String lower = contentType.toLowerCase(Locale.ROOT);
        int parameters = lower.indexOf(';');
        return (parameters < 0 ? lower : lower.substring(0, parameters)).trim();
    }

    // ---------------------------------------------------------------- production

    private Result produce(MediaDevProjectRenderRuntime.RegistrationContext context,
                           String tenantId, String principalId, Request request, PreparedRender prepared) {
        context.authorize(MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE);
        try (VerifiedRenderOutput output = produceVerifiedOutput(tenantId, principalId, request, prepared)) {
            byte[] bytes = Files.readAllBytes(output.file());
            List<String> currentEvidence = currentSourceUseEvidence(
                    tenantId, principalId, prepared.sources(), true, prepared.sourcePurpose());
            context.authorize(MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE);
            return register(context, tenantId, principalId, request, prepared.revision(), prepared.timeline(), prepared.planned(),
                    prepared.sources(), currentEvidence, output.built, output.verification, bytes, output.cueCount);
        } catch (IOException failure) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("IO_ERROR");
        }
    }

    private VerifiedRenderOutput produceVerifiedOutput(
            String tenantId, String principalId, Request request, PreparedRender prepared) {
        return produceVerifiedOutput(tenantId, principalId, request, prepared, () -> true);
    }

    private VerifiedRenderOutput produceVerifiedOutput(
            String tenantId, String principalId, Request request, PreparedRender prepared,
            BooleanSupplier currentClaimFence) {
        return produceVerifiedOutput(tenantId, principalId, request, prepared, currentClaimFence, () -> { });
    }

    private VerifiedRenderOutput produceVerifiedOutput(
            String tenantId, String principalId, Request request, PreparedRender prepared,
            BooleanSupplier currentClaimFence, Runnable beforeEncoderDispatch) {
        return produceVerifiedOutput(tenantId, principalId, request, prepared, currentClaimFence,
                beforeEncoderDispatch, null);
    }

    private VerifiedRenderOutput produceVerifiedOutput(
            String tenantId, String principalId, Request request, PreparedRender prepared,
            BooleanSupplier currentClaimFence, Runnable beforeEncoderDispatch,
            RequiredCompanionArtifact captionCompanionRequirement) {
        return produceVerifiedOutput(tenantId, principalId, request, prepared, currentClaimFence,
                beforeEncoderDispatch, captionCompanionRequirement, null);
    }

    private VerifiedRenderOutput produceVerifiedOutput(
            String tenantId, String principalId, Request request, PreparedRender prepared,
            BooleanSupplier currentClaimFence, Runnable beforeEncoderDispatch,
            RequiredCompanionArtifact captionCompanionRequirement,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest) {
        return produceVerifiedOutput(tenantId, principalId, request, prepared, currentClaimFence,
                beforeEncoderDispatch, captionCompanionRequirement, ownerRequest, "");
    }

    private VerifiedRenderOutput produceVerifiedOutput(
            String tenantId, String principalId, Request request, PreparedRender prepared,
            BooleanSupplier currentClaimFence, Runnable beforeEncoderDispatch,
            RequiredCompanionArtifact captionCompanionRequirement,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            String outputIdentity) {
        return produceVerifiedOutput(tenantId, principalId, request, prepared, currentClaimFence,
                beforeEncoderDispatch, captionCompanionRequirement, ownerRequest, outputIdentity, null);
    }

    private VerifiedRenderOutput produceVerifiedOutput(
            String tenantId, String principalId, Request request, PreparedRender prepared,
            BooleanSupplier currentClaimFence, Runnable beforeEncoderDispatch,
            RequiredCompanionArtifact captionCompanionRequirement,
            MediaCanonicalRecorderRenderPlanResolver.RendererRequest ownerRequest,
            String outputIdentity, BoundedProcessRunner.CancellationSource requestedCancellation) {
        Spec spec = request.spec();
        Planned planned = prepared.planned();
        List<Resolved> sources = prepared.sources();
        String key = tenantId + "\u0000" + principalId + "\u0000" + request.requestId();
        BoundedProcessRunner.CancellationSource cancellation = requestedCancellation == null
                ? new BoundedProcessRunner.CancellationSource() : requestedCancellation;
        ClaimFencedCancellationToken processCancellation = new ClaimFencedCancellationToken(cancellation, currentClaimFence);
        if (inFlight.putIfAbsent(key, cancellation) != null) {
            throw new SpeechRefusedException(409, "REQUEST_IN_PROGRESS",
                    "the same requestId is already rendering in this process; retry the same requestId");
        }
        Path work = null;
        boolean outputOwnsWorkspace = false;
        try {
            cancelled(processCancellation);
            Map<String, Object> profileConfiguration = ownerRequest == null
                    ? Map.of() : ownerRequest.profile().configuration();
            long staged = stagedSourceBytes(sources);
            long audioRawScratch = planned.audio().isEmpty() ? 0
                    : Math.multiplyExact(audioTimelineSamples(planned.totalFrames(), spec.fps()), 8L);
            long captionSourceBytes = captionCompanionRequirement == null ? 0 : captionSourceBytes(sources);
            long companionScratch = captionCompanionScratchBytes(
                    request.maxOutputBytes(), captionSourceBytes, captionCompanionRequirement != null);
            long staging = audioStagingBytes(staged, audioRawScratch, companionScratch, false);
            long stagingLimit = effectiveStagingBudgetBytes(runtime.config().renderMaxStagingBytes(), profileConfiguration);
            if (staging > stagingLimit) {
                throw MediaDevCompositePlan.bad("limits.staging", "STAGING_BUDGET_EXCEEDED",
                        "the exact sources and bounded audio/companion scratch exceed the configured staging budget"
                                + " (" + staging + " bytes required, " + stagingLimit + " allowed); nothing was staged");
            }
            long spaceReserve = effectiveMinimumFreeSpaceReserveBytes(config.spaceReserveBytes(), profileConfiguration);
            long required = Math.addExact(Math.addExact(Math.addExact(staged, audioRawScratch),
                    Math.addExact(request.maxOutputBytes(), companionScratch)), spaceReserve);
            long free = freeSpace.getAsLong();
            if (free < required) {
                throw MediaDevCompositePlan.bad("limits.space", "RENDER_SPACE_BUDGET",
                        "not enough free space for the sources, the output budget and the reserve (" + required
                                + " bytes needed, " + free + " available); nothing was staged");
            }
            work = Files.createTempDirectory(config.tempRoot(), WORK_PREFIX + ProcessHandle.current().pid() + "-");
            cancelled(processCancellation);
            Map<String, Path> files = new LinkedHashMap<>();
            Map<String, Probe> probes = new LinkedHashMap<>();
            int index = 0;
            for (Resolved source : sources) {
                String ref = source.artifact().artifactId() + "@" + source.artifact().versionId();
                if (files.containsKey(ref) || source.kind() == TrackKind.CAPTION) continue;
                Path file = work.resolve("src-" + (index++) + extension(source));
                stage(tenantId, principalId, source.artifact(), file, processCancellation);
                files.put(ref, file);
                probes.put(ref, probe(file, processCancellation));
                cancelled(processCancellation);
            }
            if (ownerRequest != null) {
                spec = exactOwnerGeometry(ownerRequest, sources, probes);
                request = new Request(request.requestId(), request.projectId(), request.revisionId(), request.timelineId(),
                        spec, request.maxOutputBytes(), request.annotations());
                boolean j18 = MediaJ18RenderContracts.isMultitrackProfile(ownerRequest.profile().version().profileRef());
                planned = j18
                        ? MediaDevCompositePlan.planCanonicalJ18(prepared.timeline(), spec,
                                new MediaDevCompositePlan.Limits(config.maxClips(), config.maxSeconds()))
                        : MediaDevCompositePlan.planCanonicalFinalPlayable(prepared.timeline(), spec,
                                new MediaDevCompositePlan.Limits(config.maxClips(), config.maxSeconds()));
                if (planned.totalFrames() != ownerRequest.durationFrames()) {
                    throw new IllegalArgumentException("owner duration frames do not match the exact VIDEO sequence");
                }
            }
            validateSources(planned, sources, probes, spec, files, ownerRequest != null);
            List<MediaDevWebVtt.Cue> cues = captions(tenantId, principalId, planned, sources, spec);
            if (ownerRequest != null) {
                cues = cues.stream().sorted(Comparator.comparingLong(MediaDevWebVtt.Cue::startMillis)
                        .thenComparingLong(MediaDevWebVtt.Cue::endMillis)).toList();
            }
            cancelled(processCancellation);
            CaptionSidecarCandidate captionSidecar = captionCompanionRequirement == null ? null
                    : prepareCaptionSidecar(work, cues, captionCompanionRequirement, request.maxOutputBytes(),
                            outputIdentity);
            AudioMix mix = mixAudio(
                    request, planned, sources, files, probes, work, processCancellation, beforeEncoderDispatch,
                    staged, companionScratch, stagingLimit, spaceReserve);
            Built built = build(request, planned, sources, files, probes, cues, work, mix,
                    ownerRequest != null, outputIdentity);
            Path output = work.resolve("out.mp4");
            run(built.command(), work, output, request.maxOutputBytes(), processCancellation, beforeEncoderDispatch);
            cancelled(processCancellation);
            Map<String, Object> measured = verify(output, spec, planned, built, processCancellation, ownerRequest != null);
            if (!Files.isRegularFile(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("NO_OUTPUT");
            }
            long sizeBytes = Files.size(output);
            if (sizeBytes < 1 || sizeBytes > request.maxOutputBytes()) {
                throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("OUTPUT_SIZE_OUT_OF_RANGE");
            }
            String outputDigest = sha256(output);
            cancelled(processCancellation);
            VerifiedCaptionWebVttCompanion verifiedCaptionCompanion = captionSidecar == null ? null
                    : verifyCaptionCompanion(captionSidecar, outputDigest, output, work, processCancellation);
            VerifiedRenderOutput result = new VerifiedRenderOutput(
                    work, output, key, cancellation, outputDigest, sizeBytes, measured, built, cues.size(),
                    captionSidecar == null ? null : captionSidecar.file(), verifiedCaptionCompanion);
            outputOwnsWorkspace = true;
            return result;
        } catch (IOException failure) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("IO_ERROR");
        } finally {
            if (!outputOwnsWorkspace) {
                inFlight.remove(key, cancellation);
                if (cancellation.isCancelled() && !deleteTreeAndConfirm(work)) {
                    throw new RenderCancellationCleanupUnconfirmedException();
                }
                if (!cancellation.isCancelled()) deleteTree(work);
            }
        }
    }

    private static void requireCurrentRenderFence(BooleanSupplier currentClaimFence) {
        final boolean current;
        try {
            current = currentClaimFence.getAsBoolean();
        } catch (RuntimeException unavailable) {
            throw new IllegalStateException(
                    "render attempt fence could not be established before encoder dispatch", unavailable);
        }
        if (!current) {
            throw new IllegalStateException("render attempt fence is stale before encoder dispatch");
        }
    }

    private static void requireCurrentRenderRights(
            AttemptStart claim,
            RenderSubmissionSnapshot snapshot,
            Supplier<CurrentRightsReadback> currentRightsReadback) {
        final CurrentRightsReadback rights;
        try {
            rights = Objects.requireNonNull(currentRightsReadback.get(), "current rights readback");
        } catch (RuntimeException unavailable) {
            throw new IllegalStateException(
                    "current source rights could not be established for the render attempt", unavailable);
        }

        var running = claim.running();
        var attempt = claim.attempt();
        RenderPurposeBinding expectedPurpose = RenderPurposeBinding.fromSnapshot(snapshot);
        if (!rights.requestId().equals(running.requestId())
                || !rights.requestFingerprint().equals(running.requestFingerprint())
                || !rights.logicalJobId().equals(running.jobId())
                || rights.attemptNumber() != attempt.attemptNumber()
                || rights.fencingToken() != attempt.fencingToken()
                || !rights.sourceSnapshotId().equals(snapshot.sourceSnapshot().snapshotId())
                || !rights.sourceSnapshotDigest().equals(snapshot.sourceSnapshot().snapshotDigest())
                || !rights.exactSourceVersionRefs().equals(snapshot.sourceSnapshot().artifactVersionRefs())
                || !rights.purposeBinding().equals(expectedPurpose)
                || !rights.resolvedPlanVersionRef().equals(snapshot.resolvedPlan())
                || !rights.renderProfileRef().equals(snapshot.renderProfile().profileRef())
                || !rights.renderProfileVersionRef().equals(snapshot.renderProfile().profileVersionRef())
                || !rights.expectedOutputSlotRef().equals(snapshot.outputSlotId())
                || !attempt.outputSlotId().equals(snapshot.outputSlotId())
                || !rights.currentAt(java.time.Instant.now())) {
            throw new IllegalStateException(
                    "current source rights readback is stale or mismatched for the exact render attempt");
        }
    }

    /** Cooperatively cancels an in-flight render of this principal; false when nothing of this requestId is running here. */
    boolean cancel(String tenantId, String principalId, String requestId) {
        BoundedProcessRunner.CancellationSource source =
                inFlight.get(tenantId + "\u0000" + principalId + "\u0000" + requestId);
        if (source == null) return false;
        source.cancel();
        return true;
    }

    int inFlightCount() { return inFlight.size(); }

    private static void cancelled(BoundedProcessRunner.CancellationToken token) {
        if (!token.isCancelled()) return;
        if (token instanceof ClaimFencedCancellationToken fenced) {
            if (fenced.userCancellation.isCancelled()) throw renderCancelled();
            if (fenced.claimFenceFailure != null) {
                throw new IllegalStateException(
                        "render attempt fence became unavailable during active FFmpeg/FFprobe work",
                        fenced.claimFenceFailure);
            }
            if (fenced.claimFenceLost) {
                throw new IllegalStateException("render attempt fence is stale during active FFmpeg/FFprobe work");
            }
        }
        throw renderCancelled();
    }

    private static void checkBeforeProcess(BoundedProcessRunner.CancellationToken token) {
        if (token instanceof ClaimFencedCancellationToken fenced) fenced.checkBeforeProcess();
        else cancelled(token);
    }

    private static OutputStream cancellationCheckingOutputStream(
            OutputStream delegate, BoundedProcessRunner.CancellationToken cancellation) {
        return new java.io.FilterOutputStream(delegate) {
            @Override public void write(int value) throws IOException {
                cancelled(cancellation);
                out.write(value);
                cancelled(cancellation);
            }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                cancelled(cancellation);
                out.write(bytes, offset, length);
                cancelled(cancellation);
            }
        };
    }

    private static SpeechRefusedException renderCancelled() {
        return new SpeechRefusedException(409, "RENDER_CANCELLED",
                "the render was cancelled; the encoder was stopped and nothing was registered");
    }

    private static String extension(Resolved source) {
        return switch (source.kind()) {
            case VIDEO -> ".bin";
            case AUDIO -> ".aud";
            case OVERLAY -> ".png";
            case CAPTION -> ".vtt";
        };
    }

    private void stage(String tenantId, String principalId, MediaArtifact artifact, Path file) throws IOException {
        stage(tenantId, principalId, artifact, file, BoundedProcessRunner.CancellationToken.NEVER);
    }

    private void stage(String tenantId, String principalId, MediaArtifact artifact, Path file,
                       BoundedProcessRunner.CancellationToken cancellation) throws IOException {
        MessageDigest digest = digest();
        try (OutputStream out = cancellationCheckingOutputStream(
                new DigestOutputStream(Files.newOutputStream(file), digest), cancellation)) {
            cancelled(cancellation);
            runtime.copyArtifactContent(tenantId, principalId, artifact.artifactId(), artifact.version(), out,
                    config.maxSourceBytes()).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            cancelled(cancellation);
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(artifact.sha256())) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("SOURCE_DIGEST_MISMATCH");
        }
    }

    // ---------------------------------------------------------------- probing and validation

    private Probe probe(Path file, BoundedProcessRunner.CancellationToken cancellation) throws IOException {
        checkBeforeProcess(cancellation);
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(config.ffprobe().toString(), "-v", "error",
                "-show_entries", "stream=codec_type,codec_name,width,height,channels,sample_rate,duration,duration_ts,time_base,pix_fmt,color_space,color_primaries,color_transfer,color_range:format=duration",
                "-of", "json", file.toString()), file.getParent(), Map.of(), Duration.ofSeconds(30), 1 << 20, 1 << 16,
                cancellation, null, 0);
        cancelled(cancellation);
        if (result.end() == BoundedProcessRunner.End.CANCELLED) {
            throw renderCancelled();
        }
        if (!result.succeeded()) {
            throw new SpeechRefusedException(422, "SOURCE_NOT_DECODABLE", "a source could not be probed by FFprobe");
        }
        JsonNode root;
        try {
            root = MediaDevDubSupport.JSON.readTree(result.stdout());
        } catch (RuntimeException malformed) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("PROBE_UNREADABLE");
        }
        double duration = number(root.path("format").path("duration"));
        int width = 0, height = 0, channels = 0, rate = 0;
        boolean video = false, audio = false;
        String videoCodec = "";
        String pixelFormat = "";
        String colorSpace = "";
        String colorPrimaries = "";
        String colorTransfer = "";
        String colorRange = "";
        RationalTime audioDuration = null;
        MediaTimebase videoClock = null;
        for (JsonNode stream : root.path("streams")) {
            String type = stream.path("codec_type").asString("");
            if (type.equals("video") && !video) {
                video = true;
                videoCodec = stream.path("codec_name").asString("");
                videoClock = streamClock(stream);
                width = stream.path("width").asInt(0);
                height = stream.path("height").asInt(0);
                pixelFormat = stream.path("pix_fmt").asString("");
                colorSpace = stream.path("color_space").asString("");
                colorPrimaries = stream.path("color_primaries").asString("");
                colorTransfer = stream.path("color_transfer").asString("");
                colorRange = stream.path("color_range").asString("");
                double streamDuration = number(stream.path("duration"));
                if (streamDuration > 0) duration = streamDuration;
            } else if (type.equals("audio") && !audio) {
                audio = true;
                channels = stream.path("channels").asInt(0);
                rate = (int) number(stream.path("sample_rate"));
                double streamDuration = number(stream.path("duration"));
                if (streamDuration > 0 && !video) duration = streamDuration;
                audioDuration = exactAudioDuration(stream);
            }
        }
        return new Probe(duration, width, height, channels, rate, video, audio, audioDuration, videoCodec,
                videoClock, pixelFormat, colorSpace, colorPrimaries, colorTransfer, colorRange);
    }

    private static RationalTime exactAudioDuration(JsonNode stream) {
        JsonNode durationTicks = stream.path("duration_ts");
        MediaTimebase clock = streamClock(stream);
        if (!durationTicks.isIntegralNumber() || durationTicks.asLong() <= 0 || clock == null) return null;
        return new RationalTime(durationTicks.asLong(), clock.numerator(), clock.denominator(), Clock.SOURCE_PRESENTATION);
    }

    private static MediaTimebase streamClock(JsonNode stream) {
        String[] timebase = stream.path("time_base").asString("").split("/", -1);
        if (timebase.length != 2) return null;
        try {
            return new MediaTimebase(Long.parseLong(timebase[1]), Long.parseLong(timebase[0]));
        } catch (IllegalArgumentException unavailable) {
            return null;
        }
    }

    private static double number(JsonNode node) {
        if (node.isNumber()) return node.asDouble();
        try {
            return Double.parseDouble(node.asString(""));
        } catch (NumberFormatException none) {
            return 0;
        }
    }

    private void validateSources(Planned planned, List<Resolved> sources, Map<String, Probe> probes, Spec spec,
                                 Map<String, Path> files, boolean requireCanonicalColorProfile) {
        for (Resolved source : sources) {
            Probe probe = probes.get(source.artifact().artifactId() + "@" + source.artifact().versionId());
            Clip clip = source.clip();
            switch (source.kind()) {
                case VIDEO -> {
                    if (!probe.hasVideo()) throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                            "SOURCE_NOT_VIDEO", "the source has no video stream");
                    trimRange(clip, probe);
                    if (requireCanonicalColorProfile) requireSupportedSdrColor(clip, probe);
                }
                case AUDIO -> {
                    if (!probe.hasAudio()) throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                            "SOURCE_NOT_AUDIO", "the source has no audio stream");
                    if (probe.channels() < 1 || probe.channels() > 2) {
                        throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                                "RENDER_UNSUPPORTED_AUDIO_LAYOUT",
                                "audio sources must be mono or stereo (" + probe.channels() + " channels); no down-mix is applied");
                    }
                    trimRange(clip, probe);
                }
                case OVERLAY -> {
                    if (planned.creditSlate() != null
                            && planned.creditSlate().clip().clipId().equals(clip.clipId())) {
                        if (probe.width() != spec.width() || probe.height() != spec.height()) {
                            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                                    "CREDIT_SLATE_NOT_FULL_FRAME",
                                    "the CREDIT source must exactly match the full output frame dimensions");
                        }
                        requireOpaqueFullFrameCredit(files.get(ref(source)), clip, probe);
                        if (requireCanonicalColorProfile) requireSrgbGraphic(files.get(ref(source)), clip);
                    } else {
                        int i = overlayIndex(spec, clip.clipId());
                        var placement = spec.overlays().get(i);
                        if (requireCanonicalColorProfile && !"png".equals(probe.videoCodec())) {
                            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                                    "OVERLAY_SOURCE_NOT_PNG", "canonical positioned graphics must decode from PNG source versions");
                        }
                        if (requireCanonicalColorProfile) requireSrgbGraphic(files.get(ref(source)), clip);
                        if (probe.width() < 1 || probe.height() < 1) {
                            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"), "SOURCE_NOT_DECODABLE",
                                    "the overlay image could not be decoded");
                        }
                        if (placement.x() + probe.width() > spec.width() || placement.y() + probe.height() > spec.height()) {
                            throw MediaDevCompositePlan.bad("composition.overlays[" + i + "]", "OVERLAY_OUT_OF_FRAME",
                                    "the " + probe.width() + "x" + probe.height() + " graphic at (" + placement.x() + ","
                                            + placement.y() + ") does not fit the " + spec.width() + "x" + spec.height() + " frame");
                        }
                    }
                }
                case CAPTION -> { }
            }
        }
    }

    private static void requireSupportedSdrColor(Clip clip, Probe probe) {
        if (!supportsCanonicalSdrColor(probe.pixelFormat(), probe.colorSpace(), probe.colorPrimaries(),
                probe.colorTransfer(), probe.colorRange())) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                    "SOURCE_COLOR_PROFILE_UNSUPPORTED",
                    "canonical profiles require recognized SDR source matrix, primaries, transfer and range; unknown and HDR inputs are refused");
        }
    }

    static boolean supportsCanonicalSdrColor(String pixelFormat, String colorSpace, String colorPrimaries,
                                             String colorTransfer, String colorRange) {
        return pixelFormat != null && !pixelFormat.isBlank()
                && Set.of("bt709", "bt470bg", "smpte170m", "smpte240m").contains(colorSpace)
                && Set.of("bt709", "bt470m", "bt470bg", "smpte170m", "smpte240m").contains(colorPrimaries)
                && Set.of("bt709", "smpte170m", "bt470m", "bt470bg", "gamma22", "gamma28",
                        "smpte240m", "iec61966-2-1").contains(colorTransfer)
                && Set.of("tv", "pc").contains(colorRange);
    }

    private static void requireSrgbGraphic(Path file, Clip clip) {
        final BufferedImage image;
        try {
            image = ImageIO.read(file.toFile());
        } catch (IOException | RuntimeException unreadable) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                    "OVERLAY_SOURCE_NOT_SRGB", "canonical PNG graphics must have a readable sRGB color profile");
        }
        if (image == null || !image.getColorModel().getColorSpace().isCS_sRGB()) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                    "OVERLAY_SOURCE_NOT_SRGB", "canonical PNG graphics must use sRGB source values");
        }
    }

    static long effectiveStagingBudgetBytes(long hostBudget, Map<String, ?> profileConfiguration) {
        if (hostBudget < 1) throw new IllegalArgumentException("host staging budget must be positive");
        Long profileLimit = profileBudgetValue(profileConfiguration, "maxStagingBytes");
        return profileLimit == null ? hostBudget : Math.min(hostBudget, profileLimit);
    }

    static long effectiveMinimumFreeSpaceReserveBytes(long hostReserve, Map<String, ?> profileConfiguration) {
        if (hostReserve < 0) throw new IllegalArgumentException("host free-space reserve must not be negative");
        Long profileReserve = profileBudgetValue(profileConfiguration, "minimumFreeSpaceBytes");
        return profileReserve == null ? hostReserve : Math.max(hostReserve, profileReserve);
    }

    private static Long profileBudgetValue(Map<String, ?> profileConfiguration, String field) {
        Object rawBudget = profileConfiguration == null ? null : profileConfiguration.get("resourceBudget");
        if (!(rawBudget instanceof Map<?, ?> resourceBudget)) return null;
        Object rawValue = resourceBudget.get(field);
        if (rawValue == null) return null;
        if (!(rawValue instanceof Number value) || value.longValue() < 1) {
            throw new IllegalArgumentException("profile resourceBudget." + field + " must be a positive integer");
        }
        return value.longValue();
    }

    private static long stagedSourceBytes(List<Resolved> sources) {
        Set<String> stagedRefs = new LinkedHashSet<>();
        long bytes = 0;
        for (Resolved source : sources) {
            if (source.kind() == TrackKind.CAPTION || !stagedRefs.add(ref(source))) continue;
            bytes = Math.addExact(bytes, source.artifact().sizeBytes());
        }
        return bytes;
    }

    private static long captionSourceBytes(List<Resolved> sources) {
        long bytes = 0;
        for (Resolved source : sources) {
            if (source.kind() == TrackKind.CAPTION) bytes = Math.addExact(bytes, source.artifact().sizeBytes());
        }
        return bytes;
    }

    static long captionCompanionScratchBytes(long maximumOutputBytes, long captionSourceBytes, boolean required) {
        if (!required) return 0;
        long sidecarBound = Math.min(maximumOutputBytes, Math.addExact(captionSourceBytes, 1L << 20));
        long readbackBound = Math.min(maximumOutputBytes, Math.addExact(sidecarBound, 1L << 20));
        return Math.addExact(sidecarBound, readbackBound);
    }

    static long audioStagingBytes(long stagedSourceBytes, long audioFileBytes, long companionScratchBytes,
                                  boolean limiterOutputRequired) {
        long audioFiles = limiterOutputRequired ? Math.multiplyExact(audioFileBytes, 2L) : audioFileBytes;
        return Math.addExact(Math.addExact(stagedSourceBytes, companionScratchBytes), audioFiles);
    }

    private static void requireOpaqueFullFrameCredit(Path file, Clip clip, Probe probe) {
        if (!"png".equals(probe.videoCodec())) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                    "CREDIT_SLATE_NOT_DECODABLE", "the exact CREDIT image source must decode as a static PNG");
        }
        final BufferedImage image;
        try {
            image = ImageIO.read(file.toFile());
        } catch (IOException | RuntimeException unreadable) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                    "CREDIT_SLATE_NOT_DECODABLE", "the exact CREDIT image source is not decodable");
        }
        if (image == null) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                    "CREDIT_SLATE_NOT_DECODABLE", "the exact CREDIT image source is not decodable");
        }
        if (image.getColorModel().hasAlpha()) {
            int width = image.getWidth();
            int height = image.getHeight();
            int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
            for (int pixel : pixels) {
                if ((pixel >>> 24) != 0xff) {
                    throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                            "CREDIT_SLATE_NOT_OPAQUE", "the CREDIT image must be fully opaque");
                }
            }
        }
    }

    private static void trimRange(Clip clip, Probe probe) {
        double out = MediaDevCompositePlan.doubleSeconds(clip.sourceOut());
        if (out > probe.durationSeconds() + 0.0005) {
            throw new SpeechRefusedException(422, "TRIM_OUT_OF_RANGE",
                    "sourceOut is after the end of the source (" + probe.durationSeconds() + " s)",
                    Map.of("path", MediaDevCompositePlan.path(clip, "sourceOut"),
                            "sourceDurationSeconds", probe.durationSeconds()));
        }
    }

    private static int overlayIndex(Spec spec, String clipId) {
        for (int i = 0; i < spec.overlays().size(); i++) if (spec.overlays().get(i).clipId().equals(clipId)) return i;
        throw new IllegalStateException("overlay placement missing");
    }

    // ---------------------------------------------------------------- captions

    /** Cues mapped onto the story clock (whole milliseconds), in clip order. */
    private List<MediaDevWebVtt.Cue> captions(String tenantId, String principalId, Planned planned, List<Resolved> sources,
                                              Spec spec) {
        return captions(tenantId, principalId, planned, sources, spec, false);
    }

    private List<MediaDevWebVtt.Cue> captions(String tenantId, String principalId, Planned planned, List<Resolved> sources,
                                              Spec spec, boolean verifyExactSourceDigest) {
        List<MediaDevWebVtt.Cue> mapped = new ArrayList<>();
        for (Resolved source : sources) {
            if (source.kind() != TrackKind.CAPTION) continue;
            Clip clip = source.clip();
            long in = millis(clip.sourceIn(), clip, "sourceIn");
            long out = millis(clip.sourceOut(), clip, "sourceOut");
            long start = millis(clip.storyStart(), clip, "storyStart");
            if (spec.captions().burn() && (start % 10 != 0 || in % 10 != 0 || out % 10 != 0)) {
                throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "storyStart"),
                        "CAPTION_TIME_NOT_CENTISECOND_EXACT", "burned captions need centisecond-exact clip times");
            }
            byte[] bytes = support.read(tenantId, principalId, source.artifact());
            if (verifyExactSourceDigest
                    && !HexFormat.of().formatHex(digest().digest(bytes)).equals(source.artifact().sha256())) {
                throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("CAPTION_SOURCE_DIGEST_MISMATCH");
            }
            List<MediaDevWebVtt.Cue> cues;
            try {
                cues = MediaDevWebVtt.parse(bytes);
            } catch (MediaDevWebVtt.WebVttException refused) {
                throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"), refused.code(), refused.getMessage());
            }
            for (MediaDevWebVtt.Cue cue : cues) {
                long from = Math.max(cue.startMillis(), in);
                long to = Math.min(cue.endMillis(), out);
                if (to <= from) continue;
                long shift = start - in;
                if (spec.captions().burn() && ((from + shift) % 10 != 0 || (to + shift) % 10 != 0)) {
                    throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"),
                            "CAPTION_TIME_NOT_CENTISECOND_EXACT", "a burned cue does not fall on a centisecond");
                }
                mapped.add(new MediaDevWebVtt.Cue(from + shift, to + shift, cue.text()));
            }
        }
        return mapped;
    }

    private static long millis(com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime time, Clip clip,
                               String field) {
        var fraction = MediaDevCompositePlan.fraction(time);
        var division = fraction[0].multiply(java.math.BigInteger.valueOf(1000)).divideAndRemainder(fraction[1]);
        if (division[1].signum() != 0) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, field), "CAPTION_TIME_NOT_MS_EXACT",
                    "caption clip times must be whole milliseconds");
        }
        return division[0].longValueExact();
    }

    // ---------------------------------------------------------------- command construction

    /** The summed AUDIO tracks as float PCM (the file the encoder reads) and what the peak policy measured on it. */
    private static String canonicalVideoTrim(Clip clip, MediaTimebase clock) {
        if (clock == null) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "source"), "SOURCE_VIDEO_CLOCK_UNAVAILABLE",
                    "the canonical renderer requires a measured video presentation timebase");
        }
        long start = MediaDevCompositePlan.firstSourceTickAtOrAfter(clip.sourceIn(), clock,
                MediaDevCompositePlan.path(clip, "sourceIn"));
        long end = MediaDevCompositePlan.firstSourceTickAtOrAfter(clip.sourceOut(), clock,
                MediaDevCompositePlan.path(clip, "sourceOut"));
        if (start >= end) {
            throw MediaDevCompositePlan.bad(MediaDevCompositePlan.path(clip, "sourceOut"), "EMPTY_SOURCE_PTS_INTERVAL",
                    "the source interval includes no ticks in the measured video clock");
        }
        return "trim=start_pts=" + start + ":end_pts=" + end;
    }

    private record AudioMix(Path file, double preTruePeakDbtp, double postTruePeakDbtp, double maxGainReductionDb,
                            long limitedFrames, boolean limiterApplied, double internalCeilingDbtp) { }

    private record Built(List<String> command, String filterGraphSha256, boolean audio, int audioBitRateBps,
                         boolean canonicalFinalPlayableProfile, boolean subtitles, boolean burned, String preset,
                         int audioClipCount, AudioMix audioMix) { }

    private Built build(Request request, Planned planned, List<Resolved> sources, Map<String, Path> files,
                        Map<String, Probe> probes, List<MediaDevWebVtt.Cue> cues, Path work, AudioMix mix,
                        boolean canonicalFinalPlayableProfile, String outputIdentity)
            throws IOException {
        Spec spec = request.spec();
        int fps = spec.fps();
        int w = spec.width(), h = spec.height();
        Map<String, Resolved> byClip = new LinkedHashMap<>();
        for (Resolved source : sources) byClip.put(source.clip().clipId(), source);
        List<String> inputs = new ArrayList<>();
        List<String> graph = new ArrayList<>();
        int input = 0;
        List<String> videoLabels = new ArrayList<>();
        int segmentIndex = 0;
        for (var segment : planned.video()) {
            String label = "[v" + segmentIndex++ + "]";
            if (segment.black()) {
                String blackColorTags = canonicalFinalPlayableProfile
                        ? ",setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=limited" : "";
                graph.add("color=c=black:s=" + w + "x" + h + ":r=" + fps + ":d=" + seconds(segment.frames() + 1, fps)
                        + ",format=yuv420p" + blackColorTags + ",setsar=1,trim=end_frame=" + segment.frames()
                        + ",setpts=PTS-STARTPTS" + label);
            } else {
                Clip clip = segment.clip();
                Resolved source = byClip.get(clip.clipId());
                inputs.addAll(List.of("-i", files.get(ref(source)).toString()));
                String colorConversion = canonicalFinalPlayableProfile ? "colorspace=all=bt709:range=tv," : "";
                String trim = canonicalFinalPlayableProfile
                        ? canonicalVideoTrim(clip, probes.get(ref(source)).videoClock())
                        : "trim=start=" + MediaDevCompositePlan.decimalSeconds(clip.sourceIn())
                                + ":end=" + MediaDevCompositePlan.decimalSeconds(clip.sourceOut());
                graph.add("[" + input++ + ":v]" + trim + ",setpts=PTS-STARTPTS," + colorConversion + "fps=" + fps
                        + ":round=near:eof_action=round,scale=" + w + ":" + h
                        + ":force_original_aspect_ratio=decrease:force_divisible_by=2,pad=" + w + ":"
                        + h + ":(ow-iw)/2:(oh-ih)/2:black,setsar=1,format=yuv420p,tpad=stop_mode=clone:stop=2,trim=end_frame="
                        + segment.frames() + ",setpts=PTS-STARTPTS" + label);
            }
            videoLabels.add(label);
        }
        graph.add(String.join("", videoLabels) + "concat=n=" + videoLabels.size() + ":v=1:a=0[vcat]");
        String current = "[vcat]";
        if (!spec.color().neutral()) {
            graph.add(current + "eq=brightness=" + num(spec.color().brightness()) + ":contrast="
                    + num(spec.color().contrast()) + ":saturation=" + num(spec.color().saturation()) + "[vgrade]");
            current = "[vgrade]";
        }
        double totalSeconds = (double) planned.totalFrames() / fps;
        String totalDecimal = seconds(planned.totalFrames(), fps);
        int overlayIndex = 0;
        for (Timed overlay : planned.overlays()) {
            Resolved source = byClip.get(overlay.clip().clipId());
            var placement = spec.overlays().get(overlayIndex(spec, overlay.clip().clipId()));
            inputs.addAll(List.of("-loop", "1", "-framerate", Integer.toString(fps), "-t", totalDecimal, "-i",
                    files.get(ref(source)).toString()));
            String graphic = "[g" + overlayIndex + "]";
            String next = "[o" + overlayIndex + "]";
            String graphicColor = canonicalFinalPlayableProfile
                    ? "zscale=matrixin=gbr:primariesin=709:transferin=iec61966-2-1:rangein=full:"
                            + "matrix=709:primaries=709:transfer=709:range=limited,format=yuva420p,colorchannelmixer=aa="
                    : "format=rgba,colorchannelmixer=aa=";
            graph.add("[" + input++ + ":v]" + graphicColor + num(placement.opacity()) + graphic);
            graph.add(current + graphic + "overlay=x=" + placement.x() + ":y=" + placement.y() + ":enable='gte(t,"
                    + halfFrame(overlay.startFrame(), fps) + ")*lt(t," + halfFrame(overlay.endFrame(), fps)
                    + ")':eof_action=pass" + next);
            current = next;
            overlayIndex++;
        }
        boolean burned = spec.captions().burn() && !cues.isEmpty();
        if (burned) {
            Path ass = work.resolve("burn.ass");
            Files.writeString(ass, ass(cues, w, h), StandardCharsets.UTF_8);
            graph.add(current + "ass=filename=" + ass + "[vburn]");
            current = "[vburn]";
        }
        if (planned.creditSlate() != null) {
            Timed credit = planned.creditSlate();
            Resolved source = byClip.get(credit.clip().clipId());
            inputs.addAll(List.of("-loop", "1", "-framerate", Integer.toString(fps), "-t", totalDecimal, "-i",
                    files.get(ref(source)).toString()));
            String fullFrame = "[credit-full-frame]";
            String next = "[vcredit]";
            // The canonical CREDIT source is already checked as exact-size and opaque. It replaces the entire
            // frame window; it does not consume a caller-supplied OVERLAY placement or opacity.
            String creditColor = canonicalFinalPlayableProfile
                    ? "zscale=matrixin=gbr:primariesin=709:transferin=iec61966-2-1:rangein=full:"
                            + "matrix=709:primaries=709:transfer=709:range=limited,format=yuv420p"
                    : "format=rgb24";
            graph.add("[" + input++ + ":v]" + creditColor + fullFrame);
            graph.add(current + fullFrame + "overlay=x=0:y=0:format=auto:enable='gte(t,"
                    + halfFrame(credit.startFrame(), fps) + ")*lt(t," + halfFrame(credit.endFrame(), fps)
                    + ")':eof_action=pass" + next);
            current = next;
        }
        String outputColor = canonicalFinalPlayableProfile
                ? "format=yuv420p,setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=limited"
                : "null";
        graph.add(current + outputColor + "[vfinal]");
        // ---- audio: the peak-guarded float mix of the AUDIO tracks, read as one raw input (see mixAudio) ----
        boolean audio = !planned.audio().isEmpty();
        int audioInput = -1;
        if (audio) {
            inputs.addAll(List.of("-f", "f32le", "-ar", Integer.toString(MediaDevCompositePlan.AUDIO_RATE), "-ac", "2", "-i",
                    mix.file().toString()));
            audioInput = input++;
        }
        boolean subtitles = spec.captions().mux() && !cues.isEmpty();
        int subtitleInput = -1;
        if (subtitles) {
            Path srt = work.resolve("mux.srt");
            Files.writeString(srt, srt(cues), StandardCharsets.UTF_8);
            inputs.addAll(List.of("-i", srt.toString()));
            subtitleInput = input++;
        }
        String script = String.join(";\n", graph);
        Path scriptFile = work.resolve("graph.txt");
        Files.writeString(scriptFile, script, StandardCharsets.UTF_8);
        List<String> command = new ArrayList<>(List.of(config.ffmpeg().toString(), "-nostdin", "-hide_banner",
                "-loglevel", "error", "-y", "-filter_complex_threads", "1"));
        command.addAll(inputs);
        command.addAll(List.of("-filter_complex_script", scriptFile.toString(), "-map", "[vfinal]"));
        if (audio) command.addAll(List.of("-map", audioInput + ":a"));
        if (subtitles) command.addAll(List.of("-map", subtitleInput + ":0"));
        command.addAll(List.of("-c:v", "libx264", "-preset", config.preset(), "-crf", "18", "-pix_fmt", "yuv420p",
                "-r", Integer.toString(fps), "-fps_mode", "cfr", "-frames:v", Long.toString(planned.totalFrames()),
                "-threads", "2"));
        if (canonicalFinalPlayableProfile) {
            command.addAll(List.of("-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709",
                    "-color_range", "tv", "-x264-params",
                    "colorprim=bt709:transfer=bt709:colormatrix=bt709"));
        }
        int audioBitRateBps = audio ? (canonicalFinalPlayableProfile
                ? CANONICAL_AAC_BITRATE_BPS : GENERIC_AAC_BITRATE_BPS) : 0;
        if (audio) command.addAll(List.of("-c:a", "aac", "-b:a", (audioBitRateBps / 1000) + "k",
                "-ar", "48000", "-ac", "2"));
        if (subtitles) command.addAll(List.of("-c:s", "mov_text", "-metadata:s:s:0", "language=und"));
        String renderComment = "media.dev.composite-render request=" + request.requestId();
        if (outputIdentity != null && !outputIdentity.isBlank()) renderComment += " attempt=" + outputIdentity;
        String movFlags = outputIdentity == null || outputIdentity.isBlank()
                ? "+faststart" : "+faststart+use_metadata_tags";
        command.addAll(List.of("-movflags", movFlags, "-fflags", "+bitexact",
                "-flags:v", "+bitexact", "-flags:a", "+bitexact", "-metadata", "comment=" + renderComment,
                "-fs", Long.toString(request.maxOutputBytes()), work.resolve("out.mp4").toString()));
        Objects.requireNonNull(totalSeconds);
        return new Built(List.copyOf(command), MediaDevProjectRenderRuntime.sha256Hex(script), audio,
                audioBitRateBps, canonicalFinalPlayableProfile, subtitles, burned, config.preset(),
                planned.audio().size(), audio ? mix : null);
    }

    // ---------------------------------------------------------------- audio peak policy

    /**
     * Sums the AUDIO tracks to float PCM (the same clip chain as before: trim, layout, 48 kHz, gain, placement, amix), measures
     * the true peak with the J-17 meter and applies the peak policy. LIMIT caps the sum with the master peak guard; REFUSE
     * refuses it with 422 COMPOSITE_AUDIO_CLIPS. Returns null when there are no AUDIO clips.
     */
    private AudioMix mixAudio(Request request, Planned planned, List<Resolved> sources, Map<String, Path> files,
                              Map<String, Probe> probes, Path work, BoundedProcessRunner.CancellationToken cancellation,
                              Runnable beforeEncoderDispatch, long stagedSourceBytes, long companionScratchBytes,
                              long stagingLimitBytes, long minimumFreeSpaceReserveBytes) throws IOException {
        if (planned.audio().isEmpty()) return null;
        Spec spec = request.spec();
        Map<String, Resolved> byClip = new LinkedHashMap<>();
        for (Resolved source : sources) byClip.put(source.clip().clipId(), source);
        Path raw = work.resolve("audio-mix.f32");
        long expectedFrames = audioTimelineSamples(planned.totalFrames(), spec.fps());
        long expectedBytes = Math.multiplyExact(expectedFrames, 8L);
        long bound = Math.addExact(expectedBytes, 1L << 20);
        run(audioMixCommand(planned, spec, byClip, files, probes, work, raw), work, raw, bound, cancellation,
                beforeEncoderDispatch);
        cancelled(cancellation);
        if (Files.size(raw) != expectedBytes) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("AUDIO_MIX_LENGTH_MISMATCH");
        }
        double ceiling = spec.truePeakCeilingDbtp();
        double pre = MediaDevMasterDsp.truePeakDbtp(raw, expectedFrames, () -> cancelled(cancellation));
        if (spec.audioPeakPolicy() == MediaDevCompositePlan.AudioPeakPolicy.REFUSE && pre > ceiling) {
            throw new SpeechRefusedException(422, "COMPOSITE_AUDIO_CLIPS",
                    "the summed AUDIO clips reach " + finiteDb(pre) + " dBTP, above the " + ceiling + " dBTP ceiling; "
                            + "lower the clip gains or use audioPeakPolicy LIMIT",
                    Map.of("path", "composition.audio", "measuredTruePeakDbtp", finiteDb(pre),
                            "truePeakCeilingDbtp", ceiling));
        }
        if (pre <= ceiling) {
            return new AudioMix(raw, finiteDb(pre), finiteDb(pre), 0.0, 0, false, ceiling);
        }
        long additionalStaging = audioStagingBytes(stagedSourceBytes, expectedBytes, companionScratchBytes, true);
        if (additionalStaging > stagingLimitBytes) {
            throw MediaDevCompositePlan.bad("limits.staging", "STAGING_BUDGET_EXCEEDED",
                    "the measured peak requires a limiter output that exceeds the configured staging budget"
                            + " (" + additionalStaging + " bytes required, " + stagingLimitBytes
                            + " allowed); encoder dispatch has not occurred");
        }
        long futureDiskNeed = Math.addExact(Math.addExact(expectedBytes, request.maxOutputBytes()),
                Math.addExact(companionScratchBytes, minimumFreeSpaceReserveBytes));
        long availableForLimiter = freeSpace.getAsLong();
        if (availableForLimiter < futureDiskNeed) {
            throw MediaDevCompositePlan.bad("limits.space", "RENDER_SPACE_BUDGET",
                    "not enough free space for limiter scratch, output and reserve (" + futureDiskNeed
                            + " bytes needed, " + availableForLimiter + " available); encoder dispatch has not occurred");
        }
        Path limited = work.resolve("audio-mix-limited.f32");
        MediaDevMasterDsp.FilePeakGuarded guarded = MediaDevMasterDsp.truePeakGuard(
                raw, limited, expectedFrames, pre, ceiling, ENCODE_OVERSHOOT_MARGIN_DB,
                () -> cancelled(cancellation));
        if (!guarded.honoured()) {
            throw new SpeechRefusedException(422, "AUDIO_PEAK_CEILING_UNREACHABLE",
                    "the summed AUDIO clips could not be limited under the " + ceiling + " dBTP ceiling",
                    Map.of("path", "composition.audio", "measuredTruePeakDbtp", finiteDb(pre),
                            "truePeakCeilingDbtp", ceiling));
        }
        return new AudioMix(guarded.outputFile(), finiteDb(guarded.preTruePeakDbtp()), finiteDb(guarded.postTruePeakDbtp()),
                guarded.maxGainReductionDb(), guarded.limitedFrames(), guarded.maxGainReductionDb() > 0.0,
                guarded.internalCeilingDbtp());
    }

    private List<String> audioMixCommand(Planned planned, Spec spec, Map<String, Resolved> byClip, Map<String, Path> files,
                                         Map<String, Probe> probes, Path work, Path output) throws IOException {
        List<String> inputs = new ArrayList<>();
        List<String> graph = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        int input = 0;
        for (Clip clip : planned.audio()) {
            Resolved source = byClip.get(clip.clipId());
            Probe probe = probes.get(ref(source));
            inputs.addAll(List.of("-i", files.get(ref(source)).toString()));
            double gain = 0.0;
            for (var entry : spec.gains()) if (entry.clipId().equals(clip.clipId())) gain = entry.gainDb();
            String start = MediaDevCompositePlan.samples(clip.storyStart(), "").toString();
            String label = "[a" + labels.size() + "]";
            graph.add("[" + input++ + ":a]atrim=start=" + MediaDevCompositePlan.decimalSeconds(clip.sourceIn()) + ":end="
                    + MediaDevCompositePlan.decimalSeconds(clip.sourceOut()) + ",asetpts=PTS-STARTPTS,"
                    + (probe.channels() == 1 ? "pan=stereo|c0=c0|c1=c0" : "aformat=channel_layouts=stereo")
                    + ",aresample=" + MediaDevCompositePlan.AUDIO_RATE + ",aformat=sample_fmts=fltp,volume=" + num(gain)
                    + "dB,adelay=" + start + "S|" + start + "S" + label);
            labels.add(label);
        }
        graph.add(String.join("", labels) + "amix=inputs=" + labels.size() + ":normalize=0:duration=longest"
                + "," + audioTimelineLengthFilter(planned.totalFrames(), spec.fps()) + ",asetpts=PTS-STARTPTS[aout]");
        Path script = work.resolve("audio-graph.txt");
        Files.writeString(script, String.join(";\n", graph), StandardCharsets.UTF_8);
        List<String> command = new ArrayList<>(List.of(config.ffmpeg().toString(), "-nostdin", "-hide_banner",
                "-loglevel", "error", "-y", "-filter_complex_threads", "1"));
        command.addAll(inputs);
        command.addAll(List.of("-filter_complex_script", script.toString(), "-map", "[aout]", "-f", "f32le", "-ar",
                Integer.toString(MediaDevCompositePlan.AUDIO_RATE), "-ac", "2", output.toString()));
        return List.copyOf(command);
    }

    /** dBTP of a measurement, with silence floored at -120 dBTP so the lineage stays finite JSON. */
    private static double finiteDb(double value) {
        return Double.isInfinite(value) ? -120.0 : value;
    }

    private static String ref(Resolved source) {
        return source.artifact().artifactId() + "@" + source.artifact().versionId();
    }

    private static String num(double value) {
        return BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_EVEN).stripTrailingZeros().toPlainString();
    }

    static long audioTimelineSamples(long videoFrames, int fps) {
        return Math.multiplyExact(videoFrames, MediaDevCompositePlan.AUDIO_RATE) / fps;
    }

    static String audioTimelineLengthFilter(long videoFrames, int fps) {
        long samples = audioTimelineSamples(videoFrames, fps);
        return "apad=whole_len=" + samples + ",atrim=end_sample=" + samples;
    }

    private static String seconds(long frames, int fps) {
        return new BigDecimal(frames).divide(new BigDecimal(fps), 9, RoundingMode.HALF_EVEN).toPlainString();
    }

    /** The midpoint before a frame boundary: robust against rounding of frame timestamps in an enable expression. */
    private static String halfFrame(long frame, int fps) {
        return new BigDecimal(frame).subtract(new BigDecimal("0.5")).divide(new BigDecimal(fps), 9, RoundingMode.HALF_EVEN)
                .toPlainString();
    }

    private static String srt(List<MediaDevWebVtt.Cue> cues) {
        StringBuilder out = new StringBuilder();
        int index = 1;
        for (MediaDevWebVtt.Cue cue : cues) {
            out.append(index++).append('\n').append(stamp(cue.startMillis(), ',')).append(" --> ")
                    .append(stamp(cue.endMillis(), ',')).append('\n').append(cue.text()).append("\n\n");
        }
        return out.toString();
    }

    private static String ass(List<MediaDevWebVtt.Cue> cues, int width, int height) {
        int size = Math.max(14, height / 12);
        StringBuilder out = new StringBuilder("[Script Info]\nScriptType: v4.00+\nPlayResX: " + width + "\nPlayResY: " + height
                + "\nWrapStyle: 0\nScaledBorderAndShadow: yes\n\n[V4+ Styles]\n"
                + "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, "
                + "Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, "
                + "MarginR, MarginV, Encoding\nStyle: Default,DejaVu Sans," + size
                + ",&H00FFFFFF,&H00FFFFFF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2,0,2,20,20," + Math.max(8, height / 14)
                + ",1\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");
        for (MediaDevWebVtt.Cue cue : cues) {
            out.append("Dialogue: 0,").append(assStamp(cue.startMillis())).append(',').append(assStamp(cue.endMillis()))
                    .append(",Default,,0,0,0,,")
                    .append(cue.text().replace("{", "\\{").replace("}", "\\}").replace("\r", "").replace("\n", "\\N"))
                    .append('\n');
        }
        return out.toString();
    }

    private static String stamp(long millis, char separator) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d%c%03d", millis / 3_600_000, millis / 60_000 % 60,
                millis / 1000 % 60, separator, millis % 1000);
    }

    private static String assStamp(long millis) {
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", millis / 3_600_000, millis / 60_000 % 60,
                millis / 1000 % 60, millis % 1000 / 10);
    }

    // ---------------------------------------------------------------- execution and verification

    private void run(List<String> command, Path work, Path output, long maxOutputBytes,
                     BoundedProcessRunner.CancellationToken cancellation,
                     Runnable beforeEncoderDispatch) throws IOException {
        checkBeforeProcess(cancellation);
        beforeEncoderDispatch.run();
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(command, work, Map.of(), config.timeout(), 8192, 65_536,
                cancellation, output, maxOutputBytes, beforeEncoderDispatch instanceof EncoderDispatch dispatch
                        ? dispatch::start : ProcessBuilder::start);
        cancelled(cancellation);
        switch (result.end()) {
            case CANCELLED -> {
                throw renderCancelled();
            }
            case TIMED_OUT -> throw new MediaDevProjectRenderRuntime.RenderTimeoutException();
            case WATCHED_FILE_TOO_LARGE -> throw new SpeechRefusedException(422, "RENDER_OUTPUT_BUDGET_EXCEEDED",
                    "the encoded output exceeded the " + maxOutputBytes + " byte budget; the encoder was stopped and "
                            + "nothing was registered", Map.of("path", "limits.maxOutputBytes"));
            case STDOUT_OVERFLOW -> throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("STDOUT_OVERFLOW");
            case EXITED -> {
                if (result.exitCode() > 128 || result.exitCode() < 0) {
                    throw new MediaDevProjectRenderRuntime.RenderOutcomeUnknownException();
                }
                if (result.exitCode() != 0) {
                    throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("FFMPEG_EXIT_" + result.exitCode());
                }
            }
        }
        if (!Files.isRegularFile(output)) throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("NO_OUTPUT");
    }

    private Map<String, Object> verify(Path output, Spec spec, Planned planned, Built built,
                                       BoundedProcessRunner.CancellationToken cancellation,
                                       boolean requireIndependentDecode) throws IOException {
        checkBeforeProcess(cancellation);
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(config.ffprobe().toString(), "-v", "error",
                "-count_frames", "-show_entries",
                "stream=index,codec_type,codec_name,width,height,pix_fmt,r_frame_rate,nb_read_frames,duration,channels,"
                        + "sample_rate,bit_rate,color_space,color_primaries,color_transfer,color_range:"
                        + "format=duration,format_name", "-of", "json", output.toString()), output.getParent(),
                Map.of(), Duration.ofSeconds(60), 1 << 20, 1 << 16, cancellation, null, 0);
        cancelled(cancellation);
        if (!result.succeeded()) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("OUTPUT_NOT_PROBEABLE");
        }
        JsonNode root = MediaDevDubSupport.JSON.readTree(result.stdout());
        Map<String, JsonNode> streams = exactOutputStreams(root.path("streams"));
        JsonNode video = streams.get("video");
        JsonNode audio = streams.get("audio");
        JsonNode subtitle = streams.get("subtitle");
        long frames = planned.totalFrames();
        double expected = (double) frames / spec.fps();
        double formatDuration = number(root.path("format").path("duration"));
        long audioBitRateBps = 0;
        String formatName = root.path("format").path("format_name").asString("");
        boolean ok = formatName.contains("mp4") && video != null && "h264".equals(video.path("codec_name").asString(""))
                && "yuv420p".equals(video.path("pix_fmt").asString("")) && video.path("width").asInt(0) == spec.width()
                && video.path("height").asInt(0) == spec.height()
                && (spec.fps() + "/1").equals(video.path("r_frame_rate").asString(""))
                && Long.toString(frames).equals(video.path("nb_read_frames").asString(""))
                && (audio != null) == built.audio() && (subtitle != null) == built.subtitles()
                && Math.abs(formatDuration - expected) <= 0.05;
        if (ok && built.canonicalFinalPlayableProfile()) {
            ok = "bt709".equals(video.path("color_space").asString(""))
                    && "bt709".equals(video.path("color_primaries").asString(""))
                    && "bt709".equals(video.path("color_transfer").asString(""))
                    && "tv".equals(video.path("color_range").asString(""));
        }
        double audioDuration = 0;
        if (ok && built.audio()) {
            audioDuration = number(audio.path("duration"));
            audioBitRateBps = Math.round(number(audio.path("bit_rate")));
            ok = "aac".equals(audio.path("codec_name").asString("")) && audio.path("channels").asInt(0) == 2
                    && (int) number(audio.path("sample_rate")) == MediaDevCompositePlan.AUDIO_RATE
                    && (!built.canonicalFinalPlayableProfile()
                            || built.audioBitRateBps() == CANONICAL_AAC_BITRATE_BPS)
                    && Math.abs(audioDuration - expected) <= 0.05;
        }
        if (ok && built.subtitles()) ok = "mov_text".equals(subtitle.path("codec_name").asString(""));
        if (!ok) throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("OUTPUT_VERIFICATION_FAILED");
        if (requireIndependentDecode) verifyIndependentDecode(output, cancellation);
        Map<String, Object> measured = new LinkedHashMap<>();
        measured.put("profileProbePassed", true);
        measured.put("independentDecodePassed", requireIndependentDecode);
        measured.put("formatName", formatName);
        measured.put("videoCodec", "h264");
        measured.put("audioCodec", built.audio() ? "aac" : "none");
        if (built.canonicalFinalPlayableProfile()) {
            measured.put("videoColorSpace", video.path("color_space").asString(""));
            measured.put("videoColorPrimaries", video.path("color_primaries").asString(""));
            measured.put("videoColorTransfer", video.path("color_transfer").asString(""));
            measured.put("videoColorRange", video.path("color_range").asString(""));
        }
        if (built.audio() && built.canonicalFinalPlayableProfile()) {
            measured.put("audioEncoderTargetBitRateBps", built.audioBitRateBps());
            measured.put("audioBitRateTargetEvidence", "ffmpeg-command:-b:a");
            if (audioBitRateBps > 0) measured.put("audioStreamBitRateBps", audioBitRateBps);
        }
        measured.put("subtitleCodec", built.subtitles() ? "mov_text" : "none");
        measured.put("videoFrameCount", frames);
        measured.put("formatDurationSeconds", formatDuration);
        measured.put("audioDurationSeconds", audioDuration);
        measured.put("expectedDurationSeconds", expected);
        return measured;
    }

    static Map<String, JsonNode> exactOutputStreams(JsonNode streams) {
        Map<String, JsonNode> byType = new LinkedHashMap<>();
        for (JsonNode stream : streams) {
            String type = stream.path("codec_type").asString("");
            switch (type) {
                case "video", "audio", "subtitle" -> {
                    if (byType.putIfAbsent(type, stream) == null) continue;
                }
                default -> { }
            }
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("OUTPUT_VERIFICATION_FAILED");
        }
        return byType;
    }

    /** Performs a separate complete audio/video decode with errors promoted to a nonzero exit. */
    private void verifyIndependentDecode(Path output, BoundedProcessRunner.CancellationToken cancellation)
            throws IOException {
        checkBeforeProcess(cancellation);
        BoundedProcessRunner.Result decoded = BoundedProcessRunner.run(List.of(config.ffmpeg().toString(),
                        "-nostdin", "-hide_banner", "-loglevel", "error", "-xerror", "-i", output.toString(),
                        "-map", "0:v:0", "-map", "0:a:0?", "-f", "null", "-"), output.getParent(), Map.of(),
                config.timeout(), 1 << 16, 1 << 16, cancellation, null, 0);
        cancelled(cancellation);
        if (!decoded.succeeded()) {
            throw new MediaDevProjectRenderRuntime.RenderExecutionFailedException("OUTPUT_INDEPENDENT_DECODE_FAILED");
        }
    }

    private String ffmpegVersion() {
        String known = ffmpegVersion;
        if (known != null) return known;
        try {
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(config.ffmpeg().toString(), "-version"),
                    config.tempRoot(), Map.of(), Duration.ofSeconds(10), 4096, 4096, BoundedProcessRunner.CancellationToken.NEVER,
                    null, 0);
            String first = result.succeeded()
                    ? new String(result.stdout(), StandardCharsets.UTF_8).lines().findFirst().orElse("unknown")
                    : "unknown";
            ffmpegVersion = first.startsWith("ffmpeg version ")
                    ? (first.length() > 120 ? first.substring(0, 120) : first)
                    : "unknown";
        } catch (IOException unavailable) {
            ffmpegVersion = "unknown";
        }
        return ffmpegVersion;
    }

    // ---------------------------------------------------------------- registration and readback

    private Result register(MediaDevProjectRenderRuntime.RegistrationContext context,
                            String tenantId, String principalId, Request request, Revision revision,
                            TimelineSnapshot timeline, Planned planned, List<Resolved> sources, List<String> evidence,
                            Built built, Map<String, Object> measured, byte[] bytes, int cueCount) {
        Spec spec = request.spec();
        var sourceViews = sources.stream().map(source -> sourceView(source.clip(), source.kind(), source.artifact())).toList();
        List<Map<String, Object>> segments = new ArrayList<>();
        for (var segment : planned.video()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("kind", segment.black() ? "BLACK" : "VIDEO");
            if (!segment.black()) view.put("clipId", segment.clip().clipId());
            view.put("startFrame", segment.startFrame());
            view.put("frames", segment.frames());
            segments.add(view);
        }
        Map<String, Object> composition = new LinkedHashMap<>();
        composition.put("gapPolicy", spec.gap().name());
        composition.put("captionMode", spec.captions().name());
        composition.put("captionCueCount", cueCount);
        composition.put("color", Map.of("brightness", spec.color().brightness(), "contrast", spec.color().contrast(),
                "saturation", spec.color().saturation(), "filter", "eq"));
        composition.put("overlays", spec.overlays().stream().map(o -> Map.<String, Object>of("clipId", o.clipId(),
                "x", o.x(), "y", o.y(), "opacity", o.opacity())).toList());
        composition.put("audio", spec.gains().stream().map(g -> Map.<String, Object>of("clipId", g.clipId(),
                "gainDb", g.gainDb())).toList());
        Map<String, Object> audioPeak = new LinkedHashMap<>();
        audioPeak.put("policy", spec.audioPeakPolicy().name());
        audioPeak.put("truePeakCeilingDbtp", spec.truePeakCeilingDbtp());
        audioPeak.put("measurement", "ghatana-media.master-dsp true peak, 8x oversampled, on the float mix before encoding");
        if (built.audioMix() == null) {
            audioPeak.put("status", "NO_AUDIO_CLIPS");
        } else {
            AudioMix mix = built.audioMix();
            audioPeak.put("status", "MEASURED");
            audioPeak.put("preLimitTruePeakDbtp", mix.preTruePeakDbtp());
            audioPeak.put("postLimitTruePeakDbtp", mix.postTruePeakDbtp());
            audioPeak.put("maxGainReductionDb", mix.maxGainReductionDb());
            audioPeak.put("limitedFrames", mix.limitedFrames());
            audioPeak.put("limiterApplied", mix.limiterApplied());
            audioPeak.put("internalCeilingDbtp", mix.internalCeilingDbtp());
        }
        composition.put("audioPeak", audioPeak);
        Map<String, Object> encoding = new LinkedHashMap<>(measured);
        encoding.put("preset", built.preset());
        encoding.put("crf", 18);
        encoding.put("filterGraphSha256", built.filterGraphSha256());
        encoding.put("ffmpegVersion", ffmpegVersion());
        encoding.put("captionsBurned", built.burned());
        encoding.put("embeddedClipAudioUsed", false);
        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("renderSchema", SCHEMA);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("engine", ENGINE);
        lineage.put("projectId", request.projectId());
        lineage.put("revisionId", revision.revisionId());
        lineage.put("timelineId", timeline.timelineId());
        lineage.put("timelineSemanticVersionId", timeline.semanticVersionId());
        lineage.put("requestId", request.requestId());
        lineage.put("width", spec.width());
        lineage.put("height", spec.height());
        lineage.put("framesPerSecond", spec.fps());
        lineage.put("frameCount", planned.totalFrames());
        lineage.put("durationSeconds", seconds(planned.totalFrames(), spec.fps()));
        lineage.put("format", "mp4");
        lineage.put("sources", sourceViews);
        lineage.put("parent", sourceViews.getFirst());
        lineage.put("composition", composition);
        lineage.put("segments", segments);
        lineage.put("encoding", encoding);
        lineage.put("rightsDecision", String.join(";", evidence));
        if (!request.annotations().isEmpty()) lineage.put("annotations", request.annotations());
        lineage.put("note", "DEV_ONLY finished master rendered by FFmpeg from exact source versions; rights are the "
                + "sources' own attestations, not a quality, delivery or approval claim.");
        MediaDevDubSupport.Output output = support.register(context, MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE,
                tenantId, principalId, "INTERNAL", "composite.render",
                request.requestId(), bytes, "video/mp4", "mp4",
                "composite-" + MediaDevDubSupport.safeName(revision.revisionId()), "project-composite-render", lineage);
        return new Result(output.artifact(), lineage, output.replayed());
    }

    private static Map<String, Object> sourceView(Clip clip, TrackKind kind, MediaArtifact artifact) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("clipId", clip.clipId());
        view.put("trackId", clip.trackId());
        view.put("trackKind", kind.name());
        view.put("artifactId", artifact.artifactId());
        view.put("artifactVersionId", artifact.versionId());
        view.put("sha256", artifact.sha256());
        view.put("sourceInSeconds", MediaDevCompositePlan.decimalSeconds(clip.sourceIn()));
        view.put("sourceOutSeconds", MediaDevCompositePlan.decimalSeconds(clip.sourceOut()));
        view.put("storyStartSeconds", MediaDevCompositePlan.decimalSeconds(clip.storyStart()));
        view.put("storyDurationSeconds", MediaDevCompositePlan.decimalSeconds(clip.storyDuration()));
        return view;
    }

    private static boolean matchesLineage(
            Map<String, Object> lineage, Revision revision, TimelineSnapshot timeline, List<Map<String, Object>> sources) {
        return revision.projectId().equals(lineage.get("projectId"))
                && revision.revisionId().equals(lineage.get("revisionId"))
                && timeline.timelineId().equals(lineage.get("timelineId"))
                && timeline.semanticVersionId().equals(lineage.get("timelineSemanticVersionId"))
                && !sources.isEmpty() && sources.equals(lineage.get("sources"))
                && sources.getFirst().equals(lineage.get("parent"));
    }

    private Result replay(MediaDevProjectRenderRuntime.RegistrationContext context, String tenantId,
                          String principalId, String requestId, PreparedRender prepared, List<OutputRef> outputs) {
        for (OutputRef ref : outputs) {
            if (!"render".equals(ref.role())) continue;
            Result result = runtime.artifact(tenantId, principalId, ref.artifactId())
                    .filter(artifact -> MediaDevRequestLedger.matchesOutput(artifact, ref))
                    .filter(artifact -> SCHEMA.equals(artifact.metadata().get("renderSchema")))
                    .filter(artifact -> requestId.equals(artifact.metadata().get("requestId")))
                    .filter(artifact -> matchesLineage(artifact.metadata(), prepared.revision(), prepared.timeline(),
                            prepared.sources().stream()
                                    .map(source -> sourceView(source.clip(), source.kind(), source.artifact())).toList()))
                    .map(MediaDevCompositeRenderRuntime::view)
                    .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE));
            support.requireOutputWorkspace(context, result.artifact());
            return result;
        }
        throw MediaDevRequestLedger.outputUnavailable(LANE);
    }

    private static Result view(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        for (String key : LINEAGE_KEYS) {
            if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
        }
        return new Result(artifact, lineage, true);
    }

    /** Reopens an exact master with source provenance joined to its historical revision, without rendering or reading media bytes. */
    Optional<Result> reopen(String tenantId, String principalId, String artifactId) {
        return runtime.artifact(tenantId, principalId, artifactId)
                .filter(artifact -> SCHEMA.equals(artifact.metadata().get("renderSchema")))
                .filter(artifact -> verifiedStoredLineage(tenantId, principalId, artifact.metadata()))
                .map(MediaDevCompositeRenderRuntime::view);
    }

    private boolean verifiedStoredLineage(String tenantId, String principalId, Map<String, Object> lineage) {
        if (!(lineage.get("projectId") instanceof String projectId)
                || !(lineage.get("revisionId") instanceof String revisionId)
                || !(lineage.get("timelineId") instanceof String timelineId)) {
            return false;
        }
        try {
            Revision revision = projects.revision(tenantId, principalId, projectId, revisionId);
            var snapshot = revision.timelines().stream().filter(timeline -> timeline.timelineId().equals(timelineId)).findFirst();
            if (snapshot.isEmpty()) return false;
            TimelineSnapshot timeline = snapshot.orElseThrow();
            if (!timeline.semanticVersionId().equals(lineage.get("timelineSemanticVersionId"))) return false;
            Map<String, TrackKind> tracks = new LinkedHashMap<>();
            for (Track track : timeline.graph().tracks()) tracks.put(track.trackId(), track.kind());
            Map<SourceVersion, MediaArtifact> exact = new LinkedHashMap<>();
            List<Map<String, Object>> sources = new ArrayList<>();
            for (Clip clip : timeline.graph().clips()) {
                MediaArtifact source = exact.computeIfAbsent(clip.source(), key ->
                        support.exact(tenantId, principalId, key.artifactId(), key.artifactVersionId()));
                sources.add(sourceView(clip, tracks.get(clip.trackId()), source));
            }
            return matchesLineage(lineage, revision, timeline, sources);
        } catch (RuntimeException inaccessible) {
            return false;
        }
    }

    // ---------------------------------------------------------------- inspection

    /** What a stored source decodes to (immutable per exact version, so cached). */
    record Facts(double durationSeconds, boolean hasVideo, boolean hasAudio, int channels, RationalTime audioDuration) { }

    private final ConcurrentHashMap<String, Facts> factsCache = new ConcurrentHashMap<>();

    /**
     * Decodes the exact stored version with FFprobe (never trusting a declared duration) so a caller can state, before any
     * render, whether the source can serve a clip. Refuses with the same typed codes a render would.
     */
    Facts inspect(String tenantId, String principalId, MediaArtifact artifact) {
        String key = tenantId + "\u0000" + artifact.artifactId() + "@" + artifact.versionId();
        Facts known = factsCache.get(key);
        if (known != null) return known;
        if (artifact.sizeBytes() > config.maxSourceBytes()) {
            throw new SpeechRefusedException(422, "RENDER_LIMIT_EXCEEDED",
                    "the source exceeds the " + config.maxSourceBytes() + " byte ceiling", Map.of());
        }
        Path work = null;
        try {
            work = Files.createTempDirectory(config.tempRoot(), WORK_PREFIX + ProcessHandle.current().pid() + "-inspect-");
            Path file = work.resolve("source.bin");
            stage(tenantId, principalId, artifact, file);
            Probe probe = probe(file, new BoundedProcessRunner.CancellationSource());
            Facts facts = new Facts(probe.durationSeconds(), probe.hasVideo(), probe.hasAudio(), probe.channels(), probe.audioDuration());
            factsCache.put(key, facts);
            return facts;
        } catch (IOException failure) {
            throw new SpeechRefusedException(422, "SOURCE_NOT_DECODABLE", "the source could not be staged for inspection",
                    Map.of());
        } finally {
            deleteTree(work);
        }
    }

    // ---------------------------------------------------------------- housekeeping

    /**
     * Removes the work directories (and kills the FFmpeg processes) of launcher processes that no longer exist. A launcher
     * that was killed mid-render cannot clean up after itself; the next start does, before any request is served.
     */
    int sweepOrphans() {
        int swept = 0;
        try (var children = Files.list(config.tempRoot())) {
            for (Path dir : (Iterable<Path>) children::iterator) {
                Matcher matcher = WORK_DIR.matcher(dir.getFileName().toString());
                if (!matcher.matches() || !Files.isDirectory(dir)) continue;
                long pid = Long.parseLong(matcher.group(1));
                if (pid == ProcessHandle.current().pid() || ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                    continue;
                }
                String marker = dir.toString();
                ProcessHandle.allProcesses().filter(handle -> handle.info().commandLine()
                        .map(line -> line.contains(marker)).orElse(false)).forEach(ProcessHandle::destroyForcibly);
                deleteTree(dir);
                swept++;
            }
        } catch (IOException | RuntimeException failure) {
            // best effort: housekeeping must never stop the launcher from starting
        }
        return swept;
    }

    private static void deleteTree(Path directory) {
        if (directory == null) return;
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
            // already removed
        }
    }

    private static boolean deleteTreeAndConfirm(Path directory) {
        if (directory == null) return true;
        for (int attempt = 0; attempt < 8; attempt++) {
            deleteTree(directory);
            if (Files.notExists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return true;
            if (attempt == 7) break;
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return Files.notExists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    static boolean hasUnconfirmedCancellationCleanup(Throwable failure) {
        if (failure == null) return false;
        if (failure instanceof RenderCancellationCleanupUnconfirmedException) return true;
        if (hasUnconfirmedCancellationCleanup(failure.getCause())) return true;
        for (Throwable suppressed : failure.getSuppressed()) {
            if (hasUnconfirmedCancellationCleanup(suppressed)) return true;
        }
        return false;
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest = digest();
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                int count = input.read(buffer);
                if (count < 0) break;
                digest.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
