package com.ghatana.media.launcher;

import com.ghatana.media.production.AnimationSpecCompiler;
import com.ghatana.media.production.animation.AnimationRenderer;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner;
import com.ghatana.media.production.timeline.StoryboardPlanner;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaUploadRequestFingerprint;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * DEV_ONLY project-to-media-output workflow: reads one exact immutable project revision, resolves every
 * referenced source image at its exact artifact version, renders a deterministic storyboard animation with
 * the existing {@link AnimationRenderer}, and registers the decoded-output bytes as an immutable Media
 * artifact through the durable idempotent upload path with full source lineage.
 *
 * <p>The render is a pure function of (revision graph, exact source bytes, profile). A retry with the same
 * requestId after a crash therefore re-derives identical bytes and resumes the same durable upload session;
 * a reused requestId with a different payload is rejected by the upload idempotency fingerprint.
 * GIF output supports still images on VIDEO or OVERLAY tracks. MP4 output additionally supports bounded moving
 * MP4 video, WAV audio and WebVTT captions. Unsupported sources are refused without silently dropping tracks.
 */
public final class MediaDevProjectRenderRuntime {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MediaDevProjectRenderRuntime.class);
    public static final String RENDER_SCHEMA = "media.dev.project-render.v1";
    public static final String ENGINE = "production.animation.AnimationRenderer/gif";
    public static final String MP4_ENGINE = "production.rendering.FfmpegMultitrackRenderer/mp4";
    static final int MAX_SOURCE_BYTES = 8 * 1024 * 1024;
    static final int MAX_SOURCE_DIMENSION = 2_048;
    static final int MAX_CLIPS = 64;
    private static final Set<String> SUPPORTED_SOURCE_TYPES = Set.of("image/png", "image/gif", "image/jpeg");
    /** Lineage fields; store-added artifact metadata (classification, retention, ...) is not lineage. */
    private static final List<String> LINEAGE_KEYS = List.of("renderSchema", "scope", "engine", "projectId",
            "revisionId", "timelineId", "timelineSemanticVersionId", "requestId", "width", "height",
            "framesPerSecond", "frameCount", "sources", "format", "encoding", "audioMix",
            "storyboardPlanId", "storyboardPlanSemanticVersion", "storyboardSceneGraphs", "storyboardTimebase", "storyboardShots",
            "storyboardGapPolicy", "storyboardRenderDisposition");
    private static final Set<TrackKind> VISUAL_TRACKS = Set.of(TrackKind.VIDEO, TrackKind.OVERLAY);
    private static final java.util.regex.Pattern SEMANTIC_VERSION =
            java.util.regex.Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}$");

    /** Port onto the canonical artifact registration path; replaceable only for failure-injection tests. */
    @FunctionalInterface
    interface OutputRegistrar {
        /** Registration is only available with a server-resolved workspace target and actor. */
        Registered register(RegistrationContext context, UploadRequest request,
                            String idempotencyKey, byte[] bytes);

        /** Rechecks source authority at the registrant's exact immutable-output commit boundary. */
        default Registered register(RegistrationContext context, UploadRequest request,
                                    String idempotencyKey, byte[] bytes, Runnable beforeCommit) {
            Objects.requireNonNull(beforeCommit, "beforeCommit").run();
            return register(context, request, idempotencyKey, bytes);
        }

        default Registered register(RegistrationContext context, UploadRequest request, String idempotencyKey,
                                    byte[] bytes, MediaOperationDeadline deadline, Runnable beforeCommit) {
            throw new UnsupportedOperationException("Deadline-bound output registration is not supported");
        }

        default Registered register(RegistrationContext context, UploadRequest request, String idempotencyKey,
                                    byte[] bytes, MediaOperationDeadline deadline, Runnable beforeRegistration,
                                    Runnable beforeCommit) {
            throw new UnsupportedOperationException("Deadline-bound output registration is not supported");
        }
    }

    /** Resolver variant whose external checks receive the optimizer's remaining monotonic budget. */
    @FunctionalInterface
    interface DeadlineRegistrationAuthorityResolver extends Function<String, RegistrationAuthority> {
        RegistrationAuthority resolve(String operationScope, MediaOperationDeadline deadline);

        @Override
        default RegistrationAuthority apply(String operationScope) {
            return resolve(operationScope, null);
        }
    }

    /** Fresh, server-created authorization evidence for one producer operation against an immutable workspace. */
    record RegistrationAuthority(String tenantId, String principalId, String workspaceId, String operationScope,
                                 AuthorityKind kind, String membershipRevision, Long identityEpoch,
                                 Instant checkedAt, Instant membershipExpiresAt) {
        enum AuthorityKind { SHARED_MEMBERSHIP, LOCAL_DEV_OWNER }

        RegistrationAuthority {
            Objects.requireNonNull(kind, "kind");
            if (tenantId == null || tenantId.isBlank() || principalId == null || principalId.isBlank()
                    || workspaceId == null || workspaceId.isBlank() || operationScope == null || operationScope.isBlank()) {
                throw new IllegalArgumentException("registration authority identity, workspace and operation are required");
            }
            if (kind == AuthorityKind.SHARED_MEMBERSHIP
                    && (membershipRevision == null || membershipRevision.isBlank() || identityEpoch == null
                    || checkedAt == null || membershipExpiresAt == null || !membershipExpiresAt.isAfter(checkedAt))) {
                throw new IllegalArgumentException("current Shared membership evidence is incomplete");
            }
            if (kind == AuthorityKind.LOCAL_DEV_OWNER
                    && (membershipRevision != null || identityEpoch != null || checkedAt != null || membershipExpiresAt != null)) {
                throw new IllegalArgumentException("local DEV_ONLY authority cannot claim Shared membership evidence");
            }
        }
    }

    /** Marker for host-resolved workspace authorization failures that must retain their typed HTTP mapping. */
    static class WorkspaceRegistrationAuthorityException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        WorkspaceRegistrationAuthorityException(String message) { super(message); }
    }

    /**
     * Request-scoped correspondence between a verified actor, a fixed output workspace, a producer request identity,
     * and a resolver that rechecks current authority at each durable registration boundary.
     */
    record RegistrationContext(AuthenticatedPrincipal authenticatedPrincipal, String workspaceId,
                               String requestId,
                               Function<String, RegistrationAuthority> authorityResolver) {
        RegistrationContext {
            Objects.requireNonNull(authenticatedPrincipal, "authenticatedPrincipal");
            if (workspaceId == null || workspaceId.isBlank() || requestId == null || requestId.isBlank()) {
                throw new IllegalArgumentException("registration context workspace and request identity are required");
            }
            Objects.requireNonNull(authorityResolver, "authorityResolver");
        }

        String tenantId() { return authenticatedPrincipal.tenantId(); }
        String principalId() { return authenticatedPrincipal.principalId(); }

        RegistrationAuthority authorize(String operationScope) {
            RegistrationAuthority authority = Objects.requireNonNull(
                    authorityResolver.apply(operationScope), "registration authority");
            return validateAuthority(operationScope, authority);
        }

        RegistrationAuthority authorize(String operationScope, MediaOperationDeadline deadline) {
            Objects.requireNonNull(deadline, "deadline").requireRemainingNanos();
            if (!(authorityResolver instanceof DeadlineRegistrationAuthorityResolver resolver)) {
                if (deadline instanceof MediaDevQualityOptimizationRuntime.Run) {
                    throw new WorkspaceRegistrationAuthorityException(
                            "quality optimization requires a deadline-aware workspace authority resolver");
                }
                // Keep the pre-existing resolver contract for non-J19 deadline callers. J19 supplies its dedicated
                // Run type and fails closed rather than invoking an unbounded callback.
                return authorize(operationScope);
            }
            RegistrationAuthority authority = Objects.requireNonNull(
                    resolver.resolve(operationScope, deadline), "registration authority");
            deadline.requireRemainingNanos();
            return validateAuthority(operationScope, authority);
        }

        private RegistrationAuthority validateAuthority(String operationScope, RegistrationAuthority authority) {
            if (!tenantId().equals(authority.tenantId()) || !principalId().equals(authority.principalId())
                    || !workspaceId.equals(authority.workspaceId())
                    || !operationScope.equals(authority.operationScope())) {
                throw new SecurityException("registration authority does not match the fixed actor, workspace and operation");
            }
            return authority;
        }
    }

    /** Source-content observation seam for tests; production composition always delegates to MediaRuntime. */
    @FunctionalInterface
    interface SourceContentReader {
        Optional<?> read(String tenantId, String principalId, String artifactId,
                         com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion expectedVersion,
                         java.io.OutputStream target, long maxBytes) throws IOException;
    }

    /** Registered artifact, replay disposition, and exact owner/workspace upload receipt when supported. */
    record Registered(MediaArtifact artifact, boolean replayed,
                      java.util.Optional<com.ghatana.media.runtime.MediaRuntimeContracts.UploadReceipt> receipt) {
        Registered(MediaArtifact artifact, boolean replayed) { this(artifact, replayed, java.util.Optional.empty()); }
        Registered {
            Objects.requireNonNull(artifact, "artifact");
            receipt = receipt == null ? java.util.Optional.empty() : receipt;
        }
    }

    private record AuthorizedSource(MediaArtifact artifact, MediaRuntime.WorkspaceBoundSourceUse authority) {
        AuthorizedSource {
            Objects.requireNonNull(artifact, "artifact");
            Objects.requireNonNull(authority, "authority");
        }
    }

    /** Output container: deterministic GIF storyboard, or a verified H.264/AAC MP4 through FFmpeg. */
    public enum Format { GIF, MP4 }

    /** One explicit mapping row; no SceneGraph identity or timeline name is used to infer the clip. */
    public record ShotClipBinding(String sceneId, String shotId, String clipId, int layerOrder) {
        public ShotClipBinding {
            sceneId = boundedId(sceneId, "sceneId");
            shotId = boundedId(shotId, "shotId");
            clipId = boundedId(clipId, "clipId");
            if (layerOrder < 0) throw new IllegalArgumentException("layerOrder must be non-negative");
        }
    }

    /** Optional exact persisted ScenePlan binding for the existing DEV_ONLY GIF renderer. */
    public record StoryboardRenderBinding(String scenePlanId, String semanticVersion, String gapPolicy,
                                          List<ShotClipBinding> shotBindings) {
        public StoryboardRenderBinding {
            scenePlanId = boundedId(scenePlanId, "scenePlanId");
            if (semanticVersion == null || !SEMANTIC_VERSION.matcher(semanticVersion).matches()) {
                throw new IllegalArgumentException("semanticVersion must be a canonical 1-128 character version");
            }
            if (!"BLACK".equals(gapPolicy)) {
                throw new IllegalArgumentException("storyboard gapPolicy must explicitly be BLACK");
            }
            shotBindings = List.copyOf(Objects.requireNonNull(shotBindings, "shotBindings"));
            if (shotBindings.isEmpty()) throw new IllegalArgumentException("shotBindings must not be empty");
            if (shotBindings.stream().map(row -> List.of(row.sceneId(), row.shotId())).distinct().count()
                    != shotBindings.size()
                    || shotBindings.stream().map(ShotClipBinding::clipId).distinct().count() != shotBindings.size()
                    || shotBindings.stream().map(ShotClipBinding::layerOrder).distinct().count() != shotBindings.size()) {
                throw new IllegalArgumentException("storyboard shot, clip and layer bindings must be unique");
            }
        }
    }

    /** Request for one render of one timeline at one exact revision. */
    public record RenderRequest(String requestId, String revisionId, String timelineId,
                                int width, int height, int framesPerSecond, Format format,
                                StoryboardRenderBinding storyboardRenderBinding) {
        public RenderRequest(String requestId, String revisionId, String timelineId,
                             int width, int height, int framesPerSecond) {
            this(requestId, revisionId, timelineId, width, height, framesPerSecond, Format.GIF, null);
        }

        public RenderRequest(String requestId, String revisionId, String timelineId,
                             int width, int height, int framesPerSecond, Format format) {
            this(requestId, revisionId, timelineId, width, height, framesPerSecond, format, null);
        }

        public RenderRequest {
            Objects.requireNonNull(format, "format");
            requestId = boundedId(requestId, "requestId");
            revisionId = boundedId(revisionId, "revisionId");
            timelineId = boundedId(timelineId, "timelineId");
            if (width < 1 || width > AnimationRenderer.MAX_WIDTH || height < 1 || height > AnimationRenderer.MAX_HEIGHT) {
                throw new IllegalArgumentException("render dimensions must be within [1, 2048]");
            }
            if (framesPerSecond < 1 || framesPerSecond > 100 || 100 % framesPerSecond != 0) {
                throw new IllegalArgumentException("framesPerSecond must divide 100 so the GIF clock is exact");
            }
        }
    }

    /** Durable view of a registered render output, reconstructible from the artifact alone after restart. */
    public record RenderResult(MediaArtifact artifact, Map<String, Object> lineage, boolean replayed)
            implements MediaDevRenderAdmission.ReplayAware {
        @Override public boolean replayedResult() { return replayed; }
    }

    public static final class RenderNotSupportedException extends IllegalArgumentException {
        private final String code;
        RenderNotSupportedException(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }

    public static final class SourceVersionUnavailableException extends SecurityException {
        SourceVersionUnavailableException() {
            super("an exact source artifact version is not available to this principal");
        }
    }

    /** Source-consuming render is blocked until a real workspace-scoped rights/policy authority is bound. */
    public static final class SourceUseAuthorityUnavailableException extends SecurityException {
        SourceUseAuthorityUnavailableException() {
            super("workspace-scoped source-use authority is unavailable; render remains blocked");
        }
    }

    public static final class RenderRegistrationFailedException extends IllegalStateException {
        RenderRegistrationFailedException(Throwable cause) {
            super("rendered output could not be registered as an immutable artifact", cause);
        }
    }

    /** The configured MP4 codec pipeline is absent, not admitted or its tools are not runnable. */
    public static final class RenderCodecUnavailableException extends IllegalStateException {
        RenderCodecUnavailableException(String message) { super(message); }
    }

    /** The codec process exceeded its wall-clock budget and was killed; nothing was registered. */
    public static final class RenderTimeoutException extends IllegalStateException {
        RenderTimeoutException() { super("render exceeded its wall-clock budget and was cancelled"); }
    }

    /** The codec process ended abnormally (crash, kill, non-zero exit): it may have run; nothing was registered. */
    public static final class RenderOutcomeUnknownException extends IllegalStateException {
        RenderOutcomeUnknownException() { super("render process ended abnormally; its outcome is unknown"); }
    }

    /** The codec process ran but produced no verified output (verification failure, budget, I/O). */
    public static final class RenderExecutionFailedException extends IllegalStateException {
        private final String reason;
        RenderExecutionFailedException(String reason) {
            super("render execution did not produce a verified output: " + reason);
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    public static final String FFMPEG_ENV = "MEDIA_DEV_RENDER_FFMPEG";
    public static final String FFPROBE_ENV = "MEDIA_DEV_RENDER_FFPROBE";
    static final long MAX_MP4_OUTPUT_BYTES = 64L * 1024 * 1024;
    static final int MAX_AUDIO_SOURCE_BYTES = 64 * 1024 * 1024;

    private final MediaRuntime runtime;
    private final MediaDevProjectTimelineRuntime projects;
    private final OutputRegistrar registrar;
    private final SourceContentReader sourceContentReader;
    private volatile MediaDevCaptionRuntime.CaptionUseGate captionUseGate;
    private final FfmpegMultitrackRenderer mp4Renderer;

    MediaDevProjectRenderRuntime(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects) {
        this(runtime, projects, canonicalRegistrar(runtime), null);
    }

    MediaDevProjectRenderRuntime(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
                                 OutputRegistrar registrar) {
        this(runtime, projects, registrar, null);
    }

    MediaDevProjectRenderRuntime(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
                                 OutputRegistrar registrar, FfmpegMultitrackRenderer mp4Renderer) {
        this(runtime, projects, registrar, mp4Renderer, runtime::copyArtifactContent);
    }

    MediaDevProjectRenderRuntime(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
                                 OutputRegistrar registrar, FfmpegMultitrackRenderer mp4Renderer,
                                 SourceContentReader sourceContentReader) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.projects = Objects.requireNonNull(projects, "projects");
        this.registrar = Objects.requireNonNull(registrar, "registrar");
        this.sourceContentReader = Objects.requireNonNull(sourceContentReader, "sourceContentReader");
        this.mp4Renderer = mp4Renderer;
    }

    /** Requires every CAPTION clip's exact version to pass the gate (reviewed, rights still admitted). */
    void requireReviewedCaptions(MediaDevCaptionRuntime.CaptionUseGate gate) {
        this.captionUseGate = gate;
    }

    /**
     * Builds the DEV_ONLY MP4 pipeline from explicit absolute tool paths. Absent configuration yields null so MP4
     * requests return a typed unavailable result; tool paths are never resolved through PATH.
     */
    /** Wall-clock budget of one FFmpeg render: {@code MEDIA_DEV_RENDER_TIMEOUT_SECONDS}, default 120, range 1..600. */
    static final String RENDER_TIMEOUT_ENV = "MEDIA_DEV_RENDER_TIMEOUT_SECONDS";

    static Duration renderTimeoutFrom(Map<String, String> environment) {
        String raw = environment.get(RENDER_TIMEOUT_ENV);
        if (raw == null || raw.isBlank()) return Duration.ofMinutes(2);
        try {
            long seconds = Long.parseLong(raw.trim());
            if (seconds < 1 || seconds > 600) throw new NumberFormatException();
            return Duration.ofSeconds(seconds);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(RENDER_TIMEOUT_ENV + " must be an integer within [1, 600]");
        }
    }

    static FfmpegMultitrackRenderer mp4RendererFrom(Map<String, String> environment) {
        return mp4RendererFrom(environment, MediaRuntimeConfig.DEFAULT_RENDER_MAX_STAGING_BYTES);
    }

    static FfmpegMultitrackRenderer mp4RendererFrom(Map<String, String> environment, long maxStagingBytes) {
        String ffmpeg = environment.get(FFMPEG_ENV);
        String ffprobe = environment.get(FFPROBE_ENV);
        if (ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank()) return null;
        java.nio.file.Path ffmpegPath = java.nio.file.Path.of(ffmpeg);
        java.nio.file.Path ffprobePath = java.nio.file.Path.of(ffprobe);
        if (!ffmpegPath.isAbsolute() || !ffprobePath.isAbsolute()) {
            throw new IllegalArgumentException(FFMPEG_ENV + " and " + FFPROBE_ENV + " must be absolute paths");
        }
        java.nio.file.Path tempRoot = java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath();
        return new FfmpegMultitrackRenderer(new FfmpegMultitrackRenderer.Config(ffmpegPath, ffprobePath, tempRoot,
                Map.of(), Duration.ofSeconds(10), renderTimeoutFrom(environment), true, maxStagingBytes));
    }

    /**
     * Renders under bounded, non-blocking admission. An exhausted pool throws
     * {@link MediaDevRenderAdmission.CapacityExhaustedException} before any decode, render or upload. An idempotent
     * replay still takes a permit: replay is only recognised by the registrar after the bytes are regenerated and
     * compared, so skipping admission would weaken idempotency verification.
     */
    public RenderResult render(RegistrationContext context, String projectId, RenderRequest request) {
        io.micrometer.core.instrument.Timer.Sample renderSample = runtime.startWorkflowStage();
        try {
            Objects.requireNonNull(request, "request");
            requireRegistrationContext(context, request.requestId());
            // Project source use and output registration are separate effects. Resolve the
            // render operation before timeline reads; the registrar later rechecks its own
            // artifact-registration scope.
            context.authorize(MediaSharedWorkspaceMembership.PROJECT_RENDER_SCOPE);
            context.authorize(MediaSharedWorkspaceMembership.PROJECT_TIMELINE_READ_SCOPE);
            context.authorize(MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE);
            return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_RENDER,
                    request.format().name().toLowerCase(Locale.ROOT), context.tenantId(),
                    () -> renderAdmitted(context, projectId, request));
        } finally {
            // This measures a render attempt through admission and the current authority boundary. A recorded
            // duration does not imply that source use was admitted or that an artifact was rendered.
            runtime.stopWorkflowStage(renderSample,
                    com.ghatana.audiovideo.observability.MediaWorkflowMetrics.Stage.RENDER);
        }
    }

    private RenderResult renderAdmitted(RegistrationContext context, String projectId, RenderRequest request) {
        String tenantId = context.tenantId();
        String principalId = context.principalId();
        // Owner-scoped exact revision read; ProjectNotFound/AccessDenied propagate unchanged.
        Project project = requireProjectWorkspace(context, projectId);
        Revision revision = projects.revision(tenantId, principalId, projectId, request.revisionId());
        if (!tenantId.equals(revision.tenantId()) || !projectId.equals(revision.projectId())
                || !request.revisionId().equals(revision.revisionId())) {
            throw new ProjectNotFoundException();
        }
        TimelineSnapshot timeline = revision.timelines().stream()
                .filter(snapshot -> snapshot.timelineId().equals(request.timelineId()))
                .findFirst()
                .orElseThrow(() -> new RenderNotSupportedException("TIMELINE_NOT_FOUND",
                        "timeline is not part of the requested revision"));
        Map<String, Track> tracks = new LinkedHashMap<>();
        for (Track track : timeline.graph().tracks()) tracks.put(track.trackId(), track);
        List<Clip> clips = timeline.graph().clips();
        ResolvedStoryboardSelection storyboard = null;
        if (request.storyboardRenderBinding() != null) {
            storyboard = resolveStoryboard(context, project, revision, timeline, request);
            clips = storyboard.clips();
        }
        if (clips.isEmpty()) {
            throw new RenderNotSupportedException("RENDER_EMPTY_TIMELINE", "timeline has no clips to render");
        }
        if (clips.size() > MAX_CLIPS) {
            throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED", "timeline exceeds the clip ceiling");
        }
        if (request.storyboardRenderBinding() != null && request.format() != Format.GIF) {
            throw new RenderNotSupportedException("STORYBOARD_FORMAT_NOT_SUPPORTED",
                    "persisted ScenePlan rendering currently supports only GIF");
        }
        if (request.format() == Format.MP4 && mp4Renderer == null) {
            throw new RenderCodecUnavailableException("MP4 rendering requires " + FFMPEG_ENV + " and " + FFPROBE_ENV);
        }
        if (request.format() == Format.GIF) {
            for (Clip clip : clips) {
                if (!VISUAL_TRACKS.contains(tracks.get(clip.trackId()).kind())) {
                    throw new RenderNotSupportedException("TRACK_KIND_NOT_SUPPORTED",
                            "only VIDEO and OVERLAY still-image clips are supported by this DEV_ONLY renderer");
                }
            }
        }
        // Resolve every source before the first byte read. This prevents a denied later clip from
        // allowing earlier sources to be consumed under a partial timeline authorization.
        Map<MediaArtifactVersionReference, AuthorizedSource> sourceUses = authorizeSources(
                context, project, revision, timeline, clips);
        if (request.format() == Format.MP4) {
            return renderMp4(context, tenantId, principalId, projectId, revision, timeline, tracks, clips,
                    request, sourceUses);
        }
        int fps = request.framesPerSecond();
        int frameCount = 0;
        List<int[]> windows = new ArrayList<>(clips.size());
        for (Clip clip : clips) {
            if (storyboard != null) requireGifAligned(clip.storyStart(), clip.storyEnd(), fps);
            int start = frameFloor(clip.storyStart(), fps);
            int end = frameCeil(clip.storyEnd(), fps);
            if (end <= start) end = start + 1;
            if (end > AnimationRenderer.MAX_FRAMES) {
                throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED",
                        "timeline story duration exceeds the " + AnimationRenderer.MAX_FRAMES + "-frame ceiling");
            }
            windows.add(new int[] {start, end});
            frameCount = Math.max(frameCount, end);
        }

        List<AnimationRenderer.RasterAsset> assets = new ArrayList<>();
        List<AnimationRenderer.Shape> shapes = new ArrayList<>();
        List<Map<String, Object>> sources = new ArrayList<>();
        Map<MediaArtifactVersionReference, AnimationRenderer.RasterAsset> assetBySource = new LinkedHashMap<>();
        for (int index = 0; index < clips.size(); index++) {
            Clip clip = clips.get(index);
            MediaArtifactVersionReference sourceKey = sourceKey(clip);
            AnimationRenderer.RasterAsset asset = assetBySource.get(sourceKey);
            if (asset == null) {
                if (storyboard != null) requireCurrentStoryboardHead(context, projectId, storyboard);
                AuthorizedSource source = authorizedSource(sourceUses, clip);
                asset = decodeSource(tenantId, principalId, clip, source, "asset-" + assetBySource.size());
                assetBySource.put(sourceKey, asset);
                assets.add(asset);
            }
            int[] window = windows.get(index);
            shapes.add(new AnimationRenderer.Shape("clip-" + index, AnimationRenderer.Primitive.RASTER_ASSET,
                    0, 0, request.width(), request.height(), 0, 0xffffffff,
                    visibility(window[0], window[1], frameCount), asset.id()));
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("clipId", clip.clipId());
            source.put("trackId", clip.trackId());
            source.put("artifactId", clip.source().artifactId());
            source.put("artifactVersionId", clip.source().artifactVersionId());
            source.put("sourceSha256", authorizedSource(sourceUses, clip).artifact().sha256());
            source.put("startFrame", window[0]);
            source.put("endFrameExclusive", window[1]);
            if (storyboard != null) {
                ResolvedShot shot = storyboard.byClipId().get(clip.clipId());
                source.put("sceneId", shot.sceneId());
                source.put("shotId", shot.shotId());
                source.put("authoredSceneOrder", shot.sceneOrder());
                source.put("authoredShotOrder", shot.shotOrder());
                source.put("layerOrder", shot.layerOrder());
                source.put("authoredStoryStart", rationalTimeLineage(shot.authoredStart()));
                source.put("authoredStoryDuration", rationalTimeLineage(shot.authoredDuration()));
            }
            sources.add(source);
        }

        AnimationRenderer.Scene scene;
        try {
            scene = new AnimationRenderer.Scene(request.width(), request.height(), 0xff000000, shapes, List.of(), assets);
        } catch (IllegalArgumentException limit) {
            throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED", "render exceeds a renderer ceiling");
        }
        String revisionRef = "project/" + projectId + "@" + revision.revisionId();
        String timelineRef = "timeline/" + timeline.timelineId() + "@" + timeline.semanticVersionId();
        AnimationSpecCompiler.AnimationSpec spec = new AnimationSpecCompiler.AnimationSpec(
                "media.declarative.value.animation-spec.v1", revisionRef, timelineRef,
                "operators/storyboard-still@v1", "assets/" + sha256Hex(String.join(",",
                        assetBySource.keySet().stream().map(MediaArtifactVersionReference::canonicalRef).toList())) + "@v1",
                List.of(), new AnimationSpecCompiler.StoryTime("story", "timeline-story", "render-preview",
                        timelineRef, "0", new AnimationSpecCompiler.PositiveRational("1", Integer.toString(fps))),
                "render/gif@v1");
        AnimationRenderer.AnimationExport export;
        try {
            export = new AnimationRenderer().renderAnimated(spec, scene,
                    new AnimationRenderer.Profile(fps, 1, frameCount), AnimationRenderer.AnimatedFormat.GIF);
        } catch (IllegalArgumentException limit) {
            throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED", "render exceeds a renderer ceiling");
        }
        AnimationRenderer.EncodedAnimation encoded = export.encoded().orElseThrow(() ->
                new RenderNotSupportedException("RENDER_CODEC_UNAVAILABLE",
                        "GIF encoding is unavailable: " + export.status()));
        byte[] bytes = encoded.bytes();

        if (storyboard != null) requireCurrentStoryboardHead(context, projectId, storyboard);
        Map<String, Object> lineage = baseLineage(projectId, revision, timeline, request);
        lineage.put("frameCount", frameCount);
        lineage.put("sources", sources);
        lineage.put("format", "gif");
        if (storyboard != null) addStoryboardLineage(lineage, storyboard);
        return registerOutput(context, tenantId, principalId, projectId, revision, request, bytes, encoded.sha256(),
                "image/gif", "gif", lineage, sourceUses);
    }

    private Project requireProjectWorkspace(RegistrationContext context, String projectId) {
        Project project = projects.project(context.tenantId(), context.principalId(), projectId);
        if (project == null || !context.tenantId().equals(project.tenantId())
                || !context.principalId().equals(project.ownerPrincipalId())
                || !context.workspaceId().equals(project.workspaceId())) {
            throw new ProjectNotFoundException();
        }
        return project;
    }

    private static void requireRegistrationContext(RegistrationContext context, String requestId) {
        Objects.requireNonNull(context, "registration context");
        if (!context.requestId().equals(requestId)) {
            throw new SecurityException("render request does not match its server-resolved registration context");
        }
    }

    private void requireCurrentStoryboardHead(RegistrationContext context, String projectId,
                                               ResolvedStoryboardSelection storyboard) {
        Project current = projects.project(context.tenantId(), context.principalId(), projectId);
        if (!current.headRevisionId().equals(storyboard.plan().expectedProjectRevisionId())) {
            throw new RenderNotSupportedException("STORYBOARD_BINDING_STALE",
                    "the project head changed while rendering the saved ScenePlan");
        }
    }

    ResolvedStoryboardSelection resolveStoryboard(RegistrationContext context, Project project,
            Revision revision, TimelineSnapshot timeline, RenderRequest request) {
        StoryboardRenderBinding requested = request.storyboardRenderBinding();
        if (request.format() != Format.GIF) {
            throw new RenderNotSupportedException("STORYBOARD_FORMAT_NOT_SUPPORTED",
                    "persisted ScenePlan rendering currently supports only GIF");
        }
        final StoryboardPlanner.SavedPlan saved;
        try {
            saved = projects.readStoryboardPlan(context.tenantId(), context.principalId(), project.projectId(),
                    requested.scenePlanId(), requested.semanticVersion());
        } catch (StoryboardPlanner.ScenePlanAuthorityProtocolException unavailable) {
            throw new RenderNotSupportedException("STORYBOARD_PLAN_UNAVAILABLE",
                    "the durable saved ScenePlan authority is unavailable");
        }
        if (saved == null || saved.state() != StoryboardPlanner.EditionState.PERSISTED_DRAFT) {
            throw new RenderNotSupportedException("STORYBOARD_PLAN_UNAVAILABLE",
                    "the exact persisted ScenePlan edition is unavailable");
        }
        StoryboardPlanner.ScenePlan plan = saved.plan();
        StoryboardPlanner.StoryboardBinding planBinding = plan.binding();
        if (planBinding == null || !plan.tenantId().equals(context.tenantId())
                || !plan.ownerPrincipalId().equals(context.principalId())
                || !plan.projectId().equals(project.projectId())
                || !plan.scenePlanId().equals(requested.scenePlanId())
                || !plan.semanticVersion().equals(requested.semanticVersion())) {
            throw new RenderNotSupportedException("STORYBOARD_PLAN_UNAVAILABLE",
                    "the exact persisted ScenePlan edition is not available in this owner scope");
        }
        StoryboardPlanner.ScenePlanRef exactPlanRef = new StoryboardPlanner.ScenePlanRef(
                context.tenantId(), project.projectId(), plan.scenePlanId(), plan.semanticVersion());
        if (!exactPlanRef.equals(planBinding.scenePlanRef())
                || planBinding.sceneRefs().size() != plan.scenes().size()
                || planBinding.sceneRefs().stream().anyMatch(ref -> !context.tenantId().equals(ref.tenantId())
                        || !project.projectId().equals(ref.projectId()))
                || !context.tenantId().equals(planBinding.timelineRef().tenantId())
                || !project.projectId().equals(planBinding.timelineRef().projectId())) {
            throw new RenderNotSupportedException("STORYBOARD_BINDING_STALE",
                    "the persisted ScenePlan does not retain its exact ordered plan, SceneGraph, and Timeline identities");
        }
        if (!project.headRevisionId().equals(plan.expectedProjectRevisionId())
                || !request.revisionId().equals(planBinding.expectedProjectRevisionId())
                || !request.revisionId().equals(plan.expectedProjectRevisionId())
                || !planBinding.timelineRef().timelineId().equals(request.timelineId())
                || !planBinding.timelineRef().semanticVersion().equals(timeline.semanticVersionId())
                || !planBinding.timelineSnapshotSemanticVersionId().equals(timeline.semanticVersionId())) {
            throw new RenderNotSupportedException("STORYBOARD_BINDING_STALE",
                    "the saved ScenePlan is bound to a different or stale project revision or timeline");
        }
        if (plan.storyTimebase() == null) {
            throw new RenderNotSupportedException("STORYBOARD_TIMEBASE_UNAVAILABLE",
                    "the persisted ScenePlan has no exact STORY timebase");
        }
        if (!plan.transitions().isEmpty()) {
            throw new RenderNotSupportedException("STORYBOARD_TRANSITION_UNSUPPORTED",
                    "the DEV_ONLY GIF renderer does not implement persisted transition specifications");
        }

        List<StoryboardPlanner.PlannedShot> authoredShots = new ArrayList<>();
        for (StoryboardPlanner.PlannedScene scene : plan.scenes()) authoredShots.addAll(scene.shots());
        if (authoredShots.size() != requested.shotBindings().size()) {
            throw new RenderNotSupportedException("STORYBOARD_CLIP_BINDING_MISMATCH",
                    "the request must explicitly bind every planned shot exactly once");
        }
        Map<String, Clip> clipsById = new LinkedHashMap<>();
        for (Clip clip : timeline.graph().clips()) clipsById.put(clip.clipId(), clip);
        List<Clip> resolvedClips = new ArrayList<>(authoredShots.size());
        Map<String, ResolvedShot> resolvedByClip = new LinkedHashMap<>();
        List<ResolvedShot> lineageShots = new ArrayList<>(authoredShots.size());
        int mappingIndex = 0;
        for (StoryboardPlanner.PlannedScene scene : plan.scenes()) {
            for (StoryboardPlanner.PlannedShot shot : scene.shots()) {
                ShotClipBinding row = requested.shotBindings().get(mappingIndex++);
                if (!row.sceneId().equals(scene.sceneId()) || !row.shotId().equals(shot.shotId())) {
                    throw new RenderNotSupportedException("STORYBOARD_CLIP_BINDING_MISMATCH",
                            "shot bindings must follow the exact persisted authored scene and shot order");
                }
                if (shot.exactSources().size() != 1) {
                    throw new RenderNotSupportedException("STORYBOARD_SOURCE_MAPPING_UNSUPPORTED",
                            "each planned shot must name exactly one exact source ArtifactVersion for GIF rendering");
                }
                Clip clip = clipsById.get(row.clipId());
                if (clip == null || !clip.source().artifactId().equals(shot.exactSources().getFirst().artifactId())
                        || !clip.source().artifactVersionId().equals(shot.exactSources().getFirst().artifactVersionId())) {
                    throw new RenderNotSupportedException("STORYBOARD_CLIP_BINDING_MISMATCH",
                            "the explicit Timeline clip must use the shot's exact source ArtifactVersion");
                }
                RationalTime normalizedStart = normalizeStoryTime(plan.storyTimebase(), shot.storyStart());
                RationalTime normalizedEnd = normalizeStoryTime(plan.storyTimebase(), shot.storyStart().plus(shot.storyDuration()));
                RationalTime normalizedDuration = shot.storyDuration();
                if (normalizedEnd.compareTo(normalizedStart) <= 0
                        || normalizedStart.plus(normalizedDuration).compareTo(normalizedEnd) != 0) {
                    throw new RenderNotSupportedException("STORYBOARD_TIMEBASE_UNSUPPORTED",
                            "authored STORY interval cannot be represented after applying its exact timebase origin");
                }
                requireGifAligned(normalizedStart, normalizedEnd, request.framesPerSecond());
                Clip renderClip = new Clip(clip.clipId(), clip.sceneId(), clip.trackId(), clip.source(), clip.sourceIn(),
                        clip.sourceOut(), normalizedStart, normalizedDuration, clip.videoSourceProvenance(),
                        clip.registeredCreditSource(), clip.fileNarrationSource());
                ResolvedShot resolved = new ResolvedShot(scene.sceneId(), shot.shotId(), scene.authoredOrder(),
                        shot.authoredOrder(), row.layerOrder(), shot.storyStart(), shot.storyDuration(),
                        normalizedStart, normalizedDuration, row.clipId());
                resolvedClips.add(renderClip);
                resolvedByClip.put(row.clipId(), resolved);
                lineageShots.add(resolved);
            }
        }
        resolvedClips.sort(java.util.Comparator.comparingInt(clip -> resolvedByClip.get(clip.clipId()).layerOrder()));
        return new ResolvedStoryboardSelection(plan, timeline, requested.gapPolicy(), List.copyOf(resolvedClips),
                Map.copyOf(resolvedByClip), List.copyOf(lineageShots));
    }

    private static RationalTime normalizeStoryTime(StoryboardPlanner.StoryTimebase timebase, RationalTime time) {
        if (!timebase.matches(time)) {
            throw new RenderNotSupportedException("STORYBOARD_TIMEBASE_UNSUPPORTED",
                    "all planned shot intervals must use the exact persisted STORY timebase");
        }
        final long normalizedTicks;
        try {
            normalizedTicks = Math.subtractExact(time.ticks(), timebase.originTicks());
        } catch (ArithmeticException overflow) {
            throw new RenderNotSupportedException("STORYBOARD_TIMEBASE_UNSUPPORTED",
                    "the persisted STORY origin cannot be subtracted exactly");
        }
        if (normalizedTicks < 0) {
            throw new RenderNotSupportedException("STORYBOARD_TIMEBASE_UNSUPPORTED",
                    "a planned shot starts before the persisted STORY timebase origin");
        }
        return new RationalTime(normalizedTicks, timebase.ticksPerSecondNumerator(),
                timebase.ticksPerSecondDenominator(), Clock.STORY);
    }

    private static void requireGifAligned(RationalTime start, RationalTime end, int fps) {
        if (scaled(start, fps)[1].signum() != 0 || scaled(end, fps)[1].signum() != 0) {
            throw new RenderNotSupportedException("STORYBOARD_FRAME_BOUNDARY_UNSUPPORTED",
                    "the GIF frame rate cannot represent every authored STORY boundary exactly");
        }
    }

    private static void addStoryboardLineage(Map<String, Object> lineage, ResolvedStoryboardSelection selection) {
        StoryboardPlanner.ScenePlan plan = selection.plan();
        StoryboardPlanner.StoryTimebase timebase = plan.storyTimebase();
        lineage.put("storyboardPlanId", plan.scenePlanId());
        lineage.put("storyboardPlanSemanticVersion", plan.semanticVersion());
        lineage.put("storyboardSceneGraphs", java.util.stream.IntStream.range(0, plan.binding().sceneRefs().size())
                .mapToObj(index -> {
                    StoryboardPlanner.SceneGraphRef ref = plan.binding().sceneRefs().get(index);
                    StoryboardPlanner.PlannedScene scene = plan.scenes().get(index);
                    return Map.of("tenantId", ref.tenantId(), "projectId", ref.projectId(),
                            "sceneGraphId", ref.sceneGraphId(), "semanticVersion", ref.semanticVersion(),
                            "sceneId", scene.sceneId(), "authoredSceneOrder", scene.authoredOrder());
                }).toList());
        lineage.put("storyboardGapPolicy", selection.gapPolicy());
        lineage.put("storyboardRenderDisposition", "DEV_ONLY_PREVIEW");
        lineage.put("storyboardTimebase", Map.of("clockId", timebase.clockId(), "streamId", timebase.streamId(),
                "originRef", timebase.originRef(), "originTicks", Long.toString(timebase.originTicks()),
                "ticksPerSecondNumerator", Long.toString(timebase.ticksPerSecondNumerator()),
                "ticksPerSecondDenominator", Long.toString(timebase.ticksPerSecondDenominator())));
        lineage.put("storyboardShots", selection.shots().stream().map(shot -> Map.of(
                "sceneId", shot.sceneId(), "shotId", shot.shotId(),
                "authoredSceneOrder", shot.sceneOrder(), "authoredShotOrder", shot.shotOrder(),
                "clipId", shot.clipId(), "layerOrder", shot.layerOrder(),
                "authoredStoryStart", rationalTimeLineage(shot.authoredStart()),
                "authoredStoryDuration", rationalTimeLineage(shot.authoredDuration()),
                "outputStoryStart", rationalTimeLineage(shot.outputStart()),
                "outputStoryDuration", rationalTimeLineage(shot.outputDuration()))).toList());
    }

    private static Map<String, Object> rationalTimeLineage(RationalTime time) {
        return Map.of("ticks", Long.toString(time.ticks()), "rateNumerator", Long.toString(time.rateNumerator()),
                "rateDenominator", Long.toString(time.rateDenominator()), "clock", time.clock().name());
    }

    record ResolvedShot(String sceneId, String shotId, int sceneOrder, int shotOrder, int layerOrder,
            RationalTime authoredStart, RationalTime authoredDuration, RationalTime outputStart,
            RationalTime outputDuration, String clipId) { }

    record ResolvedStoryboardSelection(StoryboardPlanner.ScenePlan plan, TimelineSnapshot timeline,
            String gapPolicy, List<Clip> clips, Map<String, ResolvedShot> byClipId, List<ResolvedShot> shots) { }

    private Map<MediaArtifactVersionReference, AuthorizedSource> authorizeSources(
            RegistrationContext context, Project project, Revision revision, TimelineSnapshot timeline,
            List<Clip> clips) {
        Map<MediaArtifactVersionReference, AuthorizedSource> sourceUses = new LinkedHashMap<>();
        for (Clip clip : clips) {
            MediaArtifactVersionReference key = sourceKey(clip);
            if (sourceUses.containsKey(key)) continue;
            MediaArtifact artifact = exactSource(context.tenantId(), context.principalId(), clip);
            MediaRuntime.WorkspaceBoundSourceUse authority = runtime.authorizeProjectRenderSourceUse(
                    context.authenticatedPrincipal(), artifact, project.workspaceId(), project.projectId(),
                    project.headRevisionId(), revision.revisionId(), timeline.timelineId(),
                    timeline.semanticVersionId());
            sourceUses.put(key, new AuthorizedSource(artifact, authority));
        }
        return sourceUses;
    }

    private static MediaArtifactVersionReference sourceKey(Clip clip) {
        return new MediaArtifactVersionReference(clip.source().artifactId(), clip.source().artifactVersionId());
    }

    private static AuthorizedSource authorizedSource(
            Map<MediaArtifactVersionReference, AuthorizedSource> sourceUses, Clip clip) {
        AuthorizedSource source = sourceUses.get(sourceKey(clip));
        if (source == null) throw new SourceVersionUnavailableException();
        return source;
    }

    private static Map<String, Object> baseLineage(String projectId, Revision revision, TimelineSnapshot timeline,
                                                   RenderRequest request) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("renderSchema", RENDER_SCHEMA);
        lineage.put("scope", "DEV_ONLY");
        lineage.put("engine", request.format() == Format.MP4 ? MP4_ENGINE : ENGINE);
        lineage.put("projectId", projectId);
        lineage.put("revisionId", revision.revisionId());
        lineage.put("timelineId", timeline.timelineId());
        lineage.put("timelineSemanticVersionId", timeline.semanticVersionId());
        lineage.put("requestId", request.requestId());
        lineage.put("width", request.width());
        lineage.put("height", request.height());
        lineage.put("framesPerSecond", request.framesPerSecond());
        return lineage;
    }

    private RenderResult registerOutput(RegistrationContext context, String tenantId, String principalId,
                                        String projectId, Revision revision,
                                        RenderRequest request, byte[] bytes, String sha256, String contentType,
                                        String extension, Map<String, Object> lineage,
                                        Map<MediaArtifactVersionReference, AuthorizedSource> sourceUses) {
        requireRegistrationContext(context, request.requestId());
        if (!context.tenantId().equals(tenantId) || !context.principalId().equals(principalId)) {
            throw new SecurityException("render output actor differs from its server-resolved registration context");
        }
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "project-render");
        UploadRequest upload = new UploadRequest(tenantId, principalId,
                "render-" + revision.revisionId().replaceAll("[^A-Za-z0-9._-]", "_") + "." + extension,
                contentType, bytes.length, sha256, "INTERNAL", Duration.ofDays(30), metadata);
        String idempotencyKey = "dev-render:" + sha256Hex(
                tenantId + "\u0000" + principalId + "\u0000" + projectId + "\u0000" + request.requestId());
        Registered registered;
        try {
            // The source-use grant and output-registration grant are separate effects. Revalidate
            // the exact source bindings at the last point before the output registrar can persist.
            for (AuthorizedSource source : sourceUses.values()) {
                runtime.revalidateProjectRenderSourceUse(source.authority());
            }
            registered = registrar.register(context, upload, idempotencyKey, bytes, () -> {
                for (AuthorizedSource source : sourceUses.values()) {
                    runtime.revalidateProjectRenderSourceUse(source.authority());
                }
            });
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                LOG.warn("Project render failed reason=UPLOAD_FINGERPRINT_CONFLICT");
                // Compare only through the same owner/workspace-scoped, verified receipt used for creative outputs.
                // Diagnostic field names are fixed here; never log identities, metadata values or digests.
                try {
                    runtime.creativeUploadReceipt(tenantId, principalId, context.workspaceId(), idempotencyKey)
                            .ifPresentOrElse(receipt -> LOG.warn("Project render fingerprint changedFields={}",
                                            changedRenderUploadFields(upload, receipt.session())),
                                    () -> LOG.warn("Project render fingerprint comparison=RECEIPT_UNAVAILABLE"));
                } catch (RuntimeException unavailable) {
                    LOG.warn("Project render fingerprint comparison=RECEIPT_UNAVAILABLE");
                }
                throw new IllegalStateException("render requestId was already used for a different render", conflict);
            }
            throw new RenderRegistrationFailedException(conflict);
        } catch (WorkspaceRegistrationAuthorityException authorityFailure) {
            throw authorityFailure;
        } catch (MediaRuntime.SourceUseAuthorizationException authorityFailure) {
            throw authorityFailure;
        } catch (RuntimeException failure) {
            throw new RenderRegistrationFailedException(failure);
        }
        MediaArtifact artifact = registered.artifact();
        if (!artifact.sha256().equals(sha256)) {
            throw new RenderRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match rendered bytes"));
        }
        return new RenderResult(artifact, lineage, registered.replayed());
    }

    /** Fixed diagnostic field names only. JSON numbers compare by their canonical upload representation. */
    static List<String> changedRenderUploadFields(UploadRequest request, UploadSession original) {
        List<String> fields = new ArrayList<>();
        if (!request.fileName().equals(original.fileName())) fields.add("fileName");
        if (!request.contentType().equals(original.contentType())) fields.add("contentType");
        if (request.expectedSizeBytes() != original.expectedSizeBytes()) fields.add("outputSize");
        if (!request.expectedSha256().equals(original.expectedSha256())) fields.add("outputSha256");
        if (!request.classification().equals(original.classification())) fields.add("classification");
        if (!request.retention().equals(original.retention())) fields.add("retention");
        List<String> known = new ArrayList<>(LINEAGE_KEYS);
        known.add("purpose");
        for (String key : known) {
            boolean before = original.metadata().containsKey(key);
            boolean after = request.metadata().containsKey(key);
            if (before != after || (before && !sameUploadMetadata(request, key,
                    original.metadata().get(key), request.metadata().get(key)))) {
                fields.add(key);
            }
        }
        if (original.metadata().keySet().stream().anyMatch(key -> !known.contains(key))
                || request.metadata().keySet().stream().anyMatch(key -> !known.contains(key))) {
            fields.add("otherMetadata");
        }
        return List.copyOf(fields);
    }

    private static boolean sameUploadMetadata(UploadRequest request, String key, Object before, Object after) {
        return metadataFingerprint(request, key, before).equals(metadataFingerprint(request, key, after));
    }

    private static String metadataFingerprint(UploadRequest request, String key, Object value) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put(key, value);
        return MediaUploadRequestFingerprint.compute(new UploadRequest(request.tenantId(), request.principalId(),
                request.fileName(), request.contentType(), request.expectedSizeBytes(), request.expectedSha256(),
                request.classification(), request.retention(), metadata, request.absoluteExpiresAt()));
    }

    /**
     * MP4 path: still images are held for their story duration. Moving MP4 clips are sampled on the output frame
     * grid using the preceding source presentation frame, with source PTS retained in lineage. A single WAV clip
     * on an AUDIO track starting at story time 0 becomes the AAC track
     * directly; any other AUDIO layout (several clips on any AUDIO tracks, overlapping or not, or a single clip not
     * starting at 0) is placed exactly and mixed by {@link MediaDevProjectAudioMix} into one timeline-length 16-bit
     * stereo WAV that becomes the AAC track, with each clip's exact version, offset and gain in lineage. The bounded FFmpeg renderer verifies the result with ffprobe before any registration.
     */
    private RenderResult renderMp4(RegistrationContext context, String tenantId, String principalId,
                                   String projectId, Revision revision,
                                   TimelineSnapshot timeline, Map<String, Track> tracks, List<Clip> clips,
                                   RenderRequest request,
                                   Map<MediaArtifactVersionReference, AuthorizedSource> sourceUses) {
        if (mp4Renderer == null) {
            throw new RenderCodecUnavailableException("MP4 rendering requires " + FFMPEG_ENV + " and " + FFPROBE_ENV);
        }
        if (request.width() % 2 != 0 || request.height() % 2 != 0) {
            throw new RenderNotSupportedException("RENDER_UNSUPPORTED_FRAME_GEOMETRY",
                    "MP4 rendering requires even width and height");
        }
        List<MultitrackRenderPlanner.Clip> planClips = new ArrayList<>();
        Map<String, List<byte[]>> videoFrames = new LinkedHashMap<>();
        long videoFrameBytes = 0;
        Map<String, byte[]> audio = new LinkedHashMap<>();
        List<MediaDevProjectAudioMix.Input> audioInputs = new ArrayList<>();
        List<MultitrackRenderPlanner.Clip> audioPlanClips = new ArrayList<>();
        List<Map<String, Object>> sources = new ArrayList<>();
        List<MultitrackRenderPlanner.Caption> captions = new ArrayList<>();
        List<MultitrackRenderPlanner.Time[]> captionWindows = new ArrayList<>();
        for (Clip clip : clips) {
            TrackKind kind = tracks.get(clip.trackId()).kind();
            MultitrackRenderPlanner.Time timelineStart = seconds(clip.storyStart());
            MultitrackRenderPlanner.Time duration = seconds(clip.storyDuration());
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("clipId", clip.clipId());
            source.put("trackId", clip.trackId());
            source.put("trackKind", kind.name());
            source.put("artifactId", clip.source().artifactId());
            source.put("artifactVersionId", clip.source().artifactVersionId());
            AuthorizedSource authorized = authorizedSource(sourceUses, clip);
            source.put("sourceSha256", authorized.artifact().sha256());
            if (kind == TrackKind.VIDEO) {
                MultitrackRenderPlanner.Time zero = new MultitrackRenderPlanner.Time(0, 1);
                List<byte[]> frames;
                List<MultitrackRenderPlanner.Time> pts;
                String digest;
                String contentType = authorized.artifact().contentType().toLowerCase(Locale.ROOT);
                if (contentType.equals("video/mp4")) {
                    byte[] video = readExact(tenantId, principalId, authorized.artifact(), authorized,
                            MediaDevProjectVideoFrames.MAX_SOURCE_BYTES);
                    var decoded = MediaDevProjectVideoFrames.decode(mp4Renderer.config(), video,
                            seconds(clip.sourceIn()), seconds(clip.sourceOut()), duration,
                            request.framesPerSecond(), request.width(), request.height());
                    frames = decoded.pngs();
                    pts = decoded.pts();
                    digest = decoded.sha256();
                    source.put("sampledSourcePts", decoded.sourcePts());
                    source.put("sourceTimeBase", Map.of("numerator", decoded.sourceTimeBase().numerator(),
                            "denominator", decoded.sourceTimeBase().denominator()));
                    source.put("sampling", "PREVIOUS_PRESENTATION_FRAME_ON_OUTPUT_GRID");
                } else {
                    byte[] frame = normalizedFrame(tenantId, principalId, clip, authorized,
                            request.width(), request.height());
                    frames = List.of(frame);
                    pts = List.of(zero);
                    digest = sha256Hex(frame);
                }
                for (byte[] frame : frames) {
                    videoFrameBytes = Math.addExact(videoFrameBytes, frame.length);
                    if (videoFrameBytes > FfmpegMultitrackRenderer.MAX_TOTAL_SOURCE_BYTES) {
                        throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED", "video frames exceed the render byte ceiling");
                    }
                }
                videoFrames.put(clip.clipId(), frames);
                planClips.add(new MultitrackRenderPlanner.Clip(clip.clipId(), MultitrackRenderPlanner.Modality.VIDEO,
                        clip.source().artifactId(), clip.source().artifactVersionId(), digest, timelineStart,
                        zero, duration, pts));
                source.put("normalizedFrameSha256", digest);
            } else if (kind == TrackKind.AUDIO) {
                MediaArtifact artifact = authorized.artifact();
                String contentType = artifact.contentType().toLowerCase(Locale.ROOT);
                if (!Set.of("audio/wav", "audio/x-wav", "audio/wave").contains(contentType)) {
                    throw new RenderNotSupportedException("SOURCE_FORMAT_NOT_SUPPORTED",
                            "only 16-bit PCM WAV audio sources are supported for MP4 rendering");
                }
                MultitrackRenderPlanner.Time sourceStart = seconds(clip.sourceIn());
                MultitrackRenderPlanner.Time sourceEnd = seconds(clip.sourceOut());
                if (sourceEnd.minus(sourceStart).compareTo(duration) != 0) {
                    throw new RenderNotSupportedException("RENDER_UNSUPPORTED_AUDIO_LAYOUT",
                            "audio clips must not be retimed: source interval must equal story duration");
                }
                byte[] wavBytes = readExact(tenantId, principalId, artifact, authorized,
                        MAX_AUDIO_SOURCE_BYTES);
                audio.put(clip.clipId(), wavBytes);
                audioInputs.add(new MediaDevProjectAudioMix.Input(clip.clipId(), clip.source().artifactId(),
                        clip.source().artifactVersionId(), artifact.sha256(), wavBytes, sourceStart, timelineStart,
                        duration));
                audioPlanClips.add(new MultitrackRenderPlanner.Clip(clip.clipId(), MultitrackRenderPlanner.Modality.AUDIO,
                        clip.source().artifactId(), clip.source().artifactVersionId(), artifact.sha256(),
                        timelineStart, sourceStart, sourceEnd, List.of(sourceStart)));
            } else if (kind == TrackKind.CAPTION) {
                source.putAll(captionClip(tenantId, principalId, clip, timelineStart, duration,
                        captionWindows, captions, authorized));
            } else {
                throw new RenderNotSupportedException("TRACK_KIND_NOT_SUPPORTED",
                        "MP4 rendering supports VIDEO images or MP4, AUDIO WAV and CAPTION WebVTT clips only");
            }
            sources.add(source);
        }
        Map<String, Object> audioMixLineage = null;
        if (audioInputs.size() == 1 && audioInputs.get(0).storyStart().numerator() == 0) {
            planClips.addAll(audioPlanClips);
        } else if (!audioInputs.isEmpty()) {
            MultitrackRenderPlanner.Time end = new MultitrackRenderPlanner.Time(0, 1);
            for (MultitrackRenderPlanner.Clip planClip : planClips) {
                if (planClip.timelineEnd().compareTo(end) > 0) end = planClip.timelineEnd();
            }
            for (MediaDevProjectAudioMix.Input in : audioInputs) {
                MultitrackRenderPlanner.Time clipEnd = in.storyStart().plus(in.duration());
                if (clipEnd.compareTo(end) > 0) end = clipEnd;
            }
            MediaDevProjectAudioMix.Result mixed = MediaDevProjectAudioMix.mix(audioInputs, end);
            audio.clear();
            audio.put("audio-mix", mixed.wav());
            MultitrackRenderPlanner.Time zero = new MultitrackRenderPlanner.Time(0, 1);
            planClips.add(new MultitrackRenderPlanner.Clip("audio-mix", MultitrackRenderPlanner.Modality.AUDIO,
                    "dev-audio-mix", "sha256-" + mixed.wavSha256(), mixed.wavSha256(), zero, zero, end, List.of(zero)));
            audioMixLineage = mixed.lineage();
        }
        MultitrackRenderPlanner.PlanResult planned;
        try {
            planned = MultitrackRenderPlanner.plan(new MultitrackRenderPlanner.Graph(
                    planClips, captions, List.of(), MAX_MP4_OUTPUT_BYTES));
        } catch (IllegalArgumentException invalid) {
            throw new RenderNotSupportedException("RENDER_UNSUPPORTED_TIMELINE", "timeline is not a valid render graph");
        }
        if (planned.outcome() != MultitrackRenderPlanner.Outcome.PLAN_READY) {
            throw new RenderNotSupportedException("RENDER_UNSUPPORTED_TIMELINE", "render plan was not produced");
        }
        FfmpegMultitrackRenderer.SourceProvider provider = new FfmpegMultitrackRenderer.SourceProvider() {
            @Override public List<byte[]> readVideoFrames(FfmpegMultitrackRenderer.ClipSource clip) throws IOException {
                List<byte[]> frames = videoFrames.get(clip.clipId());
                if (frames == null) throw new IOException("unknown video clip");
                return frames;
            }
            @Override public byte[] readAudio(FfmpegMultitrackRenderer.ClipSource clip) throws IOException {
                byte[] bytes = audio.get(clip.clipId());
                if (bytes == null) throw new IOException("unknown audio clip");
                return bytes;
            }
        };
        java.nio.file.Path outputDirectory = null;
        try {
            outputDirectory = java.nio.file.Files.createTempDirectory("media-dev-render-");
            FfmpegMultitrackRenderer.Result result = mp4Renderer.render(planned.plan(), provider, outputDirectory, null);
            switch (result.outcome()) {
                case COMPLETED -> { }
                case UNSUPPORTED -> throw new RenderNotSupportedException("RENDER_" + result.reason().name(),
                        "timeline uses a feature the MP4 renderer does not support exactly");
                case NOT_ADMITTED, UNAVAILABLE -> throw new RenderCodecUnavailableException(
                        "MP4 codec pipeline is unavailable: " + result.reason());
                case FAILED -> {
                    if (result.reason() == FfmpegMultitrackRenderer.Reason.TIMEOUT) throw new RenderTimeoutException();
                    if (result.reason() == FfmpegMultitrackRenderer.Reason.PROCESS_FAILED) {
                        throw new RenderOutcomeUnknownException();
                    }
                    throw new RenderExecutionFailedException(String.valueOf(result.reason()));
                }
                default -> throw new RenderExecutionFailedException(String.valueOf(result.reason()));
            }
            byte[] bytes = java.nio.file.Files.readAllBytes(result.outputPath());
            if (!sha256Hex(bytes).equals(result.outputSha256())) {
                throw new RenderExecutionFailedException("OUTPUT_DIGEST_CHANGED");
            }
            FfmpegMultitrackRenderer.Verification verification = result.verification();
            Map<String, Object> encoding = new LinkedHashMap<>();
            encoding.put("manifestSha256", planned.plan().manifestSha256());
            encoding.put("videoCodec", verification.videoCodec());
            encoding.put("audioCodec", verification.audioCodec() == null ? "none" : verification.audioCodec());
            encoding.put("videoFrameCount", verification.videoFrameCount());
            encoding.put("videoPtsExact", verification.videoPtsExact());
            encoding.put("streamCount", verification.streamCount());
            encoding.put("expectedDurationSeconds", verification.expectedDurationSeconds());
            encoding.put("ffmpegVersion", result.ffmpegVersion());
            encoding.put("ffprobeVersion", result.ffprobeVersion());
            Map<String, Object> lineage = baseLineage(projectId, revision, timeline, request);
            lineage.put("sources", sources);
            lineage.put("format", "mp4");
            lineage.put("encoding", encoding);
            if (audioMixLineage != null) lineage.put("audioMix", audioMixLineage);
            return registerOutput(context, tenantId, principalId, projectId, revision, request, bytes,
                    result.outputSha256(),
                    "video/mp4", "mp4", lineage, sourceUses);
        } catch (IOException failure) {
            throw new RenderExecutionFailedException("IO_ERROR");
        } finally {
            deleteQuietly(outputDirectory);
        }
    }

    /**
     * Maps one CAPTION clip to renderer captions. The clip references the exact version of a text/vtt artifact; its
     * source interval selects cues on the file's own clock, cues are clipped to that interval and shifted by
     * (storyStart - sourceIn). No retiming, no overlapping clips, every mapped time exactly whole milliseconds.
     * Returns the per-clip lineage entry.
     */
    private Map<String, Object> captionClip(String tenantId, String principalId, Clip clip,
                                            MultitrackRenderPlanner.Time storyStart, MultitrackRenderPlanner.Time duration,
                                            List<MultitrackRenderPlanner.Time[]> windows,
                                            List<MultitrackRenderPlanner.Caption> captions,
                                            AuthorizedSource authorized) {
        MediaArtifact artifact = authorized.artifact();
        String contentType = artifact.contentType().toLowerCase(Locale.ROOT);
        int parameters = contentType.indexOf(';');
        if (!(parameters < 0 ? contentType : contentType.substring(0, parameters)).trim().equals("text/vtt")) {
            throw new RenderNotSupportedException("SOURCE_FORMAT_NOT_SUPPORTED",
                    "caption clips must reference a text/vtt (WebVTT) artifact");
        }
        MediaDevCaptionRuntime.CaptionUseGate gate = captionUseGate;
        if (gate != null) gate.requireReviewed(tenantId, principalId, artifact);
        MultitrackRenderPlanner.Time sourceIn = seconds(clip.sourceIn());
        MultitrackRenderPlanner.Time sourceOut = seconds(clip.sourceOut());
        if (sourceOut.minus(sourceIn).compareTo(duration) != 0) {
            throw new RenderNotSupportedException("CAPTION_RETIMING_NOT_SUPPORTED",
                    "caption clips must not be retimed: source interval must equal story duration");
        }
        MultitrackRenderPlanner.Time storyEnd = storyStart.plus(duration);
        for (MultitrackRenderPlanner.Time[] other : windows) {
            if (storyStart.compareTo(other[1]) < 0 && other[0].compareTo(storyEnd) < 0) {
                throw new RenderNotSupportedException("CAPTION_CLIPS_OVERLAP",
                        "overlapping caption clips are not supported");
            }
        }
        windows.add(new MultitrackRenderPlanner.Time[] {storyStart, storyEnd});
        byte[] bytes = readExact(tenantId, principalId, artifact, authorized, MediaDevWebVtt.MAX_BYTES);
        List<MediaDevWebVtt.Cue> cues;
        try {
            cues = MediaDevWebVtt.parse(bytes);
        } catch (MediaDevWebVtt.WebVttException refused) {
            throw new RenderNotSupportedException(refused.code(), refused.getMessage());
        }
        MultitrackRenderPlanner.Time shift = storyStart.minus(sourceIn);
        int emitted = 0;
        for (MediaDevWebVtt.Cue cue : cues) {
            MultitrackRenderPlanner.Time cueStart = new MultitrackRenderPlanner.Time(cue.startMillis(), 1000);
            MultitrackRenderPlanner.Time cueEnd = new MultitrackRenderPlanner.Time(cue.endMillis(), 1000);
            MultitrackRenderPlanner.Time from = cueStart.compareTo(sourceIn) < 0 ? sourceIn : cueStart;
            MultitrackRenderPlanner.Time to = cueEnd.compareTo(sourceOut) > 0 ? sourceOut : cueEnd;
            if (to.compareTo(from) <= 0) continue;
            MultitrackRenderPlanner.Time mappedStart = from.plus(shift);
            MultitrackRenderPlanner.Time mappedEnd = to.plus(shift);
            if (!wholeMillis(mappedStart) || !wholeMillis(mappedEnd)) {
                throw new RenderNotSupportedException("CAPTION_TIME_NOT_MS_EXACT",
                        "mapped caption times are not whole milliseconds");
            }
            captions.add(new MultitrackRenderPlanner.Caption("cap-" + captions.size(), mappedStart, mappedEnd,
                    cue.text()));
            emitted++;
        }
        Map<String, Object> lineage = new LinkedHashMap<>();
        lineage.put("sourceSha256", artifact.sha256());
        lineage.put("sourceCueCount", cues.size());
        lineage.put("cueCount", emitted);
        return lineage;
    }

    private static boolean wholeMillis(MultitrackRenderPlanner.Time time) {
        return BigInteger.valueOf(time.numerator()).multiply(BigInteger.valueOf(1000))
                .mod(BigInteger.valueOf(time.denominator())).signum() == 0;
    }

    private static MultitrackRenderPlanner.Time seconds(
            com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime time) {
        // seconds = ticks * rateDenominator / rateNumerator
        return new MultitrackRenderPlanner.Time(
                Math.multiplyExact(time.ticks(), time.rateDenominator()), time.rateNumerator());
    }

    private byte[] normalizedFrame(String tenantId, String principalId, Clip clip, AuthorizedSource authorized,
                                   int width, int height) {
        AnimationRenderer.RasterAsset asset = decodeSource(tenantId, principalId, clip, authorized, "frame");
        BufferedImage source = new BufferedImage(asset.width(), asset.height(), BufferedImage.TYPE_INT_ARGB);
        source.setRGB(0, 0, asset.width(), asset.height(), asset.argbPixels(), 0, asset.width());
        BufferedImage frame = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D graphics = frame.createGraphics();
        try {
            graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                    java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(frame, "png", out)) throw new IOException("PNG encoder unavailable");
        } catch (IOException failure) {
            throw new RenderExecutionFailedException("FRAME_ENCODING_FAILED");
        }
        return out.toByteArray();
    }

    private MediaArtifact exactSource(String tenantId, String principalId, Clip clip) {
        return runtime.artifact(tenantId, principalId, clip.source().artifactId())
                .filter(found -> found.versionId().equals(clip.source().artifactVersionId()))
                .orElseThrow(SourceVersionUnavailableException::new);
    }

    private byte[] readExact(String tenantId, String principalId, MediaArtifact artifact,
                             AuthorizedSource authorized, int maxBytes) {
        if (artifact.sizeBytes() > maxBytes) {
            throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED", "source exceeds the byte ceiling");
        }
        ByteArrayOutputStream staged = new ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.revalidateProjectRenderSourceUse(authorized.authority());
            sourceContentReader.read(tenantId, principalId, artifact.artifactId(), artifact.version(),
                    staged, maxBytes).orElseThrow(SourceVersionUnavailableException::new);
        } catch (IOException failure) {
            LOG.warn("Project render failed reason=SOURCE_READ_IO");
            throw new IllegalStateException("source artifact content could not be read", failure);
        }
        return staged.toByteArray();
    }

    private static void deleteQuietly(java.nio.file.Path directory) {
        if (directory == null) return;
        try (var paths = java.nio.file.Files.walk(directory)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { java.nio.file.Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
            // best effort: the renderer's own private temp directory is already cleaned
        }
    }

    /** Reopens a registered render for its owner; anything that is not this project's render is absent. */
    public Optional<RenderResult> reopen(String tenantId, String principalId, String projectId, String artifactId) {
        projects.project(tenantId, principalId, projectId);
        return runtime.artifact(tenantId, principalId, artifactId)
                .filter(artifact -> RENDER_SCHEMA.equals(artifact.metadata().get("renderSchema"))
                        && projectId.equals(artifact.metadata().get("projectId")))
                .map(artifact -> {
                    Map<String, Object> lineage = new LinkedHashMap<>();
                    for (String key : LINEAGE_KEYS) {
                        if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
                    }
                    return new RenderResult(artifact, lineage, true);
                });
    }

    private AnimationRenderer.RasterAsset decodeSource(String tenantId, String principalId, Clip clip,
                                                        AuthorizedSource authorized, String assetId) {
        MediaArtifact artifact = authorized.artifact();
        String contentType = artifact.contentType().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_SOURCE_TYPES.contains(contentType)) {
            throw new RenderNotSupportedException("SOURCE_FORMAT_NOT_SUPPORTED",
                    "only PNG, GIF and JPEG still-image sources are supported");
        }
        if (artifact.sizeBytes() > MAX_SOURCE_BYTES) {
            throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED", "source image exceeds the byte ceiling");
        }
        ByteArrayOutputStream staged = new ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.revalidateProjectRenderSourceUse(authorized.authority());
            sourceContentReader.read(tenantId, principalId, artifact.artifactId(), artifact.version(),
                    staged, MAX_SOURCE_BYTES).orElseThrow(SourceVersionUnavailableException::new);
        } catch (IOException failure) {
            throw new IllegalStateException("source artifact content could not be read", failure);
        }
        BufferedImage image = boundedDecode(staged.toByteArray());
        int width = image.getWidth();
        int height = image.getHeight();
        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        return new AnimationRenderer.RasterAsset(assetId, width, height, pixels);
    }

    /** Reads dimensions from the header before allocating a raster, so a decompression bomb is refused cheaply. */
    static BufferedImage boundedDecode(byte[] bytes) {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = input == null ? java.util.Collections.emptyIterator()
                    : ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new RenderNotSupportedException("SOURCE_NOT_DECODABLE", "source image is not decodable");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > MAX_SOURCE_DIMENSION || height > MAX_SOURCE_DIMENSION
                        || (long) width * height > AnimationRenderer.MAX_ASSET_PIXELS) {
                    throw new RenderNotSupportedException("RENDER_LIMIT_EXCEEDED",
                            "source image dimensions exceed the decode ceiling");
                }
                BufferedImage image = reader.read(0);
                if (image == null) {
                    throw new RenderNotSupportedException("SOURCE_NOT_DECODABLE", "source image is not decodable");
                }
                return image;
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof RenderNotSupportedException typed) throw typed;
            throw new RenderNotSupportedException("SOURCE_NOT_DECODABLE", "source image is not decodable");
        }
    }

    /** Hard on/off opacity steps at exact frame boundaries; linear easing between adjacent frames is a step. */
    static List<AnimationRenderer.Keyframe> visibility(int start, int end, int frameCount) {
        List<AnimationRenderer.Keyframe> keys = new ArrayList<>(4);
        if (start > 0) keys.add(key(start - 1, 0));
        keys.add(key(start, 1));
        if (end - 1 > start) keys.add(key(end - 1, 1));
        if (end < frameCount) keys.add(key(end, 0));
        return keys;
    }

    private static AnimationRenderer.Keyframe key(int frame, double opacity) {
        return new AnimationRenderer.Keyframe(frame, 0, 0, 1, 1, 0, opacity, AnimationRenderer.Easing.LINEAR);
    }

    /** floor(seconds * fps) using exact rational arithmetic. */
    static int frameFloor(com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime time, int fps) {
        BigInteger[] division = scaled(time, fps);
        return clampFrame(division[0]);
    }

    /** ceil(seconds * fps) using exact rational arithmetic. */
    static int frameCeil(com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime time, int fps) {
        BigInteger[] division = scaled(time, fps);
        BigInteger value = division[1].signum() == 0 ? division[0] : division[0].add(BigInteger.ONE);
        return clampFrame(value);
    }

    private static BigInteger[] scaled(com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime time,
                                       int fps) {
        // seconds = ticks * rateDenominator / rateNumerator
        BigInteger numerator = BigInteger.valueOf(time.ticks()).multiply(BigInteger.valueOf(time.rateDenominator()))
                .multiply(BigInteger.valueOf(fps));
        return numerator.divideAndRemainder(BigInteger.valueOf(time.rateNumerator()));
    }

    private static int clampFrame(BigInteger value) {
        if (value.compareTo(BigInteger.valueOf(AnimationRenderer.MAX_FRAMES + 1L)) > 0) {
            return AnimationRenderer.MAX_FRAMES + 1;
        }
        return value.intValueExact();
    }

    static OutputRegistrar canonicalRegistrar(MediaRuntime runtime) {
        Objects.requireNonNull(runtime, "runtime");
        return new OutputRegistrar() {
            @Override
            public Registered register(RegistrationContext context, UploadRequest request,
                                       String idempotencyKey, byte[] bytes) {
                return register(context, request, idempotencyKey, bytes, () -> { });
            }

            @Override
            public Registered register(RegistrationContext context, UploadRequest request,
                                       String idempotencyKey, byte[] bytes, Runnable beforeCommit) {
                return register(context, request, idempotencyKey, bytes, null, beforeCommit);
            }

            @Override
            public Registered register(RegistrationContext context, UploadRequest request,
                                       String idempotencyKey, byte[] bytes, MediaOperationDeadline deadline,
                                       Runnable beforeCommit) {
                return register(context, request, idempotencyKey, bytes, deadline, () -> { }, beforeCommit);
            }

            @Override
            public Registered register(RegistrationContext context, UploadRequest request,
                                       String idempotencyKey, byte[] bytes, MediaOperationDeadline deadline,
                                       Runnable beforeRegistration, Runnable beforeCommit) {
                Objects.requireNonNull(context, "context");
                Objects.requireNonNull(request, "request");
                Objects.requireNonNull(bytes, "bytes");
                Objects.requireNonNull(beforeCommit, "beforeCommit");
                Objects.requireNonNull(beforeRegistration, "beforeRegistration");
                if (deadline != null) deadline.requireRemainingNanos();
                // Content-addressed outputs may be shared by distinct request-ledger entries. The context remains the
                // authoritative origin correlation and workspace; if metadata declares requestId, it must agree.
                if (!context.tenantId().equals(request.tenantId())
                        || !context.principalId().equals(request.principalId())
                        || (request.metadata().get("requestId") != null
                        && !context.requestId().equals(request.metadata().get("requestId")))) {
                    throw new SecurityException("output request does not match its server-resolved registration context");
                }
                var principal = context.authenticatedPrincipal();
                if (deadline == null) context.authorize(MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE);
                else context.authorize(MediaSharedWorkspaceMembership.BEGIN_UPLOAD_SCOPE, deadline);
                beforeRegistration.run();
                if (deadline != null) deadline.requireRemainingNanos();
                UploadSession session = deadline == null
                        ? runtime.beginUpload(request, idempotencyKey, principal,
                                context.requestId(), context.workspaceId())
                        : runtime.beginUpload(request, idempotencyKey, principal,
                                context.requestId(), context.workspaceId(), deadline);
                requireUploadWorkspace(runtime, context, session.uploadId(), deadline);
                boolean replayed = session.status() == UploadStatus.COMPLETED;
                if (session.status() == UploadStatus.OPEN) {
                    appendBytes(runtime, context, session.uploadId(), bytes, deadline);
                }
                if (deadline == null) context.authorize(MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE);
                else context.authorize(MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE, deadline);
                requireUploadWorkspace(runtime, context, session.uploadId(), deadline);
                beforeCommit.run();
                var artifact = deadline == null ? runtime.completeUpload(principal, session.uploadId())
                        : runtime.completeUpload(principal, session.uploadId(), deadline);
                requireUploadWorkspace(runtime, context, session.uploadId(), deadline);
                if (deadline == null) context.authorize(MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE);
                else context.authorize(MediaSharedWorkspaceMembership.COMPLETE_UPLOAD_SCOPE, deadline);
                var receipt = deadline == null
                        ? runtime.creativeUploadReceipt(context.tenantId(), context.principalId(),
                                context.workspaceId(), idempotencyKey)
                        : runtime.creativeUploadReceipt(context.tenantId(), context.principalId(),
                                context.workspaceId(), idempotencyKey, deadline);
                return new Registered(artifact, replayed, receipt);
            }
        };
    }

    private static void appendBytes(MediaRuntime runtime, String tenantId, String principalId,
                                    String uploadId, byte[] bytes) {
        int chunk = Math.max(1, runtime.config().maximumChunkBytes());
        int index = 0;
        for (int offset = 0; offset < bytes.length; offset += chunk, index++) {
            byte[] part = java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk));
            // Chunks below nextChunkIndex are verified replays; the store refuses divergent bytes.
            runtime.appendChunk(tenantId, principalId, uploadId, index, part);
        }
    }

    private static void appendBytes(MediaRuntime runtime, RegistrationContext context, String uploadId, byte[] bytes) {
        appendBytes(runtime, context, uploadId, bytes, null);
    }

    private static void appendBytes(MediaRuntime runtime, RegistrationContext context, String uploadId, byte[] bytes,
                                    MediaOperationDeadline deadline) {
        int chunk = Math.max(1, runtime.config().maximumChunkBytes());
        int index = 0;
        for (int offset = 0; offset < bytes.length; offset += chunk, index++) {
            if (deadline == null) context.authorize(MediaSharedWorkspaceMembership.APPEND_UPLOAD_CHUNK_SCOPE);
            else context.authorize(MediaSharedWorkspaceMembership.APPEND_UPLOAD_CHUNK_SCOPE, deadline);
            requireUploadWorkspace(runtime, context, uploadId, deadline);
            byte[] part = java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk));
            if (deadline == null) runtime.appendUploadChunk(context.authenticatedPrincipal(), uploadId, index, part);
            else runtime.appendUploadChunk(context.authenticatedPrincipal(), uploadId, index, part, deadline);
        }
    }

    private static void requireUploadWorkspace(MediaRuntime runtime, RegistrationContext context, String uploadId) {
        requireUploadWorkspace(runtime, context, uploadId, null);
    }

    private static void requireUploadWorkspace(MediaRuntime runtime, RegistrationContext context, String uploadId,
                                               MediaOperationDeadline deadline) {
        String persisted = (deadline == null ? runtime.uploadWorkspaceId(context.tenantId(), context.principalId(), uploadId)
                : runtime.uploadWorkspaceId(context.tenantId(), context.principalId(), uploadId, deadline))
                .orElseThrow(() -> new SecurityException("output upload has no persisted workspace attribution"));
        if (!context.workspaceId().equals(persisted)) {
            throw new SecurityException("output upload workspace differs from its original authorized target");
        }
    }

    private static String boundedId(String value, String name) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException(name + " must be a 1-128 character opaque id");
        }
        return value;
    }

    static String sha256Hex(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
