package com.ghatana.media.launcher;

import com.ghatana.media.production.animation.AnimationRenderer;
import com.ghatana.media.production.animation.AnimationRenderer.RasterAsset;
import com.ghatana.media.production.AnimationSpecCompiler;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectNotFoundException;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeInputVersionRef;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Stream;

/**
 * DEV_ONLY deterministic 2D animation render (J-12 {@code media.dev.outcome-two-dimensional-animation}): a typed
 * animation spec (keyframed shapes with the renderer's four easing curves, seeded particle fields and optional image
 * assets) is rendered by the verified {@link AnimationRenderer} into PNG frames and encoded by the real FFmpeg into
 * an H.264 MP4. Two NEW immutable artifacts are registered: the MP4 and a frame manifest (per-frame exact PTS, PNG and
 * decoded-pixel digests, the digest of the whole frame set, the verified encode and the rights decision per asset).
 *
 * <p><b>Determinism.</b> The renderer is deterministic (no antialiasing, seeded particles, exact-rational story time),
 * so identical specs yield identical frame digests before encoding, in one process, across processes and across a
 * launcher restart. The encode is single-threaded and bit-exact, with the request id in the container comment so two
 * requests never share bytes (the store refuses a second artifact with identical bytes in a tenant).</p>
 *
 * <p><b>Verification before registration.</b> The MP4 is re-probed with ffprobe: codec, pixel format, geometry, exact
 * frame count, average frame rate as the exact rational, track time base and every frame's PTS (exact integer ticks).
 * Any disagreement registers nothing.</p>
 *
 * <p><b>Rights.</b> Every image asset must resolve ADMITTED for {@link Scope#PROCESSING} on every call, a replay
 * included; a missing or revoked statement is a typed 403 and nothing is read, rendered or registered. The durable
 * request ledger maps a requestId to its outputs: the same fingerprint replays them, a different body is 409, and a
 * run killed mid-render is UNKNOWN until a retry (or a takeover after a launcher restart) completes it exactly once.</p>
 */
final class MediaDevAnimationRuntime {
    static final String SCHEMA = "media.dev.animation-render.v1";
    static final String MANIFEST_SCHEMA = "media.dev.animation-manifest.v1";
    static final String KIND_VIDEO = "ANIMATION_RENDER_VIDEO";
    static final String KIND_MANIFEST = "ANIMATION_RENDER_MANIFEST";
    static final String LANE = "animation.render";
    static final String COMPOSITED_VIDEO_OPERATION =
            "media.operation.capability.media-animation-output-output-composited-video";
    static final String COMPOSITED_VIDEO_LANE = "animation.composited-video.v1";
    static final String COMPOSITED_VIDEO_PROFILE_ID = "media.dev.animation.j12-h264-320x180-24fps-48f";
    static final String COMPOSITED_VIDEO_PROFILE_VERSION = "1";
    static final String COMPOSITED_VIDEO_PROFILE_ID_ENV = "MEDIA_ANIMATION_OUTPUT_PROFILE_ID";
    static final String COMPOSITED_VIDEO_PROFILE_VERSION_ENV = "MEDIA_ANIMATION_OUTPUT_PROFILE_VERSION";
    static final int DEFAULT_CRF = 14;
    static final int MIN_CRF = 10;
    static final int MAX_CRF = 30;
    static final long MAX_OUTPUT_BYTES = 64L * 1024 * 1024;
    static final int MAX_ASSET_BYTES = 2 * 1024 * 1024;
    static final long MAX_ASSET_PIXELS = 1_048_576L;
    static final int MAX_DOCUMENT_BYTES = 4 * 1024 * 1024;
    static final String COLOR_MATRIX = "bt709";
    private static final Duration ENCODE_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(60);
    private static final java.util.regex.Pattern FRAME_DIGEST = java.util.regex.Pattern.compile("[0-9a-f]{64}");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final List<String> LINEAGE_KEYS = List.of("animationSchema", "scope", "kind", "requestId", "specSha256",
            "frameSetSha256", "frameCount", "width", "height", "fps", "sources", "parent", "siblings", "encoder",
            "rightsDecision", "resultSha256", "claims", "operationRef", "executionLane", "operationBinding",
            "canonicalJobId");

    static {
        // The renderer uses java.awt only for off-screen rasters; never touch a display.
        System.setProperty("java.awt.headless", "true");
    }

    /** A typed refusal with an HTTP status; carries no request content or process output. */
    static final class AnimationRefusedException extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, Object> details;

        AnimationRefusedException(int status, String code, String message, Map<String, Object> details) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.details = details;
        }

        int status() { return status; }
        String code() { return code; }
        Map<String, Object> details() { return details; }
    }

    /** The FFmpeg run did not finish (killed, timed out): the outcome is UNKNOWN and nothing was registered. */
    static final class AnimationOutcomeUnknownException extends RuntimeException {
        AnimationOutcomeUnknownException(String phase) {
            super("the " + phase + " process did not finish; the outcome is unknown", null, false, false);
        }
    }

    static final class AnimationCancelledException extends RuntimeException {
        AnimationCancelledException() {
            super("the animation render was cancelled before artifact registration", null, false, false);
        }
    }

    static final class AnimationRequestReusedException extends IllegalStateException {
        AnimationRequestReusedException() { super("animation requestId was already used for a different request"); }
    }

    static final class AnimationRegistrationFailedException extends IllegalStateException {
        AnimationRegistrationFailedException(Throwable cause) {
            super("animation output could not be registered as an immutable artifact", cause);
        }
    }

    /**
     * {@code anchor} (optional) names the exact artifact version whose own rights statement stands for the authored,
     * procedural content of this render (for example the storyboard version that authored the spec). It is recorded as
     * the first {@code source}/{@code parent} of the video so downstream rights checks and erasure follow it; it never
     * replaces the PROCESSING check of any image asset.
     */
    record RenderRequest(String requestId, Object spec, int crf, MediaArtifact anchor, OperationBinding operation) {
        RenderRequest(String requestId, Object spec, int crf) {
            this(requestId, spec, crf, null, null);
        }

        RenderRequest(String requestId, Object spec, int crf, MediaArtifact anchor) {
            this(requestId, spec, crf, anchor, null);
        }

        RenderRequest {
            requestId = MediaDevDubSupport.boundedId(requestId, "requestId");
            if (crf < MIN_CRF || crf > MAX_CRF) {
                throw MediaDevAnimationSpec.invalid("$.encoder.crf", "crf must be within [" + MIN_CRF + ", " + MAX_CRF + "]");
            }
        }
    }

    /** Exact project/input/profile correspondence for the DEV_ONLY P1 composited-video operation. */
    record OperationBinding(String projectId, String projectRevisionId, String sceneArtifactId,
                            String sceneVersionId, String sceneSha256, String profileId, String profileVersion,
                            String profileConfigurationDigest, String canonicalJobId) {
        OperationBinding {
            projectId = MediaDevDubSupport.boundedId(projectId, "projectId");
            projectRevisionId = MediaDevDubSupport.boundedId(projectRevisionId, "projectRevisionId");
            sceneArtifactId = MediaDevDubSupport.boundedId(sceneArtifactId, "sceneArtifactId");
            sceneVersionId = MediaDevDubSupport.boundedId(sceneVersionId, "sceneVersionId");
            if (sceneSha256 == null || !sceneSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("sceneSha256 must be a lowercase SHA-256 digest");
            }
            profileId = MediaDevDubSupport.boundedId(profileId, "profileId");
            profileVersion = MediaDevDubSupport.boundedId(profileVersion, "profileVersion");
            if (profileConfigurationDigest == null
                    || !profileConfigurationDigest.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalArgumentException("profileConfigurationDigest must be sha256:<64 lowercase hex>");
            }
            canonicalJobId = MediaDevDubSupport.boundedId(canonicalJobId, "canonicalJobId");
        }

        Map<String, Object> lineage() {
            return Map.of("operationRef", COMPOSITED_VIDEO_OPERATION,
                    "executionLane", COMPOSITED_VIDEO_LANE,
                    "project", Map.of("projectId", projectId, "revisionId", projectRevisionId),
                    "scene", Map.of("artifactId", sceneArtifactId, "versionId", sceneVersionId,
                            "sha256", sceneSha256),
                    "profile", Map.of("profileId", profileId, "profileVersion", profileVersion,
                            "configurationDigest", profileConfigurationDigest));
        }
    }

    record VersionedScene(MediaArtifact artifact, Object spec) { }

    /** Both registered artifacts of one render plus the manifest read back from the stored manifest artifact. */
    record Render(MediaArtifact video, MediaArtifact manifest, Map<String, Object> manifestDocument,
                  Map<String, Object> videoLineage, boolean replayed) implements MediaDevRenderAdmission.ReplayAware {
        @Override public boolean replayedResult() { return replayed; }
    }

    private record ResolvedAsset(MediaDevAnimationSpec.AssetRef ref, MediaArtifact artifact, Resolution resolution) { }

    private final MediaRuntime runtime;
    private final Path ffmpeg;
    private final Path ffprobe;
    private final RightsConsentResolver rights;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final MediaDevRequestLedger ledger;
    private final MediaDevProjectTimelineRuntime projects;
    private final String outputProfileId;
    private final String outputProfileVersion;
    private final ConcurrentMap<String, MediaDevRenderCancellation> inFlight = new ConcurrentHashMap<>();
    private volatile String ffmpegVersion;
    private volatile String ffprobeVersion;

    MediaDevAnimationRuntime(MediaRuntime runtime, Path ffmpeg, Path ffprobe, RightsConsentResolver rights,
                             MediaDevProjectRenderRuntime.OutputRegistrar registrar, MediaDevRequestLedger ledger) {
        this(runtime, ffmpeg, ffprobe, rights, registrar, ledger, null);
    }

    MediaDevAnimationRuntime(MediaRuntime runtime, Path ffmpeg, Path ffprobe, RightsConsentResolver rights,
                             MediaDevProjectRenderRuntime.OutputRegistrar registrar, MediaDevRequestLedger ledger,
                             MediaDevProjectTimelineRuntime projects) {
        this(runtime, ffmpeg, ffprobe, rights, registrar, ledger, projects,
                COMPOSITED_VIDEO_PROFILE_ID, COMPOSITED_VIDEO_PROFILE_VERSION);
    }

    MediaDevAnimationRuntime(MediaRuntime runtime, Path ffmpeg, Path ffprobe, RightsConsentResolver rights,
                             MediaDevProjectRenderRuntime.OutputRegistrar registrar, MediaDevRequestLedger ledger,
                             MediaDevProjectTimelineRuntime projects, String outputProfileId,
                             String outputProfileVersion) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        if (ffmpeg == null || ffprobe == null || !ffmpeg.isAbsolute() || !ffprobe.isAbsolute()) {
            throw new IllegalArgumentException("ffmpeg and ffprobe must be absolute paths");
        }
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.rights = rights == null ? RightsConsentResolver.unavailable() : rights;
        this.registrar = Objects.requireNonNull(registrar, "registrar");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.projects = projects;
        this.outputProfileId = MediaDevDubSupport.boundedId(outputProfileId, "outputProfileId");
        this.outputProfileVersion = MediaDevDubSupport.boundedId(outputProfileVersion, "outputProfileVersion");
    }

    /** Null when no absolute FFmpeg and FFprobe pair is configured; tools are never resolved through PATH. */
    static MediaDevAnimationRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                            RightsConsentResolver rights, MediaDevRequestLedger ledger) {
        return compose(runtime, environment, rights, ledger, null);
    }

    static MediaDevAnimationRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                            RightsConsentResolver rights, MediaDevRequestLedger ledger,
                                            MediaDevProjectTimelineRuntime projects) {
        String ffmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        String ffprobe = environment.get(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        if (ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank()) return null;
        return new MediaDevAnimationRuntime(runtime, Path.of(ffmpeg), Path.of(ffprobe), rights,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), ledger, projects,
                environment.getOrDefault(COMPOSITED_VIDEO_PROFILE_ID_ENV, COMPOSITED_VIDEO_PROFILE_ID),
                environment.getOrDefault(COMPOSITED_VIDEO_PROFILE_VERSION_ENV, COMPOSITED_VIDEO_PROFILE_VERSION));
    }

    String outputProfileId() { return outputProfileId; }
    String outputProfileVersion() { return outputProfileVersion; }

    boolean supportsOutputProfile(String profileId, String profileVersion) {
        return outputProfileId.equals(profileId) && outputProfileVersion.equals(profileVersion)
                && COMPOSITED_VIDEO_PROFILE_ID.equals(outputProfileId)
                && COMPOSITED_VIDEO_PROFILE_VERSION.equals(outputProfileVersion);
    }

    int outputProfileCrf() { return ((Number) outputProfileConfiguration().get("crf")).intValue(); }

    /** The exact profile configuration hashed into the accepted job and consumed by renderer/probe checks. */
    Map<String, Object> outputProfileConfiguration() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("profileId", outputProfileId);
        config.put("profileVersion", outputProfileVersion);
        config.put("width", 320);
        config.put("height", 180);
        config.put("frameCount", 48);
        config.put("fpsNumerator", 24);
        config.put("fpsDenominator", 1);
        config.put("codec", "h264");
        config.put("encoder", "libx264");
        config.put("container", "mp4");
        config.put("pixelFormat", "yuv420p");
        config.put("colorMatrix", COLOR_MATRIX);
        config.put("range", "tv");
        config.put("crf", DEFAULT_CRF);
        config.put("ffmpegVersion", ffmpegVersion());
        config.put("ffprobeVersion", ffprobeVersion());
        return Map.copyOf(config);
    }

    /** Current source admission for an already registered scene and its exact image versions. */
    List<CreativeInputVersionRef> preflightCanonicalInputs(
            MediaDevProjectRenderRuntime.RegistrationContext context, VersionedScene scene) {
        admit(context.tenantId(), scene.artifact(), "$.input1.payload");
        MediaDevAnimationSpec.Parsed parsed = MediaDevAnimationSpec.parse(scene.spec());
        List<ResolvedAsset> assets = resolveAssets(context, context.tenantId(), context.principalId(), parsed,
                new MediaDevRenderCancellation());
        List<CreativeInputVersionRef> inputs = new ArrayList<>();
        inputs.add(new CreativeInputVersionRef("scene", "versioned-animation-scene", scene.artifact().artifactId(),
                scene.artifact().versionId(), "sha256:" + scene.artifact().sha256(), scene.artifact().contentType(), ""));
        for (ResolvedAsset asset : assets) {
            inputs.add(new CreativeInputVersionRef("asset-" + asset.ref().id(), "source-image-artifact",
                    asset.artifact().artifactId(), asset.artifact().versionId(), "sha256:" + asset.artifact().sha256(),
                    asset.artifact().contentType(), ""));
        }
        return List.copyOf(inputs);
    }

    /** Resolves an immutable JSON scene only after exact workspace and current PROCESSING checks. */
    VersionedScene readVersionedScene(MediaDevProjectRenderRuntime.RegistrationContext context,
                                      String artifactId, String versionId, String declaredMediaType,
                                      Long declaredByteLength) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        MediaArtifact artifact = runtime.artifact(context.tenantId(), context.principalId(), artifactId)
                .filter(found -> found.versionId().equals(versionId))
                .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        requireSourceWorkspace(context, artifact);
        if (!"application/json".equalsIgnoreCase(artifact.contentType())) {
            throw new AnimationRefusedException(422, "ANIMATION_SCENE_MEDIA_TYPE_UNSUPPORTED",
                    "the exact animation scene artifact must be application/json", Map.of());
        }
        if (declaredMediaType != null && !declaredMediaType.equalsIgnoreCase(artifact.contentType())) {
            throw new AnimationRefusedException(409, "ANIMATION_SCENE_REFERENCE_MISMATCH",
                    "declared scene media type does not match the exact registered artifact version", Map.of());
        }
        if (declaredByteLength != null && declaredByteLength.longValue() != artifact.sizeBytes()) {
            throw new AnimationRefusedException(409, "ANIMATION_SCENE_REFERENCE_MISMATCH",
                    "declared scene byte length does not match the exact registered artifact version", Map.of());
        }
        if (artifact.sizeBytes() > MAX_DOCUMENT_BYTES) {
            throw new AnimationRefusedException(422, "ANIMATION_SCENE_TOO_LARGE",
                    "the animation scene exceeds the byte ceiling", Map.of());
        }
        admit(context.tenantId(), artifact, "$.input1.payload");
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) artifact.sizeBytes());
        try {
            runtime.copyArtifactContent(context.tenantId(), context.principalId(), artifact.artifactId(),
                    artifact.version(), content, MAX_DOCUMENT_BYTES)
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            byte[] bytes = content.toByteArray();
            if (bytes.length != artifact.sizeBytes()
                    || !artifact.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
                throw new IOException("scene bytes do not match the exact registered artifact digest");
            }
            return new VersionedScene(artifact,
                    JSON.readValue(bytes, new TypeReference<LinkedHashMap<String, Object>>() { }));
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof MediaDevProjectRenderRuntime.SourceVersionUnavailableException missing) throw missing;
            if (unreadable instanceof AnimationRefusedException refused) throw refused;
            throw new AnimationRefusedException(422, "ANIMATION_SCENE_INVALID",
                    "the exact scene artifact is not readable as bounded JSON", Map.of());
        }
    }

    /** Requires the exact current owner project revision to contain this exact immutable scene version. */
    void requireProjectSceneBinding(MediaDevProjectRenderRuntime.RegistrationContext context, String projectId,
                                    String revisionId, String artifactId, String versionId) {
        if (projects == null) {
            throw new AnimationRefusedException(503, "ANIMATION_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the DEV_ONLY project revision authority is unavailable", Map.of());
        }
        try {
            Project project = projects.project(context.tenantId(), context.principalId(), projectId);
            if (!project.workspaceId().equals(context.workspaceId())
                    || !project.ownerPrincipalId().equals(context.principalId())) {
                throw new ProjectNotFoundException();
            }
            if (!project.headRevisionId().equals(revisionId)) {
                throw new AnimationRefusedException(409, "ANIMATION_PROJECT_REVISION_STALE",
                        "the selected project revision is no longer the current head", Map.of());
            }
            Revision revision = projects.revision(context.tenantId(), context.principalId(), projectId, revisionId);
            boolean exactSceneInRevision = revision.timelines().stream()
                    .flatMap(timeline -> timeline.graph().clips().stream())
                    .anyMatch(clip -> new SourceVersion(artifactId, versionId).equals(clip.source()));
            if (!revision.projectId().equals(projectId) || !revision.revisionId().equals(revisionId)
                    || !exactSceneInRevision) {
                throw new AnimationRefusedException(409, "ANIMATION_SCENE_NOT_IN_PROJECT_REVISION",
                        "the exact scene version is not bound by the selected project revision", Map.of());
            }
        } catch (ProjectNotFoundException missing) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        } catch (AnimationRefusedException refusal) {
            throw refusal;
        } catch (RuntimeException unavailable) {
            throw new AnimationRefusedException(503, "ANIMATION_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the exact project revision could not be confirmed", Map.of());
        }
    }

    Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", "DEV_ONLY");
        out.put("ready", true);
        out.put("specSchema", MediaDevAnimationSpec.SCHEMA);
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("minSide", MediaDevAnimationSpec.MIN_SIDE);
        limits.put("maxWidth", MediaDevAnimationSpec.MAX_WIDTH);
        limits.put("maxHeight", MediaDevAnimationSpec.MAX_HEIGHT);
        limits.put("maxFrames", MediaDevAnimationSpec.MAX_FRAMES);
        limits.put("maxFramesPerSecond", MediaDevAnimationSpec.MAX_FPS);
        limits.put("maxAnimationPixels", MediaDevAnimationSpec.MAX_ANIMATION_PIXELS);
        limits.put("maxShapes", MediaDevAnimationSpec.MAX_SHAPES);
        limits.put("maxAssets", MediaDevAnimationSpec.MAX_ASSETS);
        limits.put("maxKeyframesPerShape", MediaDevAnimationSpec.MAX_KEYFRAMES_PER_SHAPE);
        limits.put("maxParticleFields", MediaDevAnimationSpec.MAX_PARTICLE_FIELDS);
        limits.put("maxParticlesPerField", AnimationRenderer.MAX_PARTICLES_PER_FIELD);
        limits.put("maxParticleDraws", MediaDevAnimationSpec.MAX_PARTICLE_DRAWS);
        limits.put("maxAssetBytes", MAX_ASSET_BYTES);
        limits.put("maxAssetPixels", MAX_ASSET_PIXELS);
        limits.put("maxOutputBytes", MAX_OUTPUT_BYTES);
        out.put("limits", limits);
        out.put("primitives", List.of("RECTANGLE", "ELLIPSE", "LINE", "RASTER_ASSET"));
        out.put("easings", List.of("LINEAR", "EASE_IN", "EASE_OUT", "EASE_IN_OUT"));
        out.put("text", "NOT_SUPPORTED");
        Map<String, Object> encoderStatus = new LinkedHashMap<>(outputProfileConfiguration());
        encoderStatus.put("defaultCrf", DEFAULT_CRF);
        encoderStatus.put("minCrf", MIN_CRF);
        encoderStatus.put("maxCrf", MAX_CRF);
        out.put("encoder", Map.copyOf(encoderStatus));
        out.put("compositedVideoOperation", Map.of("operationRef", COMPOSITED_VIDEO_OPERATION,
                "scope", "DEV_ONLY", "profileId", outputProfileId,
                "profileVersion", outputProfileVersion,
                "profile", outputProfileConfiguration(),
                "implementationState", "UNKNOWN", "qualificationState", "NOT_EVALUATED",
                "runtimeAvailability", "UNKNOWN"));
        out.put("rightsAuthority", Map.of("resolverId", rights.resolverId(), "ready", rights.ready(),
                "scope", Scope.PROCESSING.name(), "appliesTo", "image assets"));
        return out;
    }

    // ------------------------------------------------------------------ read

    /** Reopens a render from its manifest artifact id; empty when it is not visible to this tenant and owner. */
    Optional<Render> reopen(String tenantId, String principalId, String manifestArtifactId) {
        Optional<MediaArtifact> manifest = runtime.artifact(tenantId, principalId, manifestArtifactId)
                .filter(artifact -> SCHEMA.equals(artifact.metadata().get("animationSchema"))
                        && KIND_MANIFEST.equals(artifact.metadata().get("kind")));
        if (manifest.isEmpty()) return Optional.empty();
        if (!(manifest.get().metadata().get("siblings") instanceof Map<?, ?> siblings)
                || !(siblings.get("video") instanceof Map<?, ?> videoRef)
                || !(videoRef.get("artifactId") instanceof String videoId)
                || !(videoRef.get("artifactVersionId") instanceof String videoVersion)) return Optional.empty();
        Optional<MediaArtifact> video = runtime.artifact(tenantId, principalId, videoId)
                .filter(artifact -> artifact.versionId().equals(videoVersion)
                        && KIND_VIDEO.equals(artifact.metadata().get("kind")));
        if (video.isEmpty()) return Optional.empty();
        Map<String, Object> document = readManifest(tenantId, principalId, manifest.get());
        if (document == null || !MANIFEST_SCHEMA.equals(document.get("schema"))
                || !MediaDevDubSupport.ref(video.get()).equals(document.get("video"))
                || !MediaDevDubSupport.ref(video.get()).equals(videoRef)
                || !matchesTimeline(document, manifest.get().metadata(), video.get().metadata())) {
            throw new AnimationRefusedException(422, "ANIMATION_MANIFEST_INVALID",
                    "the stored manifest does not bind the exact video and timeline", Map.of());
        }
        return Optional.of(new Render(video.get(), manifest.get(), document, lineageOf(video.get()), true));
    }

    Optional<MediaArtifact> reopenCompositedVideo(String tenantId, String principalId, String canonicalJobId,
                                                  String artifactId, String versionId) {
        return runtime.artifact(tenantId, principalId, new MediaArtifactVersionReference(artifactId, versionId))
                .filter(artifact -> SCHEMA.equals(artifact.metadata().get("animationSchema"))
                        && KIND_VIDEO.equals(artifact.metadata().get("kind"))
                        && COMPOSITED_VIDEO_OPERATION.equals(artifact.metadata().get("operationRef"))
                        && COMPOSITED_VIDEO_LANE.equals(artifact.metadata().get("executionLane"))
                        && canonicalJobId.equals(artifact.metadata().get("canonicalJobId"))
                        && artifact.metadata().get("operationBinding") instanceof Map<?, ?> binding
                        && binding.get("scene") instanceof Map<?, ?>
                        && binding.get("project") instanceof Map<?, ?>
                        && binding.get("profile") instanceof Map<?, ?>);
    }

    private static boolean matchesTimeline(Map<String, Object> document, Map<String, Object> manifest,
                                           Map<String, Object> video) {
        for (String key : List.of("requestId", "specSha256", "frameSetSha256")) {
            if (!(document.get(key) instanceof String value) || value.isBlank()
                    || !value.equals(manifest.get(key)) || !value.equals(video.get(key))) return false;
        }
        if (!(document.get("profile") instanceof Map<?, ?> profile)
                || !(video.get("fps") instanceof Map<?, ?> fps) || !fps.equals(manifest.get("fps"))
                || !Objects.equals(profile.get("fpsNumerator"), fps.get("numerator"))
                || !Objects.equals(profile.get("fpsDenominator"), fps.get("denominator"))) return false;
        for (String key : List.of("width", "height", "frameCount")) {
            if (!(profile.get(key) instanceof Number value)
                    || !value.equals(manifest.get(key)) || !value.equals(video.get(key))) return false;
        }
        return matchesFrameManifest(document, profile);
    }

    static boolean matchesFrameManifest(Map<String, Object> document, Map<?, ?> profile) {
        if (!(document.get("frames") instanceof List<?> frames)
                || !(profile.get("frameCount") instanceof Integer count)
                || count < 1 || count > MediaDevAnimationSpec.MAX_FRAMES || frames.size() != count
                || !(profile.get("fpsNumerator") instanceof Integer numerator)
                || !(profile.get("fpsDenominator") instanceof Integer denominator)
                || denominator < 1 || denominator > 10_000 || numerator < denominator
                || numerator > (long) MediaDevAnimationSpec.MAX_FPS * denominator) {
            return false;
        }
        long ticksPerFrame = timescale(numerator) / numerator * denominator;
        StringBuilder frameSet = new StringBuilder();
        for (int index = 0; index < frames.size(); index++) {
            if (!(frames.get(index) instanceof Map<?, ?> row) || !Integer.valueOf(index).equals(row.get("index"))
                    || !(row.get("ptsTicks") instanceof Number pts)
                    || !(pts instanceof Integer || pts instanceof Long) || pts.longValue() != index * ticksPerFrame
                    || !(row.get("pngSha256") instanceof String png) || !FRAME_DIGEST.matcher(png).matches()
                    || !(row.get("pixelSha256") instanceof String pixel) || !FRAME_DIGEST.matcher(pixel).matches()) {
                return false;
            }
            appendFrameDigest(frameSet, index, png, pixel);
        }
        return MediaDevProjectRenderRuntime.sha256Hex(frameSet.toString()).equals(document.get("frameSetSha256"));
    }

    private static void appendFrameDigest(StringBuilder frameSet, int index, String png, String pixel) {
        frameSet.append(index).append(':').append(png).append(':').append(pixel).append('\n');
    }

    private Map<String, Object> readManifest(String tenantId, String principalId, MediaArtifact manifest) {
        if (manifest.sizeBytes() > MAX_DOCUMENT_BYTES) {
            throw new AnimationRefusedException(422, "ANIMATION_MANIFEST_TOO_LARGE", "the manifest exceeds the byte ceiling",
                    Map.of());
        }
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) Math.max(1, manifest.sizeBytes()));
        try {
            runtime.copyArtifactContent(tenantId, principalId, manifest.artifactId(), manifest.version(), content,
                    MAX_DOCUMENT_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            byte[] bytes = content.toByteArray();
            if (bytes.length != manifest.sizeBytes()
                    || !manifest.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
                throw new IOException("animation manifest content does not match its registered artifact");
            }
            return JSON.readValue(bytes, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof MediaDevProjectRenderRuntime.SourceVersionUnavailableException missing) throw missing;
            throw new AnimationRefusedException(422, "ANIMATION_MANIFEST_INVALID",
                    "the stored manifest is not a readable JSON document", Map.of());
        }
    }

    private static Map<String, Object> lineageOf(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        for (String key : LINEAGE_KEYS) {
            if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
        }
        return lineage;
    }

    // ------------------------------------------------------------------ render

    Render render(String tenantId, String principalId, RenderRequest request) {
        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                "animation rendering requires a server-resolved producer and output registration context");
    }

    Render render(MediaDevProjectRenderRuntime.RegistrationContext context, RenderRequest request) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(request, "request");
        if (!context.requestId().equals(request.requestId())) {
            throw new SecurityException("animation request does not match its server-resolved registration context");
        }
        String lane = request.operation() == null ? LANE : COMPOSITED_VIDEO_LANE;
        String key = requestKey(context.tenantId(), context.principalId(), context.workspaceId(), lane, request.requestId());
        MediaDevRenderCancellation cancellation = inFlight.computeIfAbsent(key, ignored -> new MediaDevRenderCancellation());
        try {
            return render(context, context.tenantId(), context.principalId(), request, cancellation);
        } finally {
            inFlight.remove(key, cancellation);
        }
    }

    private Render render(MediaDevProjectRenderRuntime.RegistrationContext context,
                          String tenantId, String principalId, RenderRequest request,
                          MediaDevRenderCancellation cancellation) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(request, "request");
        // Parse and budget first: an invalid or over-budget spec costs no permit, no lookup and no rights call.
        MediaDevAnimationSpec.Parsed parsed = MediaDevAnimationSpec.parse(request.spec());
        if (request.operation() != null) {
            if (request.anchor() == null) throw new IllegalArgumentException("canonical animation operation requires its exact scene artifact");
            requireProfileBounds(parsed, request.crf());
            OperationBinding binding = request.operation();
            requireProjectSceneBinding(context, binding.projectId(), binding.projectRevisionId(),
                    binding.sceneArtifactId(), binding.sceneVersionId());
            if (!binding.sceneArtifactId().equals(request.anchor().artifactId())
                    || !binding.sceneVersionId().equals(request.anchor().versionId())
                    || !binding.sceneSha256().equals(request.anchor().sha256())) {
                throw new AnimationRefusedException(409, "ANIMATION_SCENE_REFERENCE_MISMATCH",
                        "the operation input does not match its exact registered scene version", Map.of());
            }
        }
        requireNotCancelled(cancellation);
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "animation_render", tenantId,
                () -> renderAdmitted(context, tenantId, principalId, request, parsed, cancellation));
    }

    private Render renderAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, RenderRequest request,
                                  MediaDevAnimationSpec.Parsed parsed, MediaDevRenderCancellation cancellation) {
        requireNotCancelled(cancellation);
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        String lane = request.operation() == null ? LANE : COMPOSITED_VIDEO_LANE;
        Resolution anchorResolution = null;
        if (request.operation() != null) {
            OperationBinding binding = request.operation();
            requireProjectSceneBinding(context, binding.projectId(), binding.projectRevisionId(),
                    binding.sceneArtifactId(), binding.sceneVersionId());
            anchorResolution = admit(tenantId, request.anchor(), "$.input1.payload");
        }
        List<ResolvedAsset> assets = resolveAssets(context, tenantId, principalId, parsed, cancellation);
        String specJson = canonicalJson(parsed.canonical());
        String specSha = MediaDevProjectRenderRuntime.sha256Hex(specJson);
        final Resolution sourceAnchorResolution = anchorResolution;
        if (request.operation() != null) {
            // The canonical Media job owns request identity and replay. Registration idempotency remains the
            // artifact commit receipt if a launcher exits between output registration and job completion.
            return produce(context, tenantId, principalId, request, parsed, specSha, assets,
                    sourceAnchorResolution, cancellation);
        }
        StringBuilder assetDigests = new StringBuilder();
        for (ResolvedAsset asset : assets) {
            assetDigests.append(asset.ref().id()).append('=').append(asset.artifact().artifactId()).append('@')
                    .append(asset.artifact().versionId()).append(';');
        }
        String fingerprint = request.anchor() == null
                ? MediaDevRequestLedger.fingerprint("media.dev.animation.render.v1", specSha, request.crf(),
                        assetDigests.toString())
                : MediaDevRequestLedger.fingerprint("media.dev.animation.render.v1", specSha, request.crf(),
                        assetDigests.toString(), request.anchor().artifactId() + "@" + request.anchor().versionId(),
                        request.anchor().sha256());
        final String requestFingerprint = fingerprint;
        return ledger.run(tenantId, principalId, lane, request.requestId(), requestFingerprint,
                outputs -> replay(context, tenantId, principalId, request.requestId(), specSha, lane,
                        request.operation(), outputs),
                () -> produce(context, tenantId, principalId, request, parsed, specSha, assets,
                        sourceAnchorResolution, cancellation),
                render -> List.of(
                        new OutputRef("manifest", render.manifest().artifactId(), render.manifest().versionId()),
                        new OutputRef("video", render.video().artifactId(), render.video().versionId())),
                AnimationRequestReusedException::new);
    }

    /** Cancels only this principal's render and only before immutable output registration begins. */
    MediaDevRenderCancellation.CancelResult cancel(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                   String requestId) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        MediaDevRenderCancellation cancellation = inFlight.get(requestKey(context.tenantId(), context.principalId(),
                context.workspaceId(), LANE, requestId));
        return cancellation == null ? null : cancellation.cancel();
    }

    private static String requestKey(String tenantId, String principalId, String workspaceId, String lane, String requestId) {
        return tenantId + "\u0000" + principalId + "\u0000" + workspaceId + "\u0000" + lane + "\u0000" + requestId;
    }

    private static void requireNotCancelled(MediaDevRenderCancellation cancellation) {
        if (cancellation.isCancelled()) throw new AnimationCancelledException();
    }

    private void requireProfileBounds(MediaDevAnimationSpec.Parsed parsed, int crf) {
        Map<String, Object> profile = outputProfileConfiguration();
        if (!supportsOutputProfile(outputProfileId, outputProfileVersion)
                || parsed.width() != ((Number) profile.get("width")).intValue()
                || parsed.height() != ((Number) profile.get("height")).intValue()
                || parsed.frameCount() != ((Number) profile.get("frameCount")).intValue()
                || parsed.fpsNumerator() != ((Number) profile.get("fpsNumerator")).intValue()
                || parsed.fpsDenominator() != ((Number) profile.get("fpsDenominator")).intValue()
                || crf != ((Number) profile.get("crf")).intValue()) {
            throw new AnimationRefusedException(422, "ANIMATION_PROFILE_UNSUPPORTED",
                    "the selected DEV_ONLY profile requires 320x180, 48 frames at 24/1 fps, H.264 CRF 14", Map.of());
        }
    }

    private Render replay(MediaDevProjectRenderRuntime.RegistrationContext context,
                          String tenantId, String principalId, String requestId, String specSha,
                          String lane, OperationBinding operation, List<OutputRef> outputs) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        if (outputs.size() != 2 || !"manifest".equals(outputs.getFirst().role())
                || !"video".equals(outputs.get(1).role())) {
            throw MediaDevRequestLedger.outputUnavailable(lane);
        }
        requireReplayWorkspace(context, tenantId, principalId, outputs);
        OutputRef ref = outputs.getFirst();
        return reopen(tenantId, principalId, ref.artifactId())
                .filter(found -> MediaDevRequestLedger.matchesOutput(found.manifest(), ref)
                        && MediaDevRequestLedger.matchesOutput(found.video(), outputs.get(1))
                        && requestId.equals(found.manifestDocument().get("requestId"))
                        && specSha.equals(found.manifestDocument().get("specSha256"))
                        && (operation == null || (operation.lineage().equals(found.manifestDocument().get("operationBinding"))
                        && operation.lineage().equals(found.videoLineage().get("operationBinding"))
                        && operation.canonicalJobId().equals(found.manifestDocument().get("canonicalJobId"))
                        && operation.canonicalJobId().equals(found.videoLineage().get("canonicalJobId")))))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(lane));
    }

    private void requireReplayWorkspace(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        String tenantId, String principalId, List<OutputRef> outputs) {
        for (OutputRef ref : outputs) {
            final MediaArtifact artifact;
            try {
                artifact = runtime.artifact(tenantId, principalId, ref.artifactId())
                        .filter(found -> ref.versionId().equals(found.versionId())).orElse(null);
            } catch (RuntimeException unavailable) {
                throw new AnimationRefusedException(503, "ANIMATION_WORKSPACE_AUTHORITY_UNAVAILABLE",
                        "the exact animation output workspace could not be confirmed", Map.of());
            }
            if (artifact == null) throw MediaDevRequestLedger.outputUnavailable(LANE);
            final String workspaceId;
            try {
                workspaceId = runtime.artifactWorkspaceId(tenantId, principalId, artifact.artifactId(),
                        artifact.versionId()).orElse(null);
            } catch (RuntimeException unavailable) {
                throw new AnimationRefusedException(503, "ANIMATION_WORKSPACE_AUTHORITY_UNAVAILABLE",
                        "the exact animation output workspace could not be confirmed", Map.of());
            }
            if (!context.workspaceId().equals(workspaceId)) {
                throw new AnimationRefusedException(404, "ANIMATION_RENDER_NOT_FOUND",
                        "animation render is not available in this workspace", Map.of());
            }
        }
    }

    /** Exact visible version, image type and size, then the PROCESSING admission: no content is read before all pass. */
    private List<ResolvedAsset> resolveAssets(MediaDevProjectRenderRuntime.RegistrationContext context,
                                              String tenantId, String principalId,
                                              MediaDevAnimationSpec.Parsed parsed,
                                              MediaDevRenderCancellation cancellation) {
        List<ResolvedAsset> resolved = new ArrayList<>();
        for (MediaDevAnimationSpec.AssetRef ref : parsed.assets()) {
            requireNotCancelled(cancellation);
            MediaArtifact artifact = runtime.artifact(tenantId, principalId, ref.artifactId())
                    .filter(found -> found.versionId().equals(ref.artifactVersionId()))
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            requireSourceWorkspace(context, artifact);
            String type = artifact.contentType().toLowerCase(Locale.ROOT);
            if (!type.equals("image/png") && !type.equals("image/jpeg")) {
                throw new AnimationRefusedException(422, "ASSET_NOT_SUPPORTED",
                        "an asset must be an image/png or image/jpeg artifact version", Map.of("path", ref.path()));
            }
            if (artifact.sizeBytes() > MAX_ASSET_BYTES) {
                throw MediaDevAnimationSpec.budget(ref.path(), "asset bytes", MAX_ASSET_BYTES, artifact.sizeBytes());
            }
            resolved.add(new ResolvedAsset(ref, artifact, admit(tenantId, artifact, ref.path())));
        }
        requireNotCancelled(cancellation);
        return resolved;
    }

    private void requireSourceWorkspace(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        MediaArtifact artifact) {
        final String sourceWorkspace;
        try {
            sourceWorkspace = runtime.artifactWorkspaceId(context.tenantId(), context.principalId(),
                    artifact.artifactId(), artifact.versionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            throw new AnimationRefusedException(503, "SOURCE_WORKSPACE_AUTHORITY_UNAVAILABLE",
                    "the exact source artifact workspace could not be confirmed; nothing was read or rendered", Map.of());
        }
        if (!context.workspaceId().equals(sourceWorkspace)) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
    }

    private Resolution admit(String tenantId, MediaArtifact artifact, String path) {
        Resolution resolution;
        try {
            resolution = rights.resolve(new ResolutionRequest(tenantId, artifact.artifactId(),
                    artifact.versionId(), artifact.sha256(), Scope.PROCESSING));
        } catch (RuntimeException failure) {
            resolution = Resolution.unavailable(rights.resolverId());
        }
        if (resolution.admitted()) return resolution;
        boolean unavailable = resolution.verdict() == Verdict.UNAVAILABLE;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("scope", "PROCESSING");
        details.put("path", path);
        details.put("artifactId", artifact.artifactId());
        details.put("verdict", resolution.verdict().name());
        details.put("reasons", resolution.reasons().stream().map(Enum::name).sorted().toList());
        throw new AnimationRefusedException(unavailable ? 503 : 403,
                unavailable ? "RIGHTS_AUTHORITY_UNAVAILABLE" : "RIGHTS_NOT_ADMITTED",
                "a source artifact has no current PROCESSING rights and consent admission; no output was registered", details);
    }

    /** Recheck exact immutable source versions after encoding and before output registration starts. */
    private List<ResolvedAsset> revalidateAssets(String tenantId, List<ResolvedAsset> assets,
                                                 MediaDevRenderCancellation cancellation) {
        if (assets.isEmpty()) return assets;
        List<ResolvedAsset> current = new ArrayList<>(assets.size());
        for (ResolvedAsset asset : assets) {
            requireNotCancelled(cancellation);
            Resolution resolution = admit(tenantId, asset.artifact(), asset.ref().path());
            current.add(new ResolvedAsset(asset.ref(), asset.artifact(), resolution));
        }
        requireNotCancelled(cancellation);
        return List.copyOf(current);
    }

    private Render produce(MediaDevProjectRenderRuntime.RegistrationContext context,
                           String tenantId, String principalId, RenderRequest request,
                           MediaDevAnimationSpec.Parsed parsed, String specSha, List<ResolvedAsset> assets,
                           Resolution anchorResolution,
                           MediaDevRenderCancellation cancellation) {
        List<RasterAsset> raster = new ArrayList<>();
        for (ResolvedAsset asset : assets) {
            requireNotCancelled(cancellation);
            raster.add(decodeAsset(tenantId, principalId, asset));
        }
        AnimationRenderer.Scene scene;
        AnimationRenderer.RenderedAnimation rendered;
        try {
            requireNotCancelled(cancellation);
            scene = new AnimationRenderer.Scene(parsed.width(), parsed.height(), parsed.backgroundArgb(), parsed.shapes(),
                    parsed.particleFields(), raster);
            rendered = new AnimationRenderer().render(animationSpec(parsed, specSha), scene,
                    new AnimationRenderer.Profile(parsed.fpsNumerator(), parsed.fpsDenominator(), parsed.frameCount()),
                    cancellation::isCancelled);
        } catch (CancellationException cancelled) {
            throw new AnimationCancelledException();
        } catch (AnimationRenderer.RenderException failure) {
            throw new AnimationRefusedException(500, "ANIMATION_RENDER_FAILED", "the renderer failed; nothing was registered",
                    Map.of());
        } catch (IllegalArgumentException refused) {
            throw MediaDevAnimationSpec.invalid("$", refused.getMessage());
        }
        List<Map<String, Object>> frames = new ArrayList<>();
        StringBuilder frameSet = new StringBuilder();
        Path dir = privateTempDirectory();
        try {
            Path framesDir = Files.createDirectory(dir.resolve("frames"));
            for (AnimationRenderer.Frame frame : rendered.frames()) {
                requireNotCancelled(cancellation);
                byte[] png = frame.png();
                Files.write(framesDir.resolve(String.format(Locale.ROOT, "f%05d.png", frame.index())), png);
                String pngSha = MediaDevProjectRenderRuntime.sha256Hex(png);
                String pixelSha = pixelDigest(png);
                appendFrameDigest(frameSet, frame.index(), pngSha, pixelSha);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("index", frame.index());
                entry.put("ptsNumerator", frame.ptsNumerator());
                entry.put("ptsDenominator", frame.ptsDenominator());
                entry.put("storyTicksNumerator", frame.storyTicksNumerator());
                entry.put("storyTicksDenominator", frame.storyTicksDenominator());
                entry.put("pngSha256", pngSha);
                entry.put("pixelSha256", pixelSha);
                entry.put("pngBytes", png.length);
                frames.add(entry);
            }
            String frameSetSha = MediaDevProjectRenderRuntime.sha256Hex(frameSet.toString());
            long timescale = timescale(parsed.fpsNumerator());
            long ticksPerFrame = timescale / parsed.fpsNumerator() * parsed.fpsDenominator();
            Map<String, Object> profile = outputProfileConfiguration();
            String encoder = (String) profile.get("encoder");
            String pixelFormat = (String) profile.get("pixelFormat");
            String colorMatrix = (String) profile.get("colorMatrix");
            String colorRange = (String) profile.get("range");
            Path out = dir.resolve("out.mp4");
            List<String> command = new ArrayList<>(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner", "-v", "error",
                    "-xerror", "-framerate", parsed.fpsNumerator() + "/" + parsed.fpsDenominator(), "-i",
                    framesDir.resolve("f%05d.png").toString(),
                    "-vf", "scale=out_color_matrix=" + colorMatrix + ":out_range=" + colorRange
                            + ":flags=accurate_rnd+bitexact,format=" + pixelFormat,
                    "-c:v", encoder, "-preset", "medium", "-crf", Integer.toString(request.crf()), "-profile:v", "high",
                    "-bf", "0", "-threads", "1", "-colorspace", colorMatrix, "-color_primaries", colorMatrix,
                    "-color_trc", colorMatrix, "-color_range", colorRange, "-movflags", "+faststart",
                    "-fflags", "+bitexact", "-flags:v", "+bitexact", "-map_metadata", "-1",
                    "-metadata", "comment=media.dev.animation request=" + request.requestId() + " spec=" + specSha,
                    "-video_track_timescale", Long.toString(timescale), "-fps_mode", "passthrough", "-an", "-y",
                    out.toString()));
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(command, dir, Map.of(), ENCODE_TIMEOUT, 1024,
                    8192, cancellation, out, MAX_OUTPUT_BYTES);
            if (result.end() == BoundedProcessRunner.End.WATCHED_FILE_TOO_LARGE) {
                throw MediaDevAnimationSpec.budget("$", "encoded video bytes", MAX_OUTPUT_BYTES, MAX_OUTPUT_BYTES + 1);
            }
            classify(result, "encode", "ANIMATION_ENCODE_FAILED", cancellation);
            Map<String, Object> verification = verify(out, dir, parsed, timescale, ticksPerFrame, cancellation);
            requireNotCancelled(cancellation);
            for (Map<String, Object> entry : frames) {
                entry.put("ptsTicks", (long) (int) entry.get("index") * ticksPerFrame);
            }
            byte[] mp4 = Files.readAllBytes(out);
            assets = revalidateAssets(tenantId, assets, cancellation);
            if (request.operation() != null) {
                requireProjectSceneBinding(context, request.operation().projectId(),
                        request.operation().projectRevisionId(), request.operation().sceneArtifactId(),
                        request.operation().sceneVersionId());
                anchorResolution = admit(tenantId, request.anchor(), "$.input1.payload");
            }
            return register(context, tenantId, principalId, request, parsed, specSha, frameSetSha, frames, verification, timescale,
                    assets, anchorResolution, mp4, cancellation);
        } catch (IOException failure) {
            throw new AnimationRefusedException(503, "ANIMATION_TOOLS_UNAVAILABLE",
                    "the video tools could not be run; nothing was registered", Map.of());
        } finally {
            deleteTree(dir);
        }
    }

    private static AnimationSpecCompiler.AnimationSpec animationSpec(MediaDevAnimationSpec.Parsed parsed, String specSha) {
        List<String> curves = new ArrayList<>();
        for (AnimationRenderer.Shape shape : parsed.shapes()) curves.add("curve:" + shape.id() + ":" + specSha);
        return new AnimationSpecCompiler.AnimationSpec(
                "media.declarative.value.animation-spec.v1",
                "scene:" + specSha,
                "animation:" + specSha,
                "operators:none",
                "assets:" + parsed.assets().size(),
                curves,
                new AnimationSpecCompiler.StoryTime("story", "dev-animation", "main", "origin:start", "0",
                        new AnimationSpecCompiler.PositiveRational("1", "1000")),
                "rendering:" + parsed.width() + "x" + parsed.height() + "@" + parsed.fpsNumerator() + "/"
                        + parsed.fpsDenominator() + "x" + parsed.frameCount());
    }

    /** Smallest multiple of the numerator that is at least 12800 ticks per second: exact integer ticks per frame. */
    static long timescale(int fpsNumerator) {
        return (long) fpsNumerator * ((12_800 + fpsNumerator - 1) / fpsNumerator);
    }

    private RasterAsset decodeAsset(String tenantId, String principalId, ResolvedAsset asset) {
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) Math.max(1, asset.artifact().sizeBytes()));
        try {
            runtime.copyArtifactContent(tenantId, principalId, asset.artifact().artifactId(), asset.artifact().version(),
                    content, MAX_ASSET_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException unreadable) {
            throw new AnimationRefusedException(503, "ANIMATION_TOOLS_UNAVAILABLE",
                    "an asset could not be read; nothing was registered", Map.of("path", asset.ref().path()));
        }
        byte[] bytes = content.toByteArray();
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw unsupported(asset, "the asset bytes are not a decodable image");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_ASSET_PIXELS) {
                    throw MediaDevAnimationSpec.budget(asset.ref().path(), "asset pixels", MAX_ASSET_PIXELS, pixels);
                }
                BufferedImage image = reader.read(0);
                int width = image.getWidth();
                int height = image.getHeight();
                int[] argb = image.getRGB(0, 0, width, height, null, 0, width);
                image.flush();
                return new RasterAsset(asset.ref().id(), width, height, argb);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof AnimationRefusedException refused) throw refused;
            throw unsupported(asset, "the asset bytes are not a decodable image");
        }
    }

    private static AnimationRefusedException unsupported(ResolvedAsset asset, String message) {
        return new AnimationRefusedException(422, "ASSET_NOT_SUPPORTED", message, Map.of("path", asset.ref().path()));
    }

    // ------------------------------------------------------------------ verification

    /** Re-probes the MP4 and requires the exact count, rational frame rate, time base and per-frame PTS ticks. */
    private Map<String, Object> verify(Path file, Path dir, MediaDevAnimationSpec.Parsed parsed, long timescale,
                                       long ticksPerFrame, MediaDevRenderCancellation cancellation) throws IOException {
        BoundedProcessRunner.Result probe = BoundedProcessRunner.run(List.of(ffprobe.toString(), "-v", "error",
                "-select_streams", "v:0", "-show_entries",
                "stream=codec_name,profile,pix_fmt,width,height,avg_frame_rate,r_frame_rate,time_base,start_pts,color_space:frame=pts",
                "-of", "json", file.toString()), dir, Map.of(), PROBE_TIMEOUT, 4 * 1024 * 1024, 8192,
                cancellation, null, 0);
        classify(probe, "probe", "ANIMATION_VERIFICATION_FAILED", cancellation);
        try {
            JsonNode root = JSON.readTree(new String(probe.stdout(), StandardCharsets.UTF_8));
            JsonNode stream = root.path("streams").path(0);
            Map<String, Object> profile = outputProfileConfiguration();
            List<Long> pts = new ArrayList<>();
            for (JsonNode frame : root.path("frames")) pts.add(frame.path("pts").asLong(Long.MIN_VALUE));
            String problem = null;
            if (!profile.get("codec").equals(stream.path("codec_name").asString())) problem = "codec";
            else if (!profile.get("pixelFormat").equals(stream.path("pix_fmt").asString())) problem = "pixel format";
            else if (stream.path("width").asInt() != parsed.width() || stream.path("height").asInt() != parsed.height()) problem = "geometry";
            else if (pts.size() != parsed.frameCount()) problem = "frame count";
            else if (!rationalEquals(stream.path("avg_frame_rate").asString(""), parsed.fpsNumerator(), parsed.fpsDenominator())) problem = "frame rate";
            else if (!("1/" + timescale).equals(stream.path("time_base").asString())) problem = "time base";
            else if (stream.path("start_pts").asLong(-1) != 0) problem = "start pts";
            for (int i = 0; problem == null && i < pts.size(); i++) {
                if (pts.get(i) != (long) i * ticksPerFrame) problem = "frame " + i + " presentation timestamp";
            }
            if (problem != null) {
                throw new AnimationRefusedException(500, "ANIMATION_VERIFICATION_FAILED",
                        "the encoded video does not match the requested timeline (" + problem + "); nothing was registered",
                        Map.of("mismatch", problem));
            }
            Map<String, Object> verification = new LinkedHashMap<>();
            verification.put("verifiedBy", "ffprobe -show_entries stream,frame=pts on the encoded MP4");
            verification.put("codec", profile.get("codec"));
            verification.put("profile", stream.path("profile").asString(""));
            verification.put("pixelFormat", profile.get("pixelFormat"));
            verification.put("ffprobeVersion", profile.get("ffprobeVersion"));
            verification.put("colorSpace", stream.path("color_space").asString(""));
            verification.put("width", parsed.width());
            verification.put("height", parsed.height());
            verification.put("frameCount", pts.size());
            verification.put("averageFrameRate", stream.path("avg_frame_rate").asString(""));
            verification.put("timeBase", "1/" + timescale);
            verification.put("ticksPerFrame", ticksPerFrame);
            verification.put("ptsExact", true);
            return verification;
        } catch (RuntimeException unreadable) {
            if (unreadable instanceof AnimationRefusedException refused) throw refused;
            throw new AnimationRefusedException(500, "ANIMATION_VERIFICATION_FAILED",
                    "the encoded video could not be probed; nothing was registered", Map.of());
        }
    }

    private static boolean rationalEquals(String text, int numerator, int denominator) {
        String[] parts = text.split("/");
        if (parts.length != 2) return false;
        try {
            return BigInteger.valueOf(Long.parseLong(parts[0])).multiply(BigInteger.valueOf(denominator))
                    .equals(BigInteger.valueOf(Long.parseLong(parts[1])).multiply(BigInteger.valueOf(numerator)));
        } catch (NumberFormatException malformed) {
            return false;
        }
    }

    /** Throws unless FFmpeg exited 0. A signal exit or a timeout is UNKNOWN; any other exit is a typed failure. */
    private static void classify(BoundedProcessRunner.Result result, String phase, String failureCode,
                                 MediaDevRenderCancellation cancellation) {
        if (result.succeeded()) return;
        if (result.end() == BoundedProcessRunner.End.CANCELLED && cancellation.isCancelled()) {
            throw new AnimationCancelledException();
        }
        boolean signalled = result.end() == BoundedProcessRunner.End.EXITED && (result.exitCode() >= 128 || result.exitCode() < 0);
        if (result.end() == BoundedProcessRunner.End.TIMED_OUT || result.end() == BoundedProcessRunner.End.CANCELLED || signalled) {
            throw new AnimationOutcomeUnknownException(phase);
        }
        throw new AnimationRefusedException(422, failureCode,
                "the " + phase + " step failed; nothing was registered", Map.of());
    }

    private String ffmpegVersion() {
        String known = ffmpegVersion;
        if (known != null) return known;
        try {
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-version"), null,
                    Map.of(), Duration.ofSeconds(20), 8192, 8192, BoundedProcessRunner.CancellationToken.NEVER, null, 0);
            String first = new String(result.stdout(), StandardCharsets.UTF_8).lines().findFirst().orElse("ffmpeg");
            known = first.length() > 120 ? first.substring(0, 120) : first;
        } catch (IOException failure) {
            known = "ffmpeg (version unavailable)";
        }
        ffmpegVersion = known;
        return known;
    }

    private String ffprobeVersion() {
        String known = ffprobeVersion;
        if (known != null) return known;
        try {
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffprobe.toString(), "-version"), null,
                    Map.of(), Duration.ofSeconds(20), 8192, 8192, BoundedProcessRunner.CancellationToken.NEVER, null, 0);
            String first = new String(result.stdout(), StandardCharsets.UTF_8).lines().findFirst().orElse("ffprobe");
            known = first.length() > 120 ? first.substring(0, 120) : first;
        } catch (IOException failure) {
            known = "ffprobe (version unavailable)";
        }
        ffprobeVersion = known;
        return known;
    }

    // ------------------------------------------------------------------ registration

    private Render register(MediaDevProjectRenderRuntime.RegistrationContext context,
                            String tenantId, String principalId, RenderRequest request,
                            MediaDevAnimationSpec.Parsed parsed, String specSha, String frameSetSha,
                            List<Map<String, Object>> frames, Map<String, Object> verification, long timescale,
                            List<ResolvedAsset> assets, Resolution anchorResolution, byte[] mp4,
                            MediaDevRenderCancellation cancellation) {
        if (!cancellation.beginCommit()) throw new AnimationCancelledException();
        String mp4Sha = MediaDevProjectRenderRuntime.sha256Hex(mp4);
        List<Map<String, Object>> assetRefs = new ArrayList<>();
        List<String> attestations = new ArrayList<>();
        boolean canonicalOperation = request.operation() != null;
        if (request.anchor() != null) {
            Map<String, Object> anchorRef = MediaDevDubSupport.ref(request.anchor());
            anchorRef.put("assetId", "authored-anchor");
            anchorRef.put("contentType", request.anchor().contentType());
            if (anchorResolution != null) {
                Map<String, Object> rightsDecision = new LinkedHashMap<>();
                rightsDecision.put("scope", Scope.PROCESSING.name());
                rightsDecision.put("verdict", anchorResolution.verdict().name());
                if (!canonicalOperation) {
                    rightsDecision.put("resolverId", anchorResolution.resolverId());
                    rightsDecision.put("attestationIds", anchorResolution.attestationIds());
                    attestations.addAll(anchorResolution.attestationIds());
                }
                anchorRef.put("rights", rightsDecision);
            }
            assetRefs.add(anchorRef);
        }
        for (ResolvedAsset asset : assets) {
            Map<String, Object> ref = MediaDevDubSupport.ref(asset.artifact());
            ref.put("assetId", asset.ref().id());
            ref.put("contentType", asset.artifact().contentType());
            Map<String, Object> admission = new LinkedHashMap<>();
            admission.put("scope", "PROCESSING");
            admission.put("verdict", asset.resolution().verdict().name());
            if (!canonicalOperation) {
                admission.put("resolverId", asset.resolution().resolverId());
                admission.put("attestationIds", asset.resolution().attestationIds());
                attestations.addAll(asset.resolution().attestationIds());
            }
            ref.put("rights", admission);
            assetRefs.add(ref);
        }
        Map<String, Object> outputProfile = outputProfileConfiguration();
        Map<String, Object> encoder = new LinkedHashMap<>();
        encoder.put("videoCodec", outputProfile.get("encoder"));
        encoder.put("preset", "medium");
        encoder.put("crf", request.crf());
        encoder.put("profile", "high");
        encoder.put("bFrames", 0);
        encoder.put("threads", 1);
        encoder.put("pixelFormat", outputProfile.get("pixelFormat"));
        encoder.put("colorMatrix", outputProfile.get("colorMatrix"));
        encoder.put("range", outputProfile.get("range"));
        encoder.put("timescale", timescale);
        encoder.put("tool", outputProfile.get("ffmpegVersion"));
        Map<String, Object> rightsDecision = new LinkedHashMap<>();
        rightsDecision.put("kind", canonicalOperation ? "CURRENT_PROCESSING_ADMISSION" : "RIGHTS_CONSENT_ATTESTATION");
        rightsDecision.put("scope", Scope.PROCESSING.name());
        rightsDecision.put("assetCount", assets.size() + (anchorResolution == null ? 0 : 1));
        rightsDecision.put("attestationIds", attestations);
        rightsDecision.put("productionGrant", false);
        Map<String, Object> fps = Map.of("numerator", parsed.fpsNumerator(), "denominator", parsed.fpsDenominator());
        String claims = "DEV_ONLY deterministic 2D render: frames are the verified renderer's, the MP4 is a lossy YUV420 "
                + "H.264 encode of them. No quality, rights, approval or production claim";

        Map<String, Object> shared = new LinkedHashMap<>();
        shared.put("animationSchema", SCHEMA);
        shared.put("scope", "DEV_ONLY");
        shared.put("requestId", request.requestId());
        shared.put("specSha256", specSha);
        shared.put("frameSetSha256", frameSetSha);
        shared.put("frameCount", parsed.frameCount());
        shared.put("width", parsed.width());
        shared.put("height", parsed.height());
        shared.put("fps", fps);
        if (!assetRefs.isEmpty()) {
            shared.put("sources", assetRefs);
            shared.put("parent", assetRefs.getFirst()); // erasure and rights follow parent/sources to derived outputs
        }
        shared.put("encoder", encoder);
        shared.put("rightsDecision", rightsDecision);
        shared.put("claims", claims);
        if (request.operation() != null) {
            Map<String, Object> operationBinding = request.operation().lineage();
            shared.put("operationRef", COMPOSITED_VIDEO_OPERATION);
            shared.put("executionLane", COMPOSITED_VIDEO_LANE);
            shared.put("operationBinding", operationBinding);
            shared.put("canonicalJobId", request.operation().canonicalJobId());
        }

        Map<String, Object> videoLineage = new LinkedHashMap<>(shared);
        videoLineage.put("kind", KIND_VIDEO);
        videoLineage.put("resultSha256", mp4Sha);
        MediaArtifact video = registerOne(context, tenantId, principalId, "video", request.requestId(), mp4, "video/mp4", "mp4",
                "animation-" + MediaDevDubSupport.safeName(request.requestId()), videoLineage).artifact();

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schema", MANIFEST_SCHEMA);
        manifest.put("scope", "DEV_ONLY");
        manifest.put("requestId", request.requestId());
        manifest.put("specSha256", specSha);
        manifest.put("spec", parsed.canonical());
        manifest.put("video", MediaDevDubSupport.ref(video));
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("width", parsed.width());
        profile.put("height", parsed.height());
        profile.put("fpsNumerator", parsed.fpsNumerator());
        profile.put("fpsDenominator", parsed.fpsDenominator());
        profile.put("frameCount", parsed.frameCount());
        profile.put("durationSecondsNumerator", Long.toString((long) parsed.frameCount() * parsed.fpsDenominator()));
        profile.put("durationSecondsDenominator", Integer.toString(parsed.fpsNumerator()));
        manifest.put("profile", profile);
        manifest.put("frames", frames);
        manifest.put("frameSetSha256", frameSetSha);
        manifest.put("frameSetDefinition", "SHA-256 over lines 'index:pngSha256:pixelSha256' (pixelSha256 = SHA-256 of the "
                + "big-endian ARGB ints of the decoded PNG)");
        manifest.put("encoder", encoder);
        if (request.operation() != null) {
            manifest.put("operationBinding", request.operation().lineage());
            manifest.put("canonicalJobId", request.operation().canonicalJobId());
        }
        manifest.put("verification", verification);
        manifest.put("assets", assetRefs);
        manifest.put("claims", claims);
        Map<String, Object> manifestLineage = new LinkedHashMap<>(shared);
        manifestLineage.put("kind", KIND_MANIFEST);
        manifestLineage.put("siblings", Map.of("video", MediaDevDubSupport.ref(video)));
        MediaArtifact manifestArtifact = registerOne(context, tenantId, principalId, "manifest", request.requestId(),
                MediaDevDubSupport.json(manifest), "application/json", "json",
                "animation-manifest-" + MediaDevDubSupport.safeName(request.requestId()), manifestLineage).artifact();
        return new Render(video, manifestArtifact, manifest, videoLineage, false);
    }

    private MediaDevDubSupport.Output registerOne(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                  String tenantId, String principalId, String role, String requestId,
                                                  byte[] bytes, String contentType, String extension, String namePrefix,
                                                  Map<String, Object> lineage) {
        Objects.requireNonNull(context, "context");
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        String sha256 = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "animation-render-output");
        UploadRequest upload = new UploadRequest(tenantId, principalId, namePrefix + "." + extension, contentType,
                bytes.length, sha256, "INTERNAL", Duration.ofDays(30), metadata);
        String lane = lineage.containsKey("operationRef") ? COMPOSITED_VIDEO_LANE : LANE;
        String idempotencyKey = "dev-anim:" + lane + ":" + role + ":" + MediaDevProjectRenderRuntime.sha256Hex(
                tenantId + "\u0000" + principalId + "\u0000" + lane + "\u0000" + requestId);
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            registered = registrar.register(context, upload, idempotencyKey, bytes);
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new AnimationRequestReusedException();
            }
            throw new AnimationRegistrationFailedException(conflict);
        } catch (RuntimeException failure) {
            throw new AnimationRegistrationFailedException(failure);
        }
        MediaArtifact artifact = registered.artifact();
        if (!artifact.sha256().equals(sha256)) {
            throw new AnimationRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match produced bytes"));
        }
        return new MediaDevDubSupport.Output(artifact, lineage, registered.replayed());
    }

    // ------------------------------------------------------------------ helpers

    /** SHA-256 of the big-endian ARGB ints of the decoded PNG; also proves the frame decodes. */
    private static String pixelDigest(byte[] png) {
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
            if (image == null) throw new AnimationRefusedException(500, "ANIMATION_RENDER_FAILED",
                    "a rendered frame is not a decodable PNG; nothing was registered", Map.of());
            try {
                int width = image.getWidth();
                int height = image.getHeight();
                int[] argb = image.getRGB(0, 0, width, height, null, 0, width);
                ByteBuffer buffer = ByteBuffer.allocate(argb.length * 4);
                for (int value : argb) buffer.putInt(value);
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(buffer.array()));
            } finally {
                image.flush();
            }
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new AnimationRefusedException(500, "ANIMATION_RENDER_FAILED",
                    "a rendered frame could not be decoded; nothing was registered", Map.of());
        }
    }

    private static String canonicalJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("animation spec could not be serialized", failure);
        }
    }

    private static Path privateTempDirectory() {
        try {
            return Files.createTempDirectory("media-dev-animation-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } catch (IOException failure) {
            throw new IllegalStateException("private working directory could not be created", failure);
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException ignored) {
            // best effort: the directory is private (0700) under the OS temp root
        }
    }
}
