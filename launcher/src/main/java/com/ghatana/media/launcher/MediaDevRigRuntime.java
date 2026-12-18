package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.production.spatial.SpatialRigEngine;
import com.ghatana.media.production.spatial.SpatialRigEngine.GlbArtifact;
import com.ghatana.media.production.spatial.SpatialRigEngine.PerspectiveCamera;
import com.ghatana.media.production.spatial.SpatialRigEngine.PoseResult;
import com.ghatana.media.production.spatial.SpatialRigEngine.Quaternion;
import com.ghatana.media.production.spatial.SpatialRigEngine.RightsOutcome;
import com.ghatana.media.production.spatial.SpatialRigEngine.SourceVersionRef;
import com.ghatana.media.production.spatial.SpatialRigEngine.SpatialExportBlockedException;
import com.ghatana.media.production.spatial.SpatialRigEngine.Vec3;
import com.ghatana.media.production.spatial.SpatialRigEngine.WorldPose;
import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeInputVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationStageSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOutputSlot;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Stream;

/**
 * DEV_ONLY deterministic 3D rig render (J-13 {@code media.dev.outcome-three-dimensional-animation}): a typed rig and
 * animation spec (bones with ball-joint limits, keyframed rotations, a perspective camera, an end-effector marker and
 * an optional textured floor) is solved by the verified {@link SpatialRigEngine} (forward kinematics, joint limits,
 * right-handed Y-up metre frame), rasterized by the deterministic software rasterizer {@link MediaDevRigRaster} and
 * encoded by the real FFmpeg into an H.264 MP4. The same rig is exported to a bounded GLB 2.0 node/animation file by
 * the engine's exporter. Three NEW immutable artifacts are registered with lineage: the MP4, the GLB and a frame
 * manifest (per-frame exact PTS, pre-encode pixel digest, joint angles, bone world transforms, end-effector world
 * position and projected pixel, per-frame PSNR of the decoded video against the pre-encode frame).
 *
 * <p><b>Verification before registration.</b> The MP4 is re-probed with ffprobe (codec, pixel format, geometry, exact
 * frame count, rational frame rate, time base, every frame's PTS), fully decoded and compared with the pre-encode
 * frames (PSNR gate), and the GLB's embedded coordinate declaration is read back and compared with the declared
 * frame. Any disagreement registers nothing.</p>
 *
 * <p><b>Rights and project binding.</b> The registered rig specification and every floor-texture source must resolve
 * ADMITTED for {@link Scope#PROCESSING} on every call, a replay included. Inputs must be exact registered versions in
 * the current owner/workspace project head; the source reference binds the complete immutable timeline revision.
 * These DEVELOPMENT outputs do not imply real owner grants or operation admission. A run killed mid-render is
 * UNKNOWN until the exact output artifacts are read back.</p>
 */
final class MediaDevRigRuntime {
    static final String J13_SPATIAL_PROFILE_DECISION_REF = "PXD-253";
    static final String J13_PLAN_PROFILE_DECISION_REF = "PXD-297";
    static final String J13_AXIS_CONVENTION_REF =
            "media.dev.j13.axis-convention.glb-rh-posx-posy-posz:v1";
    static final String J13_UNIT_REGISTRY_REF = "media.dev.j13.unit-registry.glb-metre-xyzw:v1";
    static final String J13_LOSS_POLICY_REF = "media.dev.j13.loss-policy.glb-float32-approximation:v1";

    static final String SCHEMA = "media.dev.rig-render.v1";
    static final String MANIFEST_SCHEMA = "media.dev.rig-manifest.v1";
    static final String KIND_VIDEO = "RIG_RENDER_VIDEO";
    static final String KIND_GLB = "RIG_RENDER_GLB";
    static final String KIND_MANIFEST = "RIG_RENDER_MANIFEST";
    static final String KIND_SCENE = "RIG_RENDER_SCENE";
    static final String LANE = "rig.render";
    static final String SOURCE_SCENE_OPERATION_REF = "media.operation.capability.media-animation-3d";
    static final String SOURCE_VIDEO_OPERATION_REF =
            "media.operation.capability.media-animation-output-output-composited-video";
    static final String SOURCE_GLB_OPERATION_REF = "media.operation.spatial-export.execute.v1";
    static final int DEFAULT_CRF = 14;
    static final int MIN_CRF = 10;
    static final int MAX_CRF = 30;
    static final double MIN_PSNR_DB = 20.0;
    static final long MAX_OUTPUT_BYTES = 64L * 1024 * 1024;
    static final int MAX_ASSET_BYTES = 2 * 1024 * 1024;
    static final long MAX_ASSET_PIXELS = 1_048_576L;
    static final int MAX_DOCUMENT_BYTES = 8 * 1024 * 1024;
    static final String COLOR_MATRIX = "bt709";
    private static final Duration ENCODE_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final List<String> LINEAGE_KEYS = List.of("rigSchema", "scope", "kind", "requestId", "specSha256",
            "frameSetSha256", "frameCount", "width", "height", "fps", "coordinateFrame", "sources", "parent", "siblings",
            "encoder", "rightsDecision", "resultSha256", "glb", "claims", "sourceOperationReferences",
            "localPlanBinding", "localProfileBinding", "coordinateProfileBinding", "profile",
            "profileConfigurationDigest", "requestFingerprint", "projectBinding", "sourceVersions",
            "qualificationDisposition", "p1OperationDisposition", "canonicalJobId",
            "canonicalOperationSnapshotDigest", "operationRef", "operationBinding",
            "canonicalOperationInputVersionRefs");

    static {
        System.setProperty("java.awt.headless", "true");
    }

    /** A typed refusal with an HTTP status; carries no request content or process output. */
    static final class RigRefusedException extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String, Object> details;

        RigRefusedException(int status, String code, String message, Map<String, Object> details) {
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
    static final class RigOutcomeUnknownException extends RuntimeException {
        RigOutcomeUnknownException(String phase) {
            super("the " + phase + " process did not finish; the outcome is unknown", null, false, false);
        }
    }

    static final class RigCancelledException extends RuntimeException {
        RigCancelledException() {
            super("the rig render was cancelled before artifact registration", null, false, false);
        }
    }

    static final class RigRequestReusedException extends IllegalStateException {
        RigRequestReusedException() { super("rig requestId was already used for a different request"); }
    }

    static final class RigRegistrationFailedException extends IllegalStateException {
        RigRegistrationFailedException(Throwable cause) {
            super("rig output could not be registered as an immutable artifact", cause);
        }
    }

    record ExactSourceVersion(String tenantId, String artifactId, String versionId, String sha256,
                              String mediaType, long byteLength) {
        ExactSourceVersion {
            if (tenantId == null || tenantId.isBlank() || artifactId == null || artifactId.isBlank()
                    || versionId == null || versionId.isBlank() || sha256 == null
                    || !sha256.matches("[0-9a-f]{64}") || mediaType == null || mediaType.isBlank()
                    || byteLength < 0) throw new IllegalArgumentException("exact rig source version is incomplete");
        }

        Map<String, Object> toJsonValue() {
            return Map.of("tenantId", tenantId, "artifactId", artifactId, "versionId", versionId,
                    "sha256", sha256, "mediaType", mediaType, "byteLength", byteLength);
        }

        SourceVersionRef spatialRef() { return new SourceVersionRef(tenantId, artifactId, versionId); }
    }

    record ProjectBinding(String tenantId, String projectId, String revisionId, String revisionDigest,
                          String animationIntent, String animationIntentDigest,
                          ExactSourceVersion rigSpec, List<ExactSourceVersion> orderedSourceVersions) {
        ProjectBinding {
            if (tenantId == null || tenantId.isBlank() || projectId == null || projectId.isBlank()
                    || revisionId == null || revisionId.isBlank() || revisionDigest == null
                    || !revisionDigest.matches("sha256:[0-9a-f]{64}") || animationIntent == null
                    || animationIntent.isBlank() || animationIntent.codePointCount(0, animationIntent.length()) > 4096
                    || animationIntentDigest == null || !animationIntentDigest.matches("sha256:[0-9a-f]{64}")
                    || !animationIntentDigest.equals("sha256:" + MediaDevProjectRenderRuntime.sha256Hex(
                            animationIntent.getBytes(StandardCharsets.UTF_8)))) {
                throw new IllegalArgumentException("exact rig project revision binding is incomplete");
            }
            Objects.requireNonNull(rigSpec, "rigSpec");
            orderedSourceVersions = List.copyOf(Objects.requireNonNull(orderedSourceVersions, "orderedSourceVersions"));
            if (orderedSourceVersions.isEmpty() || !rigSpec.equals(orderedSourceVersions.getFirst())
                    || orderedSourceVersions.stream().anyMatch(source -> !tenantId.equals(source.tenantId()))) {
                throw new IllegalArgumentException("project source versions must begin with its exact rig spec and share tenant");
            }
        }

        String sourceProjectRevisionRef() {
            return MediaJobRequestFingerprint.canonicalJson(Map.of("objectType", "media.domain.project-revision",
                    "identity", Map.of("tenantId", tenantId, "projectId", projectId, "revisionId", revisionId)));
        }

        Map<String, Object> toJsonValue() {
            return Map.ofEntries(Map.entry("scope", "DEV_ONLY"), Map.entry("tenantId", tenantId),
                    Map.entry("projectId", projectId), Map.entry("revisionId", revisionId),
                    Map.entry("revisionDigest", revisionDigest),
                    Map.entry("revisionDigestBasis", "canonical-project-revision-json-v1"),
                    Map.entry("animationIntent", animationIntent),
                    Map.entry("animationIntentDigest", animationIntentDigest),
                    Map.entry("sourceProjectRevisionRef", sourceProjectRevisionRef()),
                    Map.entry("rigSpec", rigSpec.toJsonValue()),
                    Map.entry("orderedSourceVersions", orderedSourceVersions.stream()
                            .map(ExactSourceVersion::toJsonValue).toList()),
                    Map.entry("bindingDisposition", "CURRENT_HEAD_RESOLVED_DEV_ONLY"));
        }
    }

    @FunctionalInterface
    interface ProjectRevisionRevalidator {
        void revalidate(ProjectBinding expected);
    }

    record CanonicalExecution(String jobId, CreativeOperationSubmissionSnapshot snapshot) {
        CanonicalExecution {
            jobId = MediaDevDubSupport.boundedId(jobId, "jobId");
            Objects.requireNonNull(snapshot, "snapshot");
            if (!CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF.equals(snapshot.operationRef())) {
                throw new IllegalArgumentException("J13 execution requires the exact spatial-export operation snapshot");
            }
        }
    }

    record RenderRequest(String requestId, Object spec, int crf, ProjectBinding projectBinding,
                         CanonicalExecution canonicalExecution,
                         ProjectRevisionRevalidator projectRevisionRevalidator) {
        RenderRequest(String requestId, Object spec, int crf, ProjectBinding projectBinding,
                      CanonicalExecution canonicalExecution) {
            this(requestId, spec, crf, projectBinding, canonicalExecution, null);
        }
        RenderRequest(String requestId, Object spec, int crf, ProjectBinding projectBinding) {
            this(requestId, spec, crf, projectBinding, null, null);
        }
        RenderRequest(String requestId, Object spec, int crf) { this(requestId, spec, crf, null, null, null); }

        RenderRequest {
            requestId = MediaDevDubSupport.boundedId(requestId, "requestId");
            if (crf < MIN_CRF || crf > MAX_CRF) {
                throw MediaDevRigSpec.invalid("$.encoder.crf", "crf must be within [" + MIN_CRF + ", " + MAX_CRF + "]");
            }
        }
    }

    /** The three registered artifacts of one render plus the manifest read back from the stored manifest artifact. */
    record Render(MediaArtifact video, MediaArtifact glb, MediaArtifact manifest, Map<String, Object> manifestDocument,
                  Map<String, Object> videoLineage, Map<String, Object> glbLineage, boolean replayed,
                  MediaArtifact scene)
            implements MediaDevRenderAdmission.ReplayAware {
        Render(MediaArtifact video, MediaArtifact glb, MediaArtifact manifest, Map<String, Object> manifestDocument,
               Map<String, Object> videoLineage, Map<String, Object> glbLineage, boolean replayed) {
            this(video, glb, manifest, manifestDocument, videoLineage, glbLineage, replayed, null);
        }
        @Override public boolean replayedResult() { return replayed; }
    }

    private record ResolvedAsset(MediaDevRigSpec.AssetRef ref, MediaArtifact artifact, Resolution resolution) { }

    private final MediaRuntime runtime;
    private final Path ffmpeg;
    private final Path ffprobe;
    private final RightsConsentResolver rights;
    private final MediaDevProjectRenderRuntime.OutputRegistrar registrar;
    private final MediaDevRequestLedger ledger;
    private final ConcurrentMap<String, MediaDevRenderCancellation> inFlight = new ConcurrentHashMap<>();
    private volatile String ffmpegVersion;

    MediaDevRigRuntime(MediaRuntime runtime, Path ffmpeg, Path ffprobe, RightsConsentResolver rights,
                       MediaDevProjectRenderRuntime.OutputRegistrar registrar, MediaDevRequestLedger ledger) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        if (ffmpeg == null || ffprobe == null || !ffmpeg.isAbsolute() || !ffprobe.isAbsolute()) {
            throw new IllegalArgumentException("ffmpeg and ffprobe must be absolute paths");
        }
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.rights = rights == null ? RightsConsentResolver.unavailable() : rights;
        this.registrar = Objects.requireNonNull(registrar, "registrar");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    /** Null when no absolute FFmpeg and FFprobe pair is configured; tools are never resolved through PATH. */
    static MediaDevRigRuntime compose(MediaRuntime runtime, Map<String, String> environment,
                                      RightsConsentResolver rights, MediaDevRequestLedger ledger) {
        String ffmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        String ffprobe = environment.get(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        if (ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank()) return null;
        return new MediaDevRigRuntime(runtime, Path.of(ffmpeg), Path.of(ffprobe), rights,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), ledger);
    }

    Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", "DEV_ONLY");
        out.put("ready", true);
        out.put("specSchema", MediaDevRigSpec.SCHEMA);
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("minSide", MediaDevRigSpec.MIN_SIDE);
        limits.put("maxWidth", MediaDevRigSpec.MAX_WIDTH);
        limits.put("maxHeight", MediaDevRigSpec.MAX_HEIGHT);
        limits.put("maxFrames", MediaDevRigSpec.MAX_FRAMES);
        limits.put("maxFramesPerSecond", MediaDevRigSpec.MAX_FPS);
        limits.put("maxRenderPixels", MediaDevRigSpec.MAX_PIXELS);
        limits.put("maxBones", MediaDevRigSpec.MAX_BONES);
        limits.put("maxKeyframesPerBone", MediaDevRigSpec.MAX_KEYFRAMES_PER_BONE);
        limits.put("maxAssets", MediaDevRigSpec.MAX_ASSETS);
        limits.put("maxFloorTilesPerSide", MediaDevRigSpec.MAX_FLOOR_TILES);
        limits.put("maxAssetBytes", MAX_ASSET_BYTES);
        limits.put("maxAssetPixels", MAX_ASSET_PIXELS);
        limits.put("maxOutputBytes", MAX_OUTPUT_BYTES);
        limits.put("maxGlbBytes", SpatialRigEngine.MAX_GLB_BYTES);
        out.put("limits", limits);
        out.put("coordinateFrame", Map.of("handedness", "RIGHT_HANDED", "upAxis", "Y", "unit", "METRE",
                "cameraLooksAlong", "-Z"));
        out.put("primitives", List.of("CAPSULE_PER_BONE", "END_EFFECTOR_MARKER_DISC", "FLOOR_TRIANGLES"));
        out.put("jointModel", "BALL (angular deviation from the rest orientation, axis-angle keyframe deltas)");
        out.put("outputs", List.of("video/mp4", "model/gltf-binary", "application/json"));
        out.put("encoder", Map.of("codec", "libx264", "container", "mp4", "pixelFormat", "yuv420p",
                "colorMatrix", COLOR_MATRIX, "range", "tv", "defaultCrf", DEFAULT_CRF, "minCrf", MIN_CRF, "maxCrf", MAX_CRF,
                "minPsnrDb", MIN_PSNR_DB));
        out.put("rightsAuthority", Map.of("resolverId", rights.resolverId(), "ready", rights.ready(),
                "scope", Scope.PROCESSING.name(), "appliesTo", "floor texture assets"));
        return out;
    }

    // ------------------------------------------------------------------ read

    Optional<Render> reopen(String tenantId, String principalId, String manifestArtifactId) {
        return reopen(tenantId, principalId, manifestArtifactId, null);
    }

    Optional<Render> reopenInWorkspace(String tenantId, String principalId, String manifestArtifactId,
                                       String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new MediaDevSimulationRuntime.SimulationWorkspaceAuthorityUnavailableException();
        }
        return reopen(tenantId, principalId, manifestArtifactId, workspaceId);
    }

    private Optional<Render> reopen(String tenantId, String principalId, String manifestArtifactId,
                                    String requiredWorkspaceId) {
        boolean workspaceBound = requiredWorkspaceId != null;
        final Optional<MediaArtifact> manifest;
        try {
            manifest = runtime.artifact(tenantId, principalId, manifestArtifactId)
                    .filter(artifact -> SCHEMA.equals(artifact.metadata().get("rigSchema"))
                            && KIND_MANIFEST.equals(artifact.metadata().get("kind")));
        } catch (RuntimeException unavailable) {
            if (workspaceBound) throw workspaceUnavailable();
            throw unavailable;
        }
        if (manifest.isEmpty()) return Optional.empty();
        if (workspaceBound) requireReopenWorkspace(tenantId, principalId, manifest.get(), requiredWorkspaceId);
        if (!(manifest.get().metadata().get("siblings") instanceof Map<?, ?> siblings)) return Optional.empty();
        final Optional<MediaArtifact> video;
        final Optional<MediaArtifact> glb;
        final Optional<MediaArtifact> scene;
        try {
            video = sibling(tenantId, principalId, siblings.get("video"), KIND_VIDEO);
            glb = sibling(tenantId, principalId, siblings.get("glb"), KIND_GLB);
            scene = siblings.containsKey("scene")
                    ? sibling(tenantId, principalId, siblings.get("scene"), KIND_SCENE) : Optional.empty();
        } catch (RuntimeException unavailable) {
            if (workspaceBound) throw workspaceUnavailable();
            throw unavailable;
        }
        if (video.isEmpty() || glb.isEmpty()) return Optional.empty();
        if (workspaceBound) {
            requireReopenWorkspace(tenantId, principalId, video.get(), requiredWorkspaceId);
            requireReopenWorkspace(tenantId, principalId, glb.get(), requiredWorkspaceId);
            scene.ifPresent(output -> requireReopenWorkspace(tenantId, principalId, output, requiredWorkspaceId));
        }
        Map<String, Object> document = readManifest(tenantId, principalId, manifest.get());
        if (document == null || !MANIFEST_SCHEMA.equals(document.get("schema"))
                || !artifactRef(video.get()).equals(document.get("video"))
                || !artifactRef(video.get()).equals(siblings.get("video"))
                || !artifactRef(glb.get()).equals(document.get("glb"))
                || !artifactRef(glb.get()).equals(siblings.get("glb"))
                || !matchesGlbLineage(document, manifest.get(), video.get(), glb.get())
                || !matchesCanonicalOperationLineage(document, manifest.get(), video.get(), glb.get(), scene.orElse(null))) {
            throw new RigRefusedException(422, "RIG_MANIFEST_INVALID",
                    "the stored manifest does not bind the exact rig outputs and GLB export lineage", Map.of());
        }
        return Optional.of(new Render(video.get(), glb.get(), manifest.get(), document,
                lineageOf(video.get()), lineageOf(glb.get()), true, scene.orElse(null)));
    }

    private void requireReopenWorkspace(String tenantId, String principalId, MediaArtifact artifact,
                                        String requiredWorkspaceId) {
        final String workspaceId;
        try {
            workspaceId = runtime.artifactWorkspaceId(tenantId, principalId, artifact.artifactId(),
                    artifact.versionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            throw workspaceUnavailable();
        }
        if (!requiredWorkspaceId.equals(workspaceId)) {
            throw new RigRefusedException(404, "RIG_RENDER_NOT_FOUND",
                    "Rig render is not available in this workspace and owner scope", Map.of());
        }
    }

    private static RigRefusedException workspaceUnavailable() {
        return new RigRefusedException(503, "RIG_WORKSPACE_AUTHORITY_UNAVAILABLE",
                "the exact rig render workspace could not be confirmed", Map.of());
    }

    private static boolean matchesGlbLineage(Map<String, Object> document, MediaArtifact manifest,
                                             MediaArtifact video, MediaArtifact glb) {
        if (!(document.get("glbExport") instanceof Map<?, ?> export) || !export.equals(glb.metadata().get("glb"))
                || !(export.get("bytes") instanceof Number bytes)
                || !(bytes instanceof Integer || bytes instanceof Long) || bytes.longValue() != glb.sizeBytes()
                || !"model/gltf-binary".equals(glb.contentType()) || !"video/mp4".equals(video.contentType())
                || !glb.sha256().equals(glb.metadata().get("resultSha256"))
                || !video.sha256().equals(video.metadata().get("resultSha256"))) return false;
        for (String key : List.of("requestId", "specSha256", "frameSetSha256")) {
            if (!(document.get(key) instanceof String value) || value.isBlank()
                    || !value.equals(manifest.metadata().get(key)) || !value.equals(video.metadata().get(key))
                    || !value.equals(glb.metadata().get(key))) return false;
        }
        for (String key : List.of("sourceOperationReferences", "localPlanBinding", "coordinateProfileBinding",
                "localProfileBinding", "profile", "profileConfigurationDigest", "requestFingerprint",
                "projectBinding", "sourceVersions", "coordinateFrame", "encoder", "qualificationDisposition",
                "p1OperationDisposition")) {
            boolean bound = manifest.metadata().containsKey(key) || video.metadata().containsKey(key)
                    || glb.metadata().containsKey(key);
            if (!bound) continue; // Preserve readback of artifacts written before the DEV_ONLY binding fields existed.
            Object value = document.get(key);
            if (value == null || !sameCanonicalValue(value, manifest.metadata().get(key))
                    || !sameCanonicalValue(value, video.metadata().get(key))
                    || !sameCanonicalValue(value, glb.metadata().get(key))) return false;
        }
        if (manifest.metadata().containsKey("localProfileBinding")
                && !profileBindingMatches(document)) return false;
        return true;
    }

    private static boolean matchesCanonicalOperationLineage(Map<String, Object> document, MediaArtifact manifest,
            MediaArtifact video, MediaArtifact glb, MediaArtifact scene) {
        Object rawJobId = manifest.metadata().get("canonicalJobId");
        Object rawSnapshotDigest = manifest.metadata().get("canonicalOperationSnapshotDigest");
        if (!(rawJobId instanceof String jobId) || !(rawSnapshotDigest instanceof String snapshotDigest)) {
            return rawJobId == null && rawSnapshotDigest == null && document.get("canonicalOperation") == null;
        }
        if (scene == null || !jobId.equals(scene.metadata().get("canonicalJobId"))
                || !snapshotDigest.equals(scene.metadata().get("canonicalOperationSnapshotDigest"))
                || !jobId.equals(video.metadata().get("canonicalJobId"))
                || !jobId.equals(glb.metadata().get("canonicalJobId"))
                || !snapshotDigest.equals(video.metadata().get("canonicalOperationSnapshotDigest"))
                || !snapshotDigest.equals(glb.metadata().get("canonicalOperationSnapshotDigest"))
                || !(document.get("canonicalOperation") instanceof Map<?, ?> operation)
                || !"DEV_ONLY".equals(operation.get("scope"))
                || !jobId.equals(operation.get("jobId"))
                || !snapshotDigest.equals(operation.get("snapshotDigest"))
                || !CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF
                        .equals(operation.get("operationRef"))
                || !artifactRef(scene).equals(document.get("scene"))
                || !(manifest.metadata().get("siblings") instanceof Map<?, ?> siblings)
                || !artifactRef(scene).equals(siblings.get("scene"))
                || !(operation.get("stageBindings") instanceof List<?> stages) || stages.size() != 3) {
            return false;
        }
        MediaArtifact[] outputs = {scene, video, glb};
        for (int index = 0; index < stages.size(); index++) {
            if (!(stages.get(index) instanceof Map<?, ?> stage)) return false;
            MediaArtifact output = outputs[index];
            Object version = stage.get("operationVersion");
            if (!Objects.equals(stage.get("operationRef"), output.metadata().get("operationRef"))
                    || !(version instanceof Number number) || number.longValue() != 1L
                    || !sameCanonicalValue(stage.get("binding"), output.metadata().get("operationBinding"))) {
                return false;
            }
        }
        List<Map<String, Object>> exactSceneInput = List.of(outputRef(
                "scene", "versioned-animation-scene-or-edit", scene));
        return sameCanonicalValue(exactSceneInput, video.metadata().get("canonicalOperationInputVersionRefs"))
                && sameCanonicalValue(exactSceneInput, glb.metadata().get("canonicalOperationInputVersionRefs"));
    }

    private static boolean sameCanonicalValue(Object left, Object right) {
        if (left == null || right == null) return left == right;
        return MediaJobRequestFingerprint.canonicalJson(left).equals(MediaJobRequestFingerprint.canonicalJson(right));
    }

    private static boolean profileBindingMatches(Map<String, Object> document) {
        Object bindingValue = document.get("localProfileBinding");
        if (!(bindingValue instanceof Map<?, ?> binding)
                || !"DEV_ONLY".equals(binding.get("scope"))
                || !"LOCAL_DERIVED_FROM_VALIDATED_SPEC".equals(binding.get("issuanceDisposition"))
                || !Objects.equals(document.get("localPlanBinding"), binding.get("sourcePlanBinding"))) return false;
        String expectedDigest = profileConfigurationDigest(document);
        return expectedDigest != null
                && expectedDigest.equals(binding.get("configurationDigest"))
                && expectedDigest.equals(document.get("profileConfigurationDigest"));
    }

    private static String profileConfigurationDigest(Map<String, Object> document) {
        Object profile = document.get("profile");
        Object coordinateFrame = document.get("coordinateFrame");
        Object coordinateProfile = document.get("coordinateProfileBinding");
        Object encoder = document.get("encoder");
        if (!(document.get("localPlanBinding") instanceof Map<?, ?>)
                || !(profile instanceof Map<?, ?>) || !(coordinateFrame instanceof Map<?, ?>)
                || !(coordinateProfile instanceof Map<?, ?>) || !(encoder instanceof Map<?, ?>)) return null;
        return "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(MediaJobRequestFingerprint.canonicalJson(Map.of(
                "sourcePlanBinding", document.get("localPlanBinding"),
                "outputProfile", profile,
                "coordinateFrame", coordinateFrame,
                "coordinateProfileBinding", coordinateProfile,
                "encoder", encoder)));
    }

    private Optional<MediaArtifact> sibling(String tenantId, String principalId, Object ref, String kind) {
        if (!(ref instanceof Map<?, ?> map) || !(map.get("artifactId") instanceof String id)
                || !(map.get("artifactVersionId") instanceof String version)) return Optional.empty();
        return runtime.artifact(tenantId, principalId, new MediaArtifactVersionReference(id, version))
                .filter(artifact -> artifact.artifactId().equals(id) && artifact.versionId().equals(version)
                        && SCHEMA.equals(artifact.metadata().get("rigSchema")) && kind.equals(artifact.metadata().get("kind")));
    }

    private Map<String, Object> readManifest(String tenantId, String principalId, MediaArtifact manifest) {
        if (manifest.sizeBytes() > MAX_DOCUMENT_BYTES) {
            throw new RigRefusedException(422, "RIG_MANIFEST_TOO_LARGE", "the manifest exceeds the byte ceiling", Map.of());
        }
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) Math.max(1, manifest.sizeBytes()));
        try {
            runtime.copyArtifactContent(tenantId, principalId, manifest.artifactId(), manifest.version(), content,
                    MAX_DOCUMENT_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            byte[] bytes = content.toByteArray();
            if (bytes.length != manifest.sizeBytes()
                    || !manifest.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes))) {
                throw new IOException("rig manifest content does not match its registered artifact");
            }
            return JSON.readValue(bytes, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof MediaDevProjectRenderRuntime.SourceVersionUnavailableException missing) throw missing;
            throw new RigRefusedException(422, "RIG_MANIFEST_INVALID", "the stored manifest is not a readable JSON document",
                    Map.of());
        }
    }

    static Map<String, Object> lineageOf(MediaArtifact artifact) {
        Map<String, Object> lineage = new LinkedHashMap<>();
        for (String key : LINEAGE_KEYS) {
            if (artifact.metadata().containsKey(key)) lineage.put(key, artifact.metadata().get(key));
        }
        return lineage;
    }

    /** Projects sanitizer-reserved media keys only in the persisted J13 operation result lineage. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> projectJ13ResultLineage(Map<String, Object> lineage) {
        return (Map<String, Object>) projectJ13VideoKeys(lineage);
    }

    private static Object projectJ13VideoKeys(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> projected = new LinkedHashMap<>();
            map.forEach((rawKey, rawValue) -> {
                if (!(rawKey instanceof String key)) {
                    throw new IllegalArgumentException("J13 result lineage keys must be strings");
                }
                String projectedKey = "video".equals(key) ? "videoOutput" : key;
                if (projected.containsKey(projectedKey)) {
                    throw new IllegalArgumentException("J13 result lineage key projection collides");
                }
                projected.put(projectedKey, projectJ13VideoKeys(rawValue));
            });
            return Map.copyOf(projected);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(MediaDevRigRuntime::projectJ13VideoKeys).toList();
        }
        if (value != null && value.getClass().isArray()) {
            List<Object> projected = new ArrayList<>(java.lang.reflect.Array.getLength(value));
            for (int index = 0; index < java.lang.reflect.Array.getLength(value); index++) {
                projected.add(projectJ13VideoKeys(java.lang.reflect.Array.get(value, index)));
            }
            return List.copyOf(projected);
        }
        return value;
    }

    // ------------------------------------------------------------------ render

    Render render(MediaDevProjectRenderRuntime.RegistrationContext context, RenderRequest request) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(request, "request");
        if (!context.requestId().equals(request.requestId())) {
            throw new SecurityException("rig request does not match its server-resolved registration context");
        }
        String key = requestKey(context.tenantId(), context.principalId(), context.workspaceId(), request.requestId());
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
        Objects.requireNonNull(request, "request");
        // Parse, joint limits and budgets first: an invalid spec costs no permit, no lookup and no rights call.
        MediaDevRigSpec.Parsed parsed = MediaDevRigSpec.parse(tenantId, request.spec());
        requireNotCancelled(cancellation);
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE, "rig_render", tenantId,
                () -> renderAdmitted(context, tenantId, principalId, request, parsed, cancellation));
    }

    private Render renderAdmitted(MediaDevProjectRenderRuntime.RegistrationContext context,
                                  String tenantId, String principalId, RenderRequest request,
                                  MediaDevRigSpec.Parsed parsed, MediaDevRenderCancellation cancellation) {
        requireNotCancelled(cancellation);
        List<ResolvedAsset> assets = resolveAssets(context, tenantId, principalId, parsed, cancellation);
        ProjectBinding projectBinding = request.projectBinding() == null ? null
                : requireProjectSourceBinding(request, tenantId, parsed, assets);
        String sourceFingerprint = requestFingerprint(context, request, parsed, projectBinding, assets);
        String requestFingerprint = request.canonicalExecution() == null
                ? sourceFingerprint : canonicalOperationFingerprint(sourceFingerprint);
        if (request.canonicalExecution() != null) {
            CreativeOperationSubmissionSnapshot retained = request.canonicalExecution().snapshot();
            CreativeOperationSubmissionSnapshot expected = creativeOperationSnapshot(context, request, parsed,
                    projectBinding, requestFingerprint.substring("sha256:".length()));
            if (!requestFingerprint.equals("sha256:" + retained.requestFingerprint())
                    || !expected.samePersistedValue(retained)
                    || !request.canonicalExecution().jobId().equals(runtime.job(tenantId, principalId,
                            request.canonicalExecution().jobId()).map(ProcessingJob::jobId).orElse(null))) {
                throw new SecurityException("J13 render does not match its retained canonical operation snapshot");
            }
        }
        String fingerprint = requestFingerprint.substring("sha256:".length());
        return ledger.run(tenantId, principalId, LANE, request.requestId(), fingerprint,
                outputs -> replay(context, tenantId, principalId, request.requestId(), parsed.specSha256(),
                        outputs),
                () -> produce(context, tenantId, principalId, request, requestFingerprint, parsed, assets,
                        projectBinding, cancellation),
                render -> List.of(
                        new OutputRef("manifest", render.manifest().artifactId(), render.manifest().versionId()),
                        new OutputRef("video", render.video().artifactId(), render.video().versionId()),
                        new OutputRef("glb", render.glb().artifactId(), render.glb().versionId())),
                RigRequestReusedException::new);
    }

    private String requestFingerprint(MediaDevProjectRenderRuntime.RegistrationContext context,
                                      RenderRequest request, MediaDevRigSpec.Parsed parsed,
                                      ProjectBinding projectBinding, List<ResolvedAsset> assets) {
        StringBuilder assetDigests = new StringBuilder();
        for (ResolvedAsset asset : assets) {
            assetDigests.append(asset.ref().id()).append('=').append(asset.artifact().artifactId()).append('@')
                    .append(asset.artifact().versionId()).append('#').append(asset.artifact().sha256()).append(';');
        }
        String fingerprint = projectBinding == null
                ? MediaDevRequestLedger.fingerprint(SCHEMA, context.tenantId(), context.principalId(),
                        context.workspaceId(), request.requestId(), "LOCAL_INLINE_SPEC", parsed.specSha256(),
                        MediaDevRigSpec.FRAME_REF, MediaDevRigSpec.FRAME_VERSION, request.crf(),
                        assetDigests.toString(), ffmpegVersion())
                : MediaDevRequestLedger.fingerprint(SCHEMA, context.tenantId(), context.principalId(),
                        context.workspaceId(), request.requestId(), projectBinding.projectId(),
                        projectBinding.revisionId(), projectBinding.revisionDigest(),
                        projectBinding.rigSpec().artifactId(), projectBinding.rigSpec().versionId(),
                        projectBinding.rigSpec().sha256(), projectBinding.animationIntentDigest(), parsed.specSha256(),
                        MediaDevRigSpec.FRAME_REF, MediaDevRigSpec.FRAME_VERSION, request.crf(),
                        assetDigests.toString());
        return "sha256:" + fingerprint;
    }

    record CanonicalOperationResponse(int httpStatus, Map<String, Object> body) {
        CanonicalOperationResponse { body = Map.copyOf(body); }
    }

    /** Executes the exact DEV-only J13 rig operation under the durable creative-job lifecycle. */
    CanonicalOperationResponse bindCanonicalOperation(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                       RenderRequest request) {
        if (!context.requestId().equals(request.requestId())) {
            throw new SecurityException("rig operation binding does not match its server-resolved request context");
        }
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        MediaDevRigSpec.Parsed parsed = MediaDevRigSpec.parse(context.tenantId(), request.spec());
        List<ResolvedAsset> assets = resolveAssets(context, context.tenantId(), context.principalId(), parsed,
                new MediaDevRenderCancellation());
        ProjectBinding projectBinding = requireProjectSourceBinding(request, context.tenantId(), parsed, assets);
        String sourceFingerprint = requestFingerprint(context, request, parsed, projectBinding, assets);
        String requestFingerprint = canonicalOperationFingerprint(sourceFingerprint);
        CreativeOperationSubmissionSnapshot snapshot = creativeOperationSnapshot(context, request, parsed,
                projectBinding, requestFingerprint.substring("sha256:".length()));
        revalidateCurrentProjectRevision(request);
        final ProcessingJob accepted;
        try {
            accepted = runtime.createCreativeOperationJob(snapshot, context.authenticatedPrincipal(),
                    context.workspaceId());
        } catch (MediaRuntime.CreativeOperationStoreUnavailableException unavailable) {
            throw new RigRefusedException(503, "RIG_CANONICAL_JOB_UNAVAILABLE",
                    "the canonical creative operation requires the existing durable Media job store", Map.of());
        }
        CreativeOperationSubmissionSnapshot retained = runtime.creativeOperationSnapshot(context.tenantId(),
                context.principalId(), context.workspaceId(), accepted.jobId()).orElse(null);
        if (retained == null || !snapshot.samePersistedValue(retained)) {
            throw new RigRefusedException(503, "RIG_CANONICAL_JOB_UNAVAILABLE",
                    "the exact project-bound operation snapshot could not be read back", Map.of());
        }
        if (accepted.status() == JobStatus.COMPLETED) {
            Map<String, Object> retainedResult = runtime.verifiedDevJ13RigOperationResult(accepted).orElseThrow(() ->
                    new RigRefusedException(503, "RIG_CANONICAL_JOB_UNAVAILABLE",
                            "the completed J13 result could not be verified from durable output bytes", Map.of()));
            if (!snapshot.samePersistedValue(runtime.creativeOperationSnapshot(context.tenantId(), context.principalId(),
                    context.workspaceId(), accepted.jobId()).orElse(null))) {
                throw new RigRefusedException(503, "RIG_CANONICAL_JOB_UNAVAILABLE",
                        "the completed J13 job no longer matches its exact accepted snapshot", Map.of());
            }
            return canonicalOperationResponse(accepted, snapshot, retainedResult, true, 200);
        }
        if (accepted.status() == JobStatus.OUTCOME_UNKNOWN) {
            throw new RigRefusedException(503, "RIG_CANONICAL_OUTCOME_UNKNOWN",
                    "the durable J13 job has an unresolved prior execution; retry the identical requestId", Map.of(
                            "jobId", accepted.jobId(), "status", accepted.status().name()));
        }
        if (accepted.status() == JobStatus.FAILED || accepted.status() == JobStatus.CANCELLED) {
            throw new RigRefusedException(409, "RIG_CANONICAL_JOB_TERMINAL",
                    "the canonical J13 job is terminal and cannot be executed again", Map.of(
                            "jobId", accepted.jobId(), "status", accepted.status().name()));
        }
        ProcessingJob claimed = runtime.claimCreativeOperationJob(accepted).orElse(null);
        if (claimed == null) {
            ProcessingJob current = runtime.job(context.tenantId(), context.principalId(), accepted.jobId())
                    .orElse(accepted);
            return canonicalOperationResponse(current, snapshot,
                    Map.of("outcome", "PROCESSING", "scope", "DEV_ONLY"), true, 202);
        }
        try {
            RenderRequest canonicalRequest = new RenderRequest(request.requestId(), request.spec(), request.crf(),
                    projectBinding, new CanonicalExecution(claimed.jobId(), snapshot),
                    request.projectRevisionRevalidator());
            Render rendered = render(context, canonicalRequest);
            Map<String, Object> exactResult = j13OperationResult(claimed, snapshot, rendered);
            ProcessingJob completed = runtime.completeDevJ13RigRenderJob(claimed, snapshot, rendered, exactResult);
            Map<String, Object> readback = runtime.verifiedDevJ13RigOperationResult(completed).orElseThrow(() ->
                    new RigRefusedException(503, "RIG_CANONICAL_JOB_UNAVAILABLE",
                            "the terminal J13 output identities and bytes could not be read back exactly", Map.of()));
            return canonicalOperationResponse(completed, snapshot, readback, rendered.replayed(),
                    rendered.replayed() ? 200 : 201);
        } catch (RigCancelledException cancelled) {
            runtime.retryCreativeOperationJobAfterNoOutput(claimed);
            throw cancelled;
        } catch (RigOutcomeUnknownException uncertain) {
            runtime.markCreativeOperationUnknown(claimed);
            throw uncertain;
        } catch (RigRegistrationFailedException ambiguousRegistration) {
            runtime.releaseCreativeOperationClaimForRecovery(claimed);
            throw ambiguousRegistration;
        } catch (RigRefusedException knownFailure) {
            runtime.failCreativeOperationJob(claimed, knownFailure.code());
            throw knownFailure;
        } catch (RuntimeException failure) {
            runtime.releaseCreativeOperationClaimForRecovery(claimed);
            throw failure;
        }
    }

    private static String canonicalOperationFingerprint(String sourceFingerprint) {
        return "sha256:" + MediaDevRequestLedger.fingerprint("media.dev.j13.canonical-operation.v1",
                sourceFingerprint, CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF, 1L);
    }

    private static void revalidateCurrentProjectRevision(RenderRequest request) {
        if (request.projectBinding() == null) return;
        if (request.projectRevisionRevalidator() == null) {
            throw new RigRefusedException(503, "RIG_PROJECT_AUTHORITY_UNAVAILABLE",
                    "the current project revision could not be revalidated at the J13 effect boundary", Map.of());
        }
        request.projectRevisionRevalidator().revalidate(request.projectBinding());
    }

    private static CanonicalOperationResponse canonicalOperationResponse(ProcessingJob job,
            CreativeOperationSubmissionSnapshot snapshot, Map<String, Object> result, boolean replayed, int status) {
        return new CanonicalOperationResponse(status, Map.ofEntries(
                Map.entry("schema", "media.dev.j13-rig-operation-result.v1"),
                Map.entry("scope", "DEV_ONLY"), Map.entry("jobId", job.jobId()),
                Map.entry("requestId", job.requestId()),
                Map.entry("requestFingerprint", job.requestFingerprint()),
                Map.entry("jobStatus", job.status().name()),
                Map.entry("outcome", result.getOrDefault("outcome", "PROCESSING")),
                Map.entry("operationRef", snapshot.operationRef()),
                Map.entry("operationVersion", snapshot.operationVersion()),
                Map.entry("snapshotVersion", snapshot.version()),
                Map.entry("snapshotDigest", creativeSnapshotDigest(snapshot)),
                Map.entry("projectId", snapshot.projectId()),
                Map.entry("projectRevisionId", snapshot.projectRevisionId()),
                Map.entry("projectRevisionDigest", snapshot.projectRevisionDigest()),
                Map.entry("outputVersionRefs", result.getOrDefault("outputVersionRefs", List.of())),
                Map.entry("result", result), Map.entry("replayed", replayed)));
    }

    private Map<String, Object> j13OperationResult(ProcessingJob job,
            CreativeOperationSubmissionSnapshot snapshot, Render render) {
        if (render.scene() == null) {
            throw new IllegalStateException("canonical J13 render is missing its exact scene descriptor artifact");
        }
        Map<String, Object> sceneRef = outputRef("scene", "versioned-animation-scene-or-edit", render.scene());
        Map<String, Object> videoRef = outputRef("video", "declared-animation-output-artifact", render.video());
        Map<String, Object> glbRef = outputRef("glb", "governed-artifact-reference-or-lifecycle-observation", render.glb());
        return Map.ofEntries(Map.entry("schema", "media.dev.j13-rig-operation-result.v1"),
                Map.entry("scope", "DEV_ONLY"), Map.entry("outcome", "DEV_ONLY_SUCCEEDED"),
                Map.entry("jobId", job.jobId()), Map.entry("requestId", job.requestId()),
                Map.entry("requestFingerprint", "sha256:" + job.requestFingerprint()),
                Map.entry("operationRef", snapshot.operationRef()), Map.entry("operationVersion", snapshot.operationVersion()),
                Map.entry("snapshotDigest", creativeSnapshotDigest(snapshot)),
                Map.entry("project", Map.of("projectId", snapshot.projectId(),
                        "revisionId", snapshot.projectRevisionId(), "revisionDigest", snapshot.projectRevisionDigest(),
                        "workspaceId", snapshot.workspaceId())),
                Map.entry("sourceVersions", projectSourceRefs(snapshot)),
                Map.entry("profiles", snapshot.stages().stream().map(stage -> Map.of(
                        "operationRef", stage.operationRef(), "profileRef", stage.profileRef(),
                        "profileVersion", stage.profileVersion(),
                        "configurationDigest", stage.profileConfigurationDigest(),
                        "binding", stage.binding())).toList()),
                Map.entry("stageResults", List.of(
                        Map.of("operationRef", snapshot.stages().get(0).operationRef(), "operationVersion", 1,
                                "disposition", "DEV_ONLY_SUCCEEDED", "output", sceneRef,
                                "resultDigest", "sha256:" + render.scene().sha256()),
                        Map.of("operationRef", snapshot.stages().get(1).operationRef(), "operationVersion", 1,
                                "disposition", "DEV_ONLY_SUCCEEDED", "output", videoRef,
                                "resultDigest", "sha256:" + render.video().sha256()),
                        Map.of("operationRef", snapshot.stages().get(2).operationRef(), "operationVersion", 1,
                                "disposition", "DEV_ONLY_SUCCEEDED", "output", glbRef,
                                "resultDigest", "sha256:" + render.glb().sha256()))),
                Map.entry("outputs", List.of(
                        sceneRef,
                        outputRef("manifest", "media.dev.rig-render-manifest.v1", render.manifest()),
                        outputRef("video", "declared-animation-output-artifact", render.video()), glbRef)),
                Map.entry("outputVersionRefs", List.of(render.scene(), render.manifest(), render.video(), render.glb()).stream()
                        .map(output -> output.artifactId() + "@" + output.versionId()).sorted().toList()),
                Map.entry("frameSetSha256", render.manifestDocument().get("frameSetSha256")),
                Map.entry("lineage", projectJ13ResultLineage(Map.of(
                        "manifest", lineageOf(render.manifest()),
                        "scene", lineageOf(render.scene()), "video", render.videoLineage(), "glb", render.glbLineage()))),
                Map.entry("p1AdmissionDisposition", "NOT_ADMITTED"),
                Map.entry("qualificationDisposition", "NOT_EVALUATED"));
    }

    private static Map<String, Object> outputRef(String slotId, String artifactType, MediaArtifact artifact) {
        return Map.of("slotId", slotId, "artifactType", artifactType, "artifactId", artifact.artifactId(),
                "versionId", artifact.versionId(), "sha256", "sha256:" + artifact.sha256(),
                "mediaType", artifact.contentType(), "byteLength", artifact.sizeBytes());
    }

    private static List<Map<String, Object>> projectSourceRefs(CreativeOperationSubmissionSnapshot snapshot) {
        return snapshot.stages().getFirst().inputs().stream().map(input -> Map.<String, Object>of(
                "slotId", input.slotId(), "artifactId", input.artifactId(), "versionId", input.versionId(),
                "sha256", input.sha256(), "mediaType", input.mediaType())).toList();
    }

    CreativeOperationSubmissionSnapshot creativeOperationSnapshot(
            MediaDevProjectRenderRuntime.RegistrationContext context, RenderRequest request,
            MediaDevRigSpec.Parsed parsed, ProjectBinding projectBinding, String requestFingerprint) {
        List<Map<String, Object>> textureVersions = new ArrayList<>();
        if (projectBinding.orderedSourceVersions().size() != parsed.assets().size() + 1) {
            throw new IllegalArgumentException("J13 snapshot requires every exact registered rig and texture source");
        }
        for (int index = 0; index < parsed.assets().size(); index++) {
            MediaDevRigSpec.AssetRef assetRef = parsed.assets().get(index);
            ExactSourceVersion source = projectBinding.orderedSourceVersions().get(index + 1);
            if (!assetRef.artifactId().equals(source.artifactId())
                    || !assetRef.artifactVersionId().equals(source.versionId())
                    || !projectBinding.tenantId().equals(source.tenantId())) {
                throw new IllegalArgumentException("J13 texture lineage differs from the exact project source version");
            }
            textureVersions.add(Map.of(
                    "slotId", assetRef.id(), "artifactId", source.artifactId(), "versionId", source.versionId(),
                    "sha256", "sha256:" + source.sha256(), "mediaType", source.mediaType(),
                    "byteLength", source.byteLength()));
        }
        Map<String, Object> planDefinition = Map.ofEntries(
                Map.entry("planProfileDecisionRef", J13_PLAN_PROFILE_DECISION_REF),
                Map.entry("schemaRef", MediaDevRigSpec.SCHEMA),
                Map.entry("sourceArtifactId", projectBinding.rigSpec().artifactId()),
                Map.entry("sourceArtifactVersionId", projectBinding.rigSpec().versionId()),
                Map.entry("sourceContentSha256", "sha256:" + projectBinding.rigSpec().sha256()),
                Map.entry("sourceSpecCanonicalSha256", "sha256:" + parsed.specSha256()),
                Map.entry("projectId", projectBinding.projectId()),
                Map.entry("projectRevisionId", projectBinding.revisionId()),
                Map.entry("projectRevisionRef", projectBinding.sourceProjectRevisionRef()),
                Map.entry("projectRevisionDigest", projectBinding.revisionDigest()),
                Map.entry("animationIntentDigest", projectBinding.animationIntentDigest()),
                Map.entry("coordinateFrameRef", MediaDevRigSpec.FRAME_REF),
                Map.entry("coordinateFrameVersion", MediaDevRigSpec.FRAME_VERSION),
                Map.entry("orderedTextureVersions", List.copyOf(textureVersions)),
                Map.entry("scope", "DEV_ONLY"));
        String planDigest = jsonDigest(planDefinition);
        String planVersion = "dev-sha256:" + planDigest.substring("sha256:".length());
        String planRef = "media.dev.j13.geometry-plan." + planDigest.substring("sha256:".length(), 38);
        Map<String, Object> localPlan = new LinkedHashMap<>(planDefinition);
        localPlan.put("planRef", planRef);
        localPlan.put("planVersion", planVersion);
        localPlan.put("planDigest", planDigest);
        localPlan.put("planIssuanceDisposition", "DEV_ONLY_DERIVED_IMMUTABLE_BINDING_NOT_P1_ISSUED");

        Map<String, Object> coordinateBinding = new LinkedHashMap<>();
        coordinateBinding.put("profileRef", MediaDevRigSpec.FRAME_REF);
        coordinateBinding.put("profileVersionRef", MediaDevRigSpec.FRAME_VERSION);
        coordinateBinding.put("versionedProfileRef", MediaDevRigSpec.FRAME_REF + "@" + MediaDevRigSpec.FRAME_VERSION);
        coordinateBinding.put("handedness", "RIGHT_HANDED");
        coordinateBinding.put("axisDirections", List.of("POS_X", "POS_Y", "POS_Z"));
        coordinateBinding.put("upAxis", "Y");
        coordinateBinding.put("positionUnitRef", SpatialRigEngine.GLB_METRE_UNIT_REF);
        coordinateBinding.put("orientationUnitRef", SpatialRigEngine.GLB_QUATERNION_UNIT_REF);
        coordinateBinding.put("format", "GLB_2_0_BINARY");
        coordinateBinding.put("timeEncoding", "FLOAT32_SECONDS");
        coordinateBinding.put("lossDisposition", "FLOAT32_APPROXIMATION");
        coordinateBinding.put("qualificationDisposition", "NOT_EVALUATED");

        Map<String, Object> sceneBinding = new LinkedHashMap<>();
        sceneBinding.put("animationIntent", projectBinding.animationIntent());
        sceneBinding.put("animationIntentDigest", projectBinding.animationIntentDigest());
        sceneBinding.put("rigSpecArtifactId", projectBinding.rigSpec().artifactId());
        sceneBinding.put("rigSpecVersionId", projectBinding.rigSpec().versionId());
        sceneBinding.put("rigSpecSha256", "sha256:" + projectBinding.rigSpec().sha256());
        sceneBinding.put("projectRevisionRef", projectBinding.sourceProjectRevisionRef());
        sceneBinding.put("projectRevisionDigest", projectBinding.revisionDigest());
        sceneBinding.put("geometryPlanBinding", localPlan);
        sceneBinding.put("orderedTextureVersions", textureVersions);
        sceneBinding.put("requestEnvelope", Map.of(
                "requestId", request.requestId(), "parameters", Map.of(),
                "input1", Map.of("artifactType", "animation-intent",
                        "payload", Map.of("text", projectBinding.animationIntent())),
                "input2", Map.of("artifactType", "optional-rig-scene-or-media-references",
                        "payload", Map.of("kind", "media-references",
                                "artifactId", projectBinding.rigSpec().artifactId(),
                                "versionId", projectBinding.rigSpec().versionId(),
                                "sourceRef", new MediaArtifactVersionReference(
                                        projectBinding.rigSpec().artifactId(),
                                        projectBinding.rigSpec().versionId()).canonicalRef()))));
        sceneBinding.put("coordinateProfileBinding", coordinateBinding);
        sceneBinding.put("profileBindingDisposition", "DEV_ONLY_DERIVED_VERSION_NOT_P1_ISSUED");
        sceneBinding.put("outputDisposition", "NOT_ADMITTED_NO_P1_SCENE_RESULT");
        String sceneProfileRef = "media.capability-profile.media-animation";
        Map<String, Object> sceneProfile = derivedProfile(sceneProfileRef, "animation-3d", sceneBinding);
        sceneBinding.put("derivedProfile", sceneProfile);
        List<CreativeInputVersionRef> sceneInputs = new ArrayList<>();
        sceneInputs.add(input("rig-spec", "optional-rig-scene-or-media-references", projectBinding.rigSpec()));
        for (int index = 0; index < parsed.assets().size(); index++) {
            sceneInputs.add(input("texture-" + index, "project-texture-source",
                    projectBinding.orderedSourceVersions().get(index + 1)));
        }
        CreativeOperationStageSnapshot scene = new CreativeOperationStageSnapshot(
                CreativeOperationSubmissionSnapshot.ANIMATION_3D_OPERATION_REF, 1,
                sceneInputs,
                (String) sceneProfile.get("profileId"), (String) sceneProfile.get("profileVersion"),
                (String) sceneProfile.get("profileConfigurationDigest"),
                sceneBinding, List.of(new CreativeOutputSlot("scene", "versioned-animation-scene-or-edit",
                        "versioned-animation-scene", "application/json")));

        Map<String, Object> requestedOutputProfile = new LinkedHashMap<>();
        requestedOutputProfile.put("width", parsed.width());
        requestedOutputProfile.put("height", parsed.height());
        requestedOutputProfile.put("fpsNumerator", parsed.fpsNumerator());
        requestedOutputProfile.put("fpsDenominator", parsed.fpsDenominator());
        requestedOutputProfile.put("frameCount", parsed.frameCount());
        requestedOutputProfile.put("codec", "libx264");
        requestedOutputProfile.put("pixelFormat", "yuv420p");
        requestedOutputProfile.put("crf", request.crf());
        Map<String, Object> videoProfile = derivedProfile(
                "media.capability-profile.media-animation-output", "composited-video", requestedOutputProfile);
        Map<String, Object> videoBinding = Map.ofEntries(
                Map.entry("sceneInputSlotRef", "scene"),
                Map.entry("requestedOutputProfile", requestedOutputProfile),
                Map.entry("requestedOutputProfileId", videoProfile.get("profileId")),
                Map.entry("requestedOutputProfileVersion", videoProfile.get("profileVersion")),
                Map.entry("requestedOutputProfileDisposition", "DEV_ONLY_DERIVED_VERSION_NOT_P1_ISSUED"),
                Map.entry("planProfileDecisionRef", J13_PLAN_PROFILE_DECISION_REF),
                Map.entry("requestEnvelope", Map.of(
                        "requestId", request.requestId(), "parameters", Map.of(),
                        "input1", Map.of("artifactType", "versioned-animation-scene",
                                "sourceOutputSlotRef", "scene"),
                        "input2", Map.of("artifactType", "requested-output-profile",
                                "payload", Map.of("profileId", videoProfile.get("profileId"),
                                        "profileVersion", videoProfile.get("profileVersion"))))),
                Map.entry("profileConfigurationDigest", videoProfile.get("profileConfigurationDigest")),
                Map.entry("projectRevisionRef", projectBinding.sourceProjectRevisionRef()),
                Map.entry("projectRevisionDigest", projectBinding.revisionDigest()),
                Map.entry("outputDisposition", "NOT_ADMITTED_NO_P1_VIDEO_RESULT"));
        CreativeOperationStageSnapshot video = new CreativeOperationStageSnapshot(
                CreativeOperationSubmissionSnapshot.COMPOSITED_VIDEO_OPERATION_REF, 1,
                List.of(priorOutput("scene", "versioned-animation-scene", "application/json")),
                (String) videoProfile.get("profileId"),
                (String) videoProfile.get("profileVersion"),
                (String) videoProfile.get("profileConfigurationDigest"),
                videoBinding, List.of(new CreativeOutputSlot("video", "declared-animation-output-artifact",
                        "declared-animation-output-artifact", "video/mp4")));

        Map<String, Object> glbProfileConfig = Map.ofEntries(
                Map.entry("format", "GLB_2_0_BINARY"), Map.entry("coordinateFrame", coordinateBinding),
                Map.entry("sourceSpecArtifactId", projectBinding.rigSpec().artifactId()),
                Map.entry("sourceSpecVersionId", projectBinding.rigSpec().versionId()),
                Map.entry("geometryPlanRef", planRef), Map.entry("geometryPlanVersion", planVersion),
                Map.entry("planProfileDecisionRef", J13_PLAN_PROFILE_DECISION_REF),
                Map.entry("decisionRef", J13_SPATIAL_PROFILE_DECISION_REF),
                Map.entry("axisConventionRef", J13_AXIS_CONVENTION_REF),
                Map.entry("unitRegistryRef", J13_UNIT_REGISTRY_REF),
                Map.entry("lossPolicyRef", J13_LOSS_POLICY_REF),
                Map.entry("float32LossFields", List.of("animation.inputTimeSeconds",
                        "animation.outputTranslation", "animation.outputRotation")),
                Map.entry("outputSlot", "glb"), Map.entry("scope", "DEV_ONLY"));
        Map<String, Object> glbProfile = derivedProfile(
                "media.dev.j13.spatial-export-format", "glb-export", glbProfileConfig);
        Map<String, Object> exportBinding = new LinkedHashMap<>();
        exportBinding.put("sourceArtifactRef", projectBinding.rigSpec().artifactId());
        String rigVersionRef = new MediaArtifactVersionReference(projectBinding.rigSpec().artifactId(),
                projectBinding.rigSpec().versionId()).canonicalRef();
        exportBinding.put("sourceArtifactVersionRef", rigVersionRef);
        exportBinding.put("sceneVersionSlotRef", "scene");
        exportBinding.put("rigVersionRef", rigVersionRef);
        exportBinding.put("sourceGeometryPlanRef", planRef);
        exportBinding.put("sourceGeometryPlanVersion", planVersion);
        exportBinding.put("sourceGeometryPlanDigest", planDigest);
        exportBinding.put("planProfileDecisionRef", J13_PLAN_PROFILE_DECISION_REF);
        exportBinding.put("sourceGeometryPlanRefDisposition", "DEV_ONLY_DERIVED_BINDING_NOT_P1_ISSUED");
        exportBinding.put("sourceSpecArtifactId", projectBinding.rigSpec().artifactId());
        exportBinding.put("sourceSpecVersionId", projectBinding.rigSpec().versionId());
        exportBinding.put("sourceSpecSha256", "sha256:" + parsed.specSha256());
        exportBinding.put("projectRevisionRef", projectBinding.sourceProjectRevisionRef());
        exportBinding.put("projectRevisionDigest", projectBinding.revisionDigest());
        exportBinding.put("coordinateProfileBinding", coordinateBinding);
        exportBinding.put("targetFormatProfileRef", glbProfile.get("profileId"));
        exportBinding.put("targetFormatProfileVersionRef", glbProfile.get("profileId") + "@"
                + glbProfile.get("profileVersion"));
        exportBinding.put("targetFormatProfileConfiguration", glbProfileConfig);
        exportBinding.put("targetFormatProfileConfigurationDigest", glbProfile.get("profileConfigurationDigest"));
        exportBinding.put("targetFormatProfileBindingDisposition", "DEV_ONLY_DERIVED_VERSION_NOT_P1_ISSUED");
        String coordinateSystemRef = MediaDevRigSpec.FRAME_REF + "@" + MediaDevRigSpec.FRAME_VERSION;
        String targetFormatProfileVersionRef = glbProfile.get("profileId") + "@" + glbProfile.get("profileVersion");
        Map<String, Object> spatialExportRequest = Map.ofEntries(
                Map.entry("requestId", request.requestId()),
                Map.entry("sourceArtifactRef", projectBinding.rigSpec().artifactId()),
                Map.entry("sourceArtifactVersionRef", rigVersionRef),
                Map.entry("sourceGeometryPlanRef", planRef),
                Map.entry("targetFormatProfileRef", glbProfile.get("profileId")),
                Map.entry("targetFormatProfileVersionRef", targetFormatProfileVersionRef),
                Map.entry("sourceCoordinateSystemRef", coordinateSystemRef),
                Map.entry("targetCoordinateSystemRef", coordinateSystemRef),
                Map.entry("sourceAxisConventionRef", J13_AXIS_CONVENTION_REF),
                Map.entry("targetAxisConventionRef", J13_AXIS_CONVENTION_REF),
                Map.entry("sourceUnitRegistryRef", J13_UNIT_REGISTRY_REF),
                Map.entry("targetUnitRegistryRef", J13_UNIT_REGISTRY_REF),
                Map.entry("lossPolicyRef", J13_LOSS_POLICY_REF));
        validateJ13SpatialExportBinding(spatialExportRequest, request.requestId(),
                projectBinding.rigSpec().artifactId(), rigVersionRef, planRef,
                (String) glbProfile.get("profileId"), targetFormatProfileVersionRef);
        exportBinding.put("decisionRef", J13_SPATIAL_PROFILE_DECISION_REF);
        exportBinding.put("requestEnvelope", spatialExportRequest);
        exportBinding.put("coordinateSystemRefs", Map.of(
                "source", coordinateSystemRef, "target", coordinateSystemRef,
                "disposition", "DEV_ONLY_PXD_253_EXACT_EQUAL_PROFILE_NO_CONVERSION"));
        exportBinding.put("axisConventionRefs", Map.of(
                "source", J13_AXIS_CONVENTION_REF, "target", J13_AXIS_CONVENTION_REF,
                "disposition", "DEV_ONLY_PXD_253_EXACT_EQUAL_PROFILE_NO_CONVERSION"));
        exportBinding.put("unitRegistryRefs", Map.of(
                "source", J13_UNIT_REGISTRY_REF, "target", J13_UNIT_REGISTRY_REF,
                "positionUnitRef", SpatialRigEngine.GLB_METRE_UNIT_REF,
                "orientationUnitRef", SpatialRigEngine.GLB_QUATERNION_UNIT_REF,
                "disposition", "DEV_ONLY_PXD_253_EXACT_EQUAL_PROFILE_NO_CONVERSION"));
        exportBinding.put("lossPolicyRef", J13_LOSS_POLICY_REF);
        exportBinding.put("lossPolicyDisposition", "DEV_ONLY_PXD_253_GLTF_FLOAT32_APPROXIMATION_ONLY");
        exportBinding.put("transformBindingsDisposition", "NOT_ADMITTED_UNQUALIFIED");
        exportBinding.put("orderedTextureVersions", textureVersions);
        // The composite-video operation owns the video slot. Spatial export has
        // exactly one output, matching its P1 result's outputArtifactVersionRef.
        exportBinding.put("outputSlots", List.of(
                Map.of("slotId", "glb", "artifactType", "governed-artifact-reference-or-lifecycle-observation",
                        "mediaType", "model/gltf-binary")));
        exportBinding.put("outputDisposition", "NOT_ADMITTED_NO_P1_SPATIAL_RESULT_OR_REGISTRATION_RECEIPT");
        exportBinding.put("qualificationDisposition", "NOT_EVALUATED");
        CreativeOperationStageSnapshot spatialExport = new CreativeOperationStageSnapshot(
                CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF, 1,
                List.of(input("source", "optional-rig-scene-or-media-references", projectBinding.rigSpec()),
                        priorOutput("scene", "versioned-animation-scene", "application/json")),
                (String) glbProfile.get("profileId"), (String) glbProfile.get("profileVersion"),
                (String) glbProfile.get("profileConfigurationDigest"),
                exportBinding, List.of(new CreativeOutputSlot("glb", "governed-artifact-reference-or-lifecycle-observation",
                        "governed-artifact-reference", "model/gltf-binary")));

        return new CreativeOperationSubmissionSnapshot(CreativeOperationSubmissionSnapshot.VERSION,
                request.requestId(), requestFingerprint,
                CreativeOperationSubmissionSnapshot.SPATIAL_EXPORT_OPERATION_REF, 1,
                context.tenantId(), context.principalId(), context.workspaceId(), projectBinding.projectId(),
                projectBinding.revisionId(), projectBinding.revisionDigest(), List.of(scene, video, spatialExport));
    }

    static void validateJ13SpatialExportReferences(Map<String, Object> request) {
        Map<String, String> expected = Map.ofEntries(
                Map.entry("sourceCoordinateSystemRef", MediaDevRigSpec.FRAME_REF + "@" + MediaDevRigSpec.FRAME_VERSION),
                Map.entry("targetCoordinateSystemRef", MediaDevRigSpec.FRAME_REF + "@" + MediaDevRigSpec.FRAME_VERSION),
                Map.entry("sourceAxisConventionRef", J13_AXIS_CONVENTION_REF),
                Map.entry("targetAxisConventionRef", J13_AXIS_CONVENTION_REF),
                Map.entry("sourceUnitRegistryRef", J13_UNIT_REGISTRY_REF),
                Map.entry("targetUnitRegistryRef", J13_UNIT_REGISTRY_REF),
                Map.entry("lossPolicyRef", J13_LOSS_POLICY_REF));
        if (request == null) throw new IllegalArgumentException("J13 PXD-253 spatial export references are required");
        for (Map.Entry<String, String> field : expected.entrySet()) {
            if (!field.getValue().equals(request.get(field.getKey()))) {
                throw new IllegalArgumentException("J13 PXD-253 spatial export reference is missing or unsupported: "
                        + field.getKey());
            }
        }
    }

    static void validateJ13SpatialExportBinding(Map<String, Object> request, String requestId,
                                                String sourceArtifactRef, String sourceArtifactVersionRef,
                                                String planRef, String profileRef, String profileVersionRef) {
        if (request == null) throw new IllegalArgumentException("J13 spatial export binding is required");
        Set<String> exactFields = Set.of("requestId", "sourceArtifactRef", "sourceArtifactVersionRef",
                "sourceGeometryPlanRef", "targetFormatProfileRef", "targetFormatProfileVersionRef",
                "sourceCoordinateSystemRef", "targetCoordinateSystemRef", "sourceAxisConventionRef",
                "targetAxisConventionRef", "sourceUnitRegistryRef", "targetUnitRegistryRef", "lossPolicyRef");
        if (!request.keySet().equals(exactFields)) {
            throw new IllegalArgumentException("J13 spatial export request fields must match its exact source contract");
        }
        Map<String, String> expected = Map.ofEntries(
                Map.entry("requestId", requestId),
                Map.entry("sourceArtifactRef", sourceArtifactRef),
                Map.entry("sourceArtifactVersionRef", sourceArtifactVersionRef),
                Map.entry("sourceGeometryPlanRef", planRef),
                Map.entry("targetFormatProfileRef", profileRef),
                Map.entry("targetFormatProfileVersionRef", profileVersionRef));
        for (Map.Entry<String, String> field : expected.entrySet()) {
            if (!field.getValue().equals(request.get(field.getKey()))) {
                throw new IllegalArgumentException("J13 spatial export binding mismatch: " + field.getKey());
            }
        }
        validateJ13SpatialExportReferences(request);
    }

    private static Map<String, Object> derivedProfile(String profileRef, String kind,
                                                       Map<String, Object> configuration) {
        Map<String, Object> descriptor = Map.of("scope", "DEV_ONLY", "profileRef", profileRef,
                "kind", kind, "configuration", configuration);
        String digest = jsonDigest(descriptor);
        String hex = digest.substring("sha256:".length());
        return Map.of("profileRef", profileRef, "profileId", "media.dev.j13." + kind + "." + hex.substring(0, 24),
                "profileVersion", "dev-sha256:" + hex, "profileConfigurationDigest", digest,
                "scope", "DEV_ONLY", "issuanceDisposition", "DEV_ONLY_DERIVED_NOT_P1_ISSUED");
    }

    private static CreativeInputVersionRef input(String slotId, String artifactType, ExactSourceVersion source) {
        return new CreativeInputVersionRef(slotId, artifactType, source.artifactId(), source.versionId(),
                "sha256:" + source.sha256(), source.mediaType(), "");
    }

    private static CreativeInputVersionRef priorOutput(String slotId, String artifactType, String mediaType) {
        return new CreativeInputVersionRef(slotId, artifactType, "", "", "", mediaType, slotId);
    }

    private static String jsonDigest(Object value) {
        return "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(MediaJobRequestFingerprint.canonicalJson(value));
    }

    private static Map<String, Object> snapshotJson(CreativeOperationSubmissionSnapshot snapshot) {
        try {
            return JSON.readValue(JSON.writeValueAsBytes(snapshot), new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new IllegalStateException("the immutable J13 operation snapshot could not be serialized", invalid);
        }
    }

    static String creativeSnapshotDigest(CreativeOperationSubmissionSnapshot snapshot) {
        return jsonDigest(snapshotJson(snapshot));
    }

    private static void bindCanonicalStage(Map<String, Object> lineage, RenderRequest request, int stageIndex) {
        bindCanonicalStage(lineage, request, stageIndex, null);
    }

    private static void bindCanonicalStage(Map<String, Object> lineage, RenderRequest request, int stageIndex,
            MediaArtifact sceneArtifact) {
        if (request.canonicalExecution() == null) return;
        CreativeOperationSubmissionSnapshot snapshot = request.canonicalExecution().snapshot();
        CreativeOperationStageSnapshot stage = snapshot.stages().get(stageIndex);
        lineage.put("canonicalJobId", request.canonicalExecution().jobId());
        lineage.put("canonicalOperationSnapshotDigest", creativeSnapshotDigest(snapshot));
        lineage.put("operationRef", stage.operationRef());
        lineage.put("operationBinding", stage.binding());
        if (stageIndex > 0) {
            if (sceneArtifact == null) throw new IllegalStateException("J13 downstream stage requires its exact scene output");
            lineage.put("canonicalOperationInputVersionRefs", List.of(outputRef(
                    "scene", "versioned-animation-scene-or-edit", sceneArtifact)));
        }
    }

    private static void bindCanonicalArtifact(Map<String, Object> lineage, RenderRequest request) {
        if (request.canonicalExecution() == null) return;
        lineage.put("canonicalJobId", request.canonicalExecution().jobId());
        lineage.put("canonicalOperationSnapshotDigest",
                creativeSnapshotDigest(request.canonicalExecution().snapshot()));
    }

    private ProjectBinding requireProjectSourceBinding(RenderRequest request, String tenantId,
                                                       MediaDevRigSpec.Parsed parsed, List<ResolvedAsset> assets) {
        ProjectBinding binding = request.projectBinding();
        if (binding == null || !tenantId.equals(binding.tenantId())) {
            throw new RigRefusedException(422, "RIG_PROJECT_BINDING_REQUIRED",
                    "a current DEV project revision and registered exact rig source are required", Map.of());
        }
        List<ExactSourceVersion> expected = new ArrayList<>();
        expected.add(binding.rigSpec());
        for (ResolvedAsset asset : assets) {
            expected.add(new ExactSourceVersion(tenantId, asset.artifact().artifactId(), asset.artifact().versionId(),
                    asset.artifact().sha256(), asset.artifact().contentType(), asset.artifact().sizeBytes()));
        }
        if (!expected.equals(binding.orderedSourceVersions())
                || binding.rigSpec().byteLength() > MAX_DOCUMENT_BYTES
                || !"application/json".equalsIgnoreCase(binding.rigSpec().mediaType())) {
            throw new RigRefusedException(409, "RIG_PROJECT_SOURCE_MISMATCH",
                    "the exact rig specification and texture versions do not match the bound project revision",
                    Map.of());
        }
        return binding;
    }

    /** Cancels only this principal's workspace-bound render before immutable output registration begins. */
    MediaDevRenderCancellation.CancelResult cancel(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                    String requestId) {
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        MediaDevRenderCancellation cancellation = inFlight.get(requestKey(context.tenantId(), context.principalId(),
                context.workspaceId(), requestId));
        return cancellation == null ? null : cancellation.cancel();
    }

    private static String requestKey(String tenantId, String principalId, String workspaceId, String requestId) {
        return tenantId + "\u0000" + principalId + "\u0000" + workspaceId + "\u0000" + requestId;
    }

    private static void requireNotCancelled(MediaDevRenderCancellation cancellation) {
        if (cancellation.isCancelled()) throw new RigCancelledException();
    }

    private Render replay(MediaDevProjectRenderRuntime.RegistrationContext context,
                          String tenantId, String principalId, String requestId, String specSha,
                          List<OutputRef> outputs) {
        if (outputs.size() != 3 || !"manifest".equals(outputs.getFirst().role())
                || !"video".equals(outputs.get(1).role()) || !"glb".equals(outputs.get(2).role())) {
            throw MediaDevRequestLedger.outputUnavailable(LANE);
        }
        requireReplayWorkspace(context, tenantId, principalId, outputs);
        OutputRef ref = outputs.getFirst();
        return reopenInWorkspace(tenantId, principalId, ref.artifactId(), context.workspaceId())
                .filter(found -> MediaDevRequestLedger.matchesOutput(found.manifest(), ref)
                        && MediaDevRequestLedger.matchesOutput(found.video(), outputs.get(1))
                        && MediaDevRequestLedger.matchesOutput(found.glb(), outputs.get(2))
                        && requestId.equals(found.manifestDocument().get("requestId"))
                        && specSha.equals(found.manifestDocument().get("specSha256")))
                .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(LANE));
    }

    private void requireReplayWorkspace(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        String tenantId, String principalId, List<OutputRef> outputs) {
        for (OutputRef ref : outputs) {
            final MediaArtifact artifact;
            try {
                artifact = runtime.artifact(tenantId, principalId,
                        new MediaArtifactVersionReference(ref.artifactId(), ref.versionId())).orElse(null);
            } catch (RuntimeException unavailable) {
                throw new RigRefusedException(503, "RIG_WORKSPACE_AUTHORITY_UNAVAILABLE",
                        "the exact rig output workspace could not be confirmed", Map.of());
            }
            if (artifact == null) throw MediaDevRequestLedger.outputUnavailable(LANE);
            final String workspaceId;
            try {
                workspaceId = runtime.artifactWorkspaceId(tenantId, principalId, artifact.artifactId(),
                        artifact.versionId()).orElse(null);
            } catch (RuntimeException unavailable) {
                throw new RigRefusedException(503, "RIG_WORKSPACE_AUTHORITY_UNAVAILABLE",
                        "the exact rig output workspace could not be confirmed", Map.of());
            }
            if (!context.workspaceId().equals(workspaceId)) {
                throw new RigRefusedException(404, "RIG_RENDER_NOT_FOUND",
                        "rig render is not available in this workspace", Map.of());
            }
        }
    }

    private List<ResolvedAsset> resolveAssets(MediaDevProjectRenderRuntime.RegistrationContext context,
                                              String tenantId, String principalId, MediaDevRigSpec.Parsed parsed,
                                              MediaDevRenderCancellation cancellation) {
        List<ResolvedAsset> resolved = new ArrayList<>();
        for (MediaDevRigSpec.AssetRef ref : parsed.assets()) {
            requireNotCancelled(cancellation);
            MediaArtifact artifact = runtime.artifact(tenantId, principalId,
                    new MediaArtifactVersionReference(ref.artifactId(), ref.artifactVersionId()))
                    .orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
            requireSourceWorkspace(context, artifact);
            String type = artifact.contentType().toLowerCase(Locale.ROOT);
            if (!type.equals("image/png") && !type.equals("image/jpeg")) {
                throw new RigRefusedException(422, "ASSET_NOT_SUPPORTED",
                        "an asset must be an image/png or image/jpeg artifact version", Map.of("path", ref.path()));
            }
            if (artifact.sizeBytes() > MAX_ASSET_BYTES) {
                throw MediaDevRigSpec.budget(ref.path(), "asset bytes", MAX_ASSET_BYTES, artifact.sizeBytes());
            }
            resolved.add(new ResolvedAsset(ref, artifact, admit(tenantId, artifact, ref.path())));
        }
        requireNotCancelled(cancellation);
        return resolved;
    }

    void requireRigSpecProcessingRights(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        MediaArtifact rigSpecArtifact) {
        requireSourceWorkspace(context, rigSpecArtifact);
        admit(context.tenantId(), rigSpecArtifact, "$.rigSpec");
    }

    private MediaArtifact resolveRigSpecArtifact(MediaDevProjectRenderRuntime.RegistrationContext context,
                                                 ProjectBinding binding) {
        ExactSourceVersion expected = binding.rigSpec();
        MediaArtifact artifact = runtime.artifact(context.tenantId(), context.principalId(),
                new MediaArtifactVersionReference(expected.artifactId(), expected.versionId())).orElseThrow(
                MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        if (!artifact.sha256().equals(expected.sha256()) || !artifact.contentType().equalsIgnoreCase(expected.mediaType())
                || artifact.sizeBytes() != expected.byteLength()) {
            throw new RigRefusedException(409, "RIG_PROJECT_SOURCE_MISMATCH",
                    "the registered rig specification no longer matches its exact project source version", Map.of());
        }
        requireSourceWorkspace(context, artifact);
        return artifact;
    }

    private void requireSourceWorkspace(MediaDevProjectRenderRuntime.RegistrationContext context,
                                        MediaArtifact artifact) {
        final String sourceWorkspace;
        try {
            sourceWorkspace = runtime.artifactWorkspaceId(context.tenantId(), context.principalId(),
                    artifact.artifactId(), artifact.versionId()).orElse(null);
        } catch (RuntimeException unavailable) {
            throw new RigRefusedException(503, "SOURCE_WORKSPACE_AUTHORITY_UNAVAILABLE",
                    "the exact source artifact workspace could not be confirmed; nothing was read or rendered", Map.of());
        }
        if (!context.workspaceId().equals(sourceWorkspace)) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
    }

    private Resolution admit(String tenantId, MediaArtifact artifact, String path) {
        Resolution resolution;
        try {
            resolution = resolveRigProcessingRights(rights, tenantId, artifact);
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
        throw new RigRefusedException(unavailable ? 503 : 403,
                unavailable ? "RIGHTS_AUTHORITY_UNAVAILABLE" : "RIGHTS_NOT_ADMITTED",
                "a source artifact has no current PROCESSING rights and consent admission; no output was registered", details);
    }

    /** Both the video render and the spatial export consume every registered rig input. */
    static Resolution resolveRigProcessingRights(RightsConsentResolver rights, String tenantId, MediaArtifact artifact) {
        List<String> attestations = new ArrayList<>();
        String resolverId = rights.resolverId();
        for (String purpose : List.of(MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE,
                MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE)) {
            Resolution result = rights.resolve(new ResolutionRequest(tenantId, artifact.artifactId(),
                    artifact.versionId(), artifact.sha256(), Scope.PROCESSING, purpose));
            if (!resolverId.equals(result.resolverId())) return Resolution.unavailable(resolverId);
            if (!result.admitted()) return result;
            attestations.addAll(result.attestationIds());
        }
        return new Resolution(Verdict.ADMITTED, Set.of(), attestations.stream().distinct().sorted().toList(), resolverId);
    }

    // ------------------------------------------------------------------ production

    private Render produce(MediaDevProjectRenderRuntime.RegistrationContext context,
                           String tenantId, String principalId, RenderRequest request, String requestFingerprint,
                           MediaDevRigSpec.Parsed parsed,
                           List<ResolvedAsset> assets, ProjectBinding projectBinding,
                           MediaDevRenderCancellation cancellation) {
        MediaArtifact rigSpecArtifact = projectBinding == null ? null : resolveRigSpecArtifact(context, projectBinding);
        Resolution rigSpecRights = rigSpecArtifact == null ? null : admit(tenantId, rigSpecArtifact, "$.rigSpec");
        MediaDevRigRaster.Texture texture = null;
        for (ResolvedAsset asset : assets) {
            requireNotCancelled(cancellation);
            MediaDevRigRaster.Texture decoded = decodeAsset(tenantId, principalId, asset, cancellation);
            if (parsed.floor() != null && asset.ref().id().equals(parsed.floor().textureAssetId())) texture = decoded;
        }
        SpatialRigEngine engine = new SpatialRigEngine();
        SpatialRigEngine.Rig rig = projectBinding == null ? parsed.rig(tenantId, request.requestId())
                : parsed.rig(tenantId, request.requestId(), projectBinding.rigSpec().spatialRef(),
                        projectBinding.sourceProjectRevisionRef());
        Path dir = privateTempDirectory();
        try {
            Path raw = dir.resolve("frames.rgb");
            List<Map<String, Object>> frames = new ArrayList<>();
            String frameSetSha;
            try (OutputStream sink = new BufferedOutputStream(Files.newOutputStream(raw), 1 << 20)) {
                frameSetSha = rasterize(engine, rig, parsed, texture, sink, frames, cancellation);
            }
            long timescale = MediaDevAnimationRuntime.timescale(parsed.fpsNumerator());
            long ticksPerFrame = timescale / parsed.fpsNumerator() * parsed.fpsDenominator();
            Path out = dir.resolve("out.mp4");
            List<String> encode = new ArrayList<>(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner", "-v", "error",
                    "-xerror", "-f", "rawvideo", "-pixel_format", "rgb24", "-video_size",
                    parsed.width() + "x" + parsed.height(), "-framerate", parsed.fpsNumerator() + "/" + parsed.fpsDenominator(),
                    "-i", raw.toString(),
                    "-vf", "scale=out_color_matrix=" + COLOR_MATRIX + ":out_range=tv:flags=accurate_rnd+bitexact,format=yuv420p",
                    "-c:v", "libx264", "-preset", "medium", "-crf", Integer.toString(request.crf()), "-profile:v", "high",
                    "-bf", "0", "-threads", "1", "-colorspace", COLOR_MATRIX, "-color_primaries", COLOR_MATRIX,
                    "-color_trc", COLOR_MATRIX, "-color_range", "tv", "-movflags", "+faststart",
                    "-fflags", "+bitexact", "-flags:v", "+bitexact", "-map_metadata", "-1",
                    "-metadata", "comment=media.dev.rig request=" + request.requestId() + " spec=" + parsed.specSha256(),
                    "-video_track_timescale", Long.toString(timescale), "-fps_mode", "passthrough", "-an", "-y",
                    out.toString()));
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(encode, dir, Map.of(), ENCODE_TIMEOUT, 1024,
                    8192, cancellation, out, MAX_OUTPUT_BYTES);
            if (result.end() == BoundedProcessRunner.End.WATCHED_FILE_TOO_LARGE) {
                throw MediaDevRigSpec.budget("$", "encoded video bytes", MAX_OUTPUT_BYTES, MAX_OUTPUT_BYTES + 1);
            }
            classify(result, "encode", "RIG_ENCODE_FAILED", cancellation);
            Map<String, Object> verification = verify(out, dir, parsed, timescale, ticksPerFrame, cancellation);
            Map<String, Object> quality = measureQuality(out, raw, dir, parsed, frames, cancellation);
            requireNotCancelled(cancellation);
            for (Map<String, Object> entry : frames) entry.put("ptsTicks", (long) (int) entry.get("index") * ticksPerFrame);
            byte[] mp4 = Files.readAllBytes(out);

            Set<SourceVersionRef> eligible = new HashSet<>();
            if (projectBinding != null) eligible.add(projectBinding.rigSpec().spatialRef());
            for (ResolvedAsset asset : assets) {
                eligible.add(new SourceVersionRef(tenantId, asset.artifact().artifactId(), asset.artifact().versionId()));
            }
            GlbArtifact glb = exportGlb(engine, rig, eligible, request.requestId());
            verifyGlbDeclaration(glb, request.requestId());
            return register(context, tenantId, principalId, request, requestFingerprint, parsed, projectBinding,
                    rigSpecArtifact, rigSpecRights,
                    frameSetSha, frames, verification, quality, timescale,
                    assets, mp4, glb, cancellation);
        } catch (IOException failure) {
            throw new RigRefusedException(503, "RIG_TOOLS_UNAVAILABLE",
                    "the video tools could not be run; nothing was registered", Map.of());
        } finally {
            deleteTree(dir);
        }
    }

    /** Solves forward kinematics for every frame, rasterizes it into the raw file and fills the per-frame manifest. */
    static String rasterize(SpatialRigEngine engine, SpatialRigEngine.Rig rig, MediaDevRigSpec.Parsed parsed,
                            MediaDevRigRaster.Texture texture, OutputStream sink, List<Map<String, Object>> frames)
            throws IOException {
        return rasterize(engine, rig, parsed, texture, sink, frames, BoundedProcessRunner.CancellationToken.NEVER);
    }

    static String rasterize(SpatialRigEngine engine, SpatialRigEngine.Rig rig, MediaDevRigSpec.Parsed parsed,
                            MediaDevRigRaster.Texture texture, OutputStream sink, List<Map<String, Object>> frames,
                            BoundedProcessRunner.CancellationToken cancellation) throws IOException {
        MediaDevRigSpec.CameraSpec cam = parsed.camera();
        Quaternion orientation = MediaDevRigSpec.lookAt(cam.position(), cam.lookAt());
        double fov = StrictMath.toRadians(cam.fovDegrees());
        PerspectiveCamera camera = new PerspectiveCamera(MediaDevRigSpec.frame(), cam.position(), orientation, fov,
                cam.near(), cam.far(), parsed.width(), parsed.height());
        MediaDevRigRaster.Floor floor = parsed.floor() == null ? null : new MediaDevRigRaster.Floor(parsed.floor().y(),
                parsed.floor().halfExtent(), parsed.floor().tiles(), parsed.floor().rgbA(), parsed.floor().rgbB(), texture);
        MediaDevRigRaster raster = new MediaDevRigRaster(new MediaDevRigRaster.Camera(cam.position(), orientation, fov,
                cam.near(), cam.far(), parsed.width(), parsed.height()), parsed.backgroundRgb(), floor);
        double focal = parsed.height() / (2.0 * StrictMath.tan(fov / 2.0));
        MessageDigestHolder frameSet = new MessageDigestHolder();
        Map<String, MediaDevRigSpec.BoneSpec> byId = new LinkedHashMap<>();
        for (MediaDevRigSpec.BoneSpec bone : parsed.bones()) byId.put(bone.id(), bone);
        {
            OutputStream out = sink;
            for (int index = 0; index < parsed.frameCount(); index++) {
                if (cancellation.isCancelled()) throw new RigCancelledException();
                PoseResult pose = engine.evaluate(rig, parsed.time(index), source -> true);
                List<MediaDevRigRaster.Capsule> capsules = new ArrayList<>();
                Map<String, Object> bonesView = new LinkedHashMap<>();
                Map<String, Object> angles = new LinkedHashMap<>();
                for (MediaDevRigSpec.BoneSpec bone : parsed.bones()) {
                    WorldPose world = pose.bones().get(bone.id());
                    Vec3 tipWorld = world.position().add(world.orientation().rotate(bone.tip()));
                    capsules.add(new MediaDevRigRaster.Capsule(world.position(), tipWorld, bone.radius(), bone.rgb()));
                    Quaternion local = bone.parent() == null ? world.orientation()
                            : pose.bones().get(bone.parent()).orientation().inverse().multiply(world.orientation());
                    Quaternion rest = MediaDevRigSpec.axisAngle(bone.restAxis(), bone.restDegrees());
                    angles.put(bone.id(), StrictMath.toDegrees(rest.angularDistance(local)));
                    Map<String, Object> view = new LinkedHashMap<>();
                    view.put("position", vec(world.position()));
                    view.put("rotation", quat(world.orientation()));
                    bonesView.put(bone.id(), view);
                }
                WorldPose effectorBone = pose.bones().get(parsed.marker().bone());
                Vec3 effector = effectorBone.position().add(effectorBone.orientation().rotate(parsed.marker().offset()));
                SpatialRigEngine.ProjectedPoint pixel;
                try {
                    pixel = engine.project(effector, MediaDevRigSpec.frame(), camera);
                } catch (IllegalArgumentException outside) {
                    throw endEffectorNotVisible(index, "is outside the camera clip range");
                }
                double radiusPixels = focal * parsed.marker().radius() / pixel.depth();
                if (pixel.xPixels() - radiusPixels < 0 || pixel.xPixels() + radiusPixels > parsed.width()
                        || pixel.yPixels() - radiusPixels < 0 || pixel.yPixels() + radiusPixels > parsed.height()) {
                    throw endEffectorNotVisible(index, "leaves the image");
                }
                byte[] rgb = raster.render(capsules, new MediaDevRigRaster.Marker(pixel.xPixels(), pixel.yPixels(),
                        radiusPixels, parsed.marker().rgb()));
                out.write(rgb);
                String pixelSha = MediaDevProjectRenderRuntime.sha256Hex(rgb);
                frameSet.line(index + ":" + pixelSha + "\n");
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("index", index);
                RationalTimeView.put(entry, parsed, index);
                entry.put("pixelSha256", pixelSha);
                entry.put("jointAnglesDegrees", angles);
                entry.put("bones", bonesView);
                Map<String, Object> effectorView = new LinkedHashMap<>();
                effectorView.put("bone", parsed.marker().bone());
                effectorView.put("world", vec(effector));
                effectorView.put("pixel", Map.of("x", pixel.xPixels(), "y", pixel.yPixels(), "depth", pixel.depth()));
                effectorView.put("markerRadiusPixels", radiusPixels);
                entry.put("endEffector", effectorView);
                frames.add(entry);
            }
        }
        return frameSet.sha256();
    }

    private static RigRefusedException endEffectorNotVisible(int frame, String reason) {
        return new RigRefusedException(422, "END_EFFECTOR_NOT_VISIBLE",
                "the end-effector marker " + reason + " at frame " + frame + "; nothing was registered",
                Map.of("path", "$.endEffector", "frame", frame));
    }

    private static final class RationalTimeView {
        static void put(Map<String, Object> entry, MediaDevRigSpec.Parsed parsed, int index) {
            entry.put("timeSecondsNumerator", Long.toString((long) index * parsed.fpsDenominator()));
            entry.put("timeSecondsDenominator", Long.toString(parsed.fpsNumerator()));
        }
    }

    private static final class MessageDigestHolder {
        private final java.security.MessageDigest digest;

        MessageDigestHolder() {
            try {
                digest = java.security.MessageDigest.getInstance("SHA-256");
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        void line(String text) { digest.update(text.getBytes(StandardCharsets.UTF_8)); }

        String sha256() { return java.util.HexFormat.of().formatHex(digest.digest()); }
    }

    private static List<Double> vec(Vec3 v) { return List.of(v.x(), v.y(), v.z()); }

    private static List<Double> quat(Quaternion q) { return List.of(q.x(), q.y(), q.z(), q.w()); }

    // ------------------------------------------------------------------ GLB

    private static GlbArtifact exportGlb(SpatialRigEngine engine, SpatialRigEngine.Rig rig,
            Set<SourceVersionRef> eligible, String producerCorrelationRef) {
        try {
            return engine.exportGlb(rig,
                    source -> eligible.contains(source) ? RightsOutcome.ELIGIBLE : RightsOutcome.UNKNOWN,
                    Map.of("producerCorrelationRef", producerCorrelationRef));
        } catch (SpatialRigEngine.SourceRightsDeniedException denied) {
            throw new RigRefusedException(403, "RIGHTS_NOT_ADMITTED", "a rig source version is not eligible; nothing was rendered",
                    Map.of("outcome", denied.outcome().name()));
        } catch (SpatialExportBlockedException blocked) {
            throw new RigRefusedException(422, "RIG_EXPORT_BLOCKED", "the GLB export is blocked: " + blocked.blocker().name(),
                    Map.of("blocker", blocked.blocker().name()));
        }
    }

    /** Reads the GLB JSON chunk back and requires the embedded coordinate declaration to equal the declared frame. */
    private static void verifyGlbDeclaration(GlbArtifact glb, String expectedProducerCorrelationRef) {
        try {
            ByteBuffer buffer = ByteBuffer.wrap(glb.bytes()).order(ByteOrder.LITTLE_ENDIAN);
            int jsonLength = buffer.getInt(12);
            JsonNode root = JSON.readTree(new String(glb.bytes(), 20, jsonLength, StandardCharsets.UTF_8));
            JsonNode spatial = root.path("extras").path("mediaSpatial");
            boolean ok = "RIGHT_HANDED".equals(spatial.path("handedness").asString())
                    && spatial.path("axisDirections").toString().equals("[\"POS_X\",\"POS_Y\",\"POS_Z\"]")
                    && SpatialRigEngine.GLB_METRE_UNIT_REF.equals(spatial.path("positionUnitRef").asString())
                    && SpatialRigEngine.GLB_QUATERNION_UNIT_REF.equals(spatial.path("orientationUnitRef").asString())
                    && MediaDevRigSpec.FRAME_REF.equals(spatial.path("frameRef").asString())
                    && expectedProducerCorrelationRef.equals(spatial.path("producerCorrelationRef").asString())
                    && "2.0".equals(root.path("asset").path("version").asString());
            if (!ok) throw new RigRefusedException(500, "RIG_VERIFICATION_FAILED",
                    "the exported GLB does not carry the declared frame and producer correlation; nothing was registered",
                    Map.of());
        } catch (RuntimeException unreadable) {
            if (unreadable instanceof RigRefusedException refused) throw refused;
            throw new RigRefusedException(500, "RIG_VERIFICATION_FAILED",
                    "the exported GLB could not be read back; nothing was registered", Map.of());
        }
    }

    // ------------------------------------------------------------------ video verification

    private Map<String, Object> verify(Path file, Path dir, MediaDevRigSpec.Parsed parsed, long timescale,
                                       long ticksPerFrame, MediaDevRenderCancellation cancellation) throws IOException {
        BoundedProcessRunner.Result probe = BoundedProcessRunner.run(List.of(ffprobe.toString(), "-v", "error",
                "-select_streams", "v:0", "-show_entries",
                "stream=codec_name,profile,pix_fmt,width,height,avg_frame_rate,r_frame_rate,time_base,start_pts,color_space:frame=pts",
                "-of", "json", file.toString()), dir, Map.of(), PROBE_TIMEOUT, 4 * 1024 * 1024, 8192,
                cancellation, null, 0);
        classify(probe, "probe", "RIG_VERIFICATION_FAILED", cancellation);
        try {
            JsonNode root = JSON.readTree(new String(probe.stdout(), StandardCharsets.UTF_8));
            JsonNode stream = root.path("streams").path(0);
            List<Long> pts = new ArrayList<>();
            for (JsonNode frame : root.path("frames")) pts.add(frame.path("pts").asLong(Long.MIN_VALUE));
            String problem = null;
            if (!"h264".equals(stream.path("codec_name").asString())) problem = "codec";
            else if (!"yuv420p".equals(stream.path("pix_fmt").asString())) problem = "pixel format";
            else if (stream.path("width").asInt() != parsed.width() || stream.path("height").asInt() != parsed.height()) problem = "geometry";
            else if (pts.size() != parsed.frameCount()) problem = "frame count";
            else if (!rationalEquals(stream.path("avg_frame_rate").asString(""), parsed.fpsNumerator(), parsed.fpsDenominator())) problem = "frame rate";
            else if (!("1/" + timescale).equals(stream.path("time_base").asString())) problem = "time base";
            else if (stream.path("start_pts").asLong(-1) != 0) problem = "start pts";
            for (int i = 0; problem == null && i < pts.size(); i++) {
                if (pts.get(i) != (long) i * ticksPerFrame) problem = "frame " + i + " presentation timestamp";
            }
            if (problem != null) {
                throw new RigRefusedException(500, "RIG_VERIFICATION_FAILED",
                        "the encoded video does not match the requested timeline (" + problem + "); nothing was registered",
                        Map.of("mismatch", problem));
            }
            Map<String, Object> verification = new LinkedHashMap<>();
            verification.put("verifiedBy", "ffprobe -show_entries stream,frame=pts on the encoded MP4");
            verification.put("codec", "h264");
            verification.put("profile", stream.path("profile").asString(""));
            verification.put("pixelFormat", "yuv420p");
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
            if (unreadable instanceof RigRefusedException refused) throw refused;
            throw new RigRefusedException(500, "RIG_VERIFICATION_FAILED",
                    "the encoded video could not be probed; nothing was registered", Map.of());
        }
    }

    /** Decodes the MP4 completely and compares every frame with its pre-encode RGB frame (PSNR over all channels). */
    private Map<String, Object> measureQuality(Path mp4, Path raw, Path dir, MediaDevRigSpec.Parsed parsed,
                                               List<Map<String, Object>> frames,
                                               MediaDevRenderCancellation cancellation) throws IOException {
        Path decoded = dir.resolve("decoded.rgb");
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner",
                "-v", "error", "-xerror", "-i", mp4.toString(), "-vf",
                "scale=in_color_matrix=" + COLOR_MATRIX + ":in_range=tv:out_range=pc:flags=accurate_rnd+bitexact,format=rgb24",
                "-f", "rawvideo", "-fps_mode", "passthrough", "-y", decoded.toString()), dir, Map.of(), ENCODE_TIMEOUT, 1024,
                8192, cancellation, decoded, MAX_OUTPUT_BYTES * 2);
        classify(result, "decode", "RIG_VERIFICATION_FAILED", cancellation);
        int frameBytes = parsed.width() * parsed.height() * 3;
        if (Files.size(decoded) != (long) frameBytes * parsed.frameCount()) {
            throw new RigRefusedException(500, "RIG_VERIFICATION_FAILED",
                    "the decoded video does not have the expected frame count; nothing was registered", Map.of());
        }
        double min = Double.POSITIVE_INFINITY;
        double sum = 0;
        int worst = -1;
        byte[] original = new byte[frameBytes];
        byte[] actual = new byte[frameBytes];
        try (InputStream a = new java.io.BufferedInputStream(Files.newInputStream(raw), 1 << 20);
             InputStream b = new java.io.BufferedInputStream(Files.newInputStream(decoded), 1 << 20)) {
            for (int index = 0; index < parsed.frameCount(); index++) {
                requireNotCancelled(cancellation);
                a.readNBytes(original, 0, frameBytes);
                b.readNBytes(actual, 0, frameBytes);
                double squares = 0;
                for (int i = 0; i < frameBytes; i++) {
                    double d = (original[i] & 0xff) - (actual[i] & 0xff);
                    squares += d * d;
                }
                double mse = squares / frameBytes;
                double psnr = mse == 0 ? 99.0 : 10 * StrictMath.log10(255.0 * 255.0 / mse);
                frames.get(index).put("psnrDb", psnr);
                sum += psnr;
                if (psnr < min) { min = psnr; worst = index; }
            }
        }
        if (min < MIN_PSNR_DB) {
            throw new RigRefusedException(500, "RIG_VERIFICATION_FAILED",
                    "the decoded video is too far from the rendered frames (PSNR gate); nothing was registered",
                    Map.of("minPsnrDb", min, "gateDb", MIN_PSNR_DB, "frame", worst));
        }
        Map<String, Object> quality = new LinkedHashMap<>();
        quality.put("measuredBy", "full FFmpeg decode of the stored MP4 compared with the pre-encode RGB24 frames");
        quality.put("minPsnrDb", min);
        quality.put("minPsnrFrame", worst);
        quality.put("meanPsnrDb", sum / parsed.frameCount());
        quality.put("gateDb", MIN_PSNR_DB);
        return quality;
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
            throw new RigCancelledException();
        }
        boolean signalled = result.end() == BoundedProcessRunner.End.EXITED && (result.exitCode() >= 128 || result.exitCode() < 0);
        if (result.end() == BoundedProcessRunner.End.TIMED_OUT || result.end() == BoundedProcessRunner.End.CANCELLED || signalled) {
            throw new RigOutcomeUnknownException(phase);
        }
        throw new RigRefusedException(422, failureCode, "the " + phase + " step failed; nothing was registered", Map.of());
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

    // ------------------------------------------------------------------ assets

    private MediaDevRigRaster.Texture decodeAsset(String tenantId, String principalId, ResolvedAsset asset,
                                                 MediaDevRenderCancellation cancellation) {
        requireNotCancelled(cancellation);
        ByteArrayOutputStream content = new ByteArrayOutputStream((int) Math.max(1, asset.artifact().sizeBytes()));
        try {
            runtime.copyArtifactContent(tenantId, principalId, asset.artifact().artifactId(), asset.artifact().version(),
                    content, MAX_ASSET_BYTES).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        } catch (IOException unreadable) {
            throw new RigRefusedException(503, "RIG_TOOLS_UNAVAILABLE",
                    "an asset could not be read; nothing was registered", Map.of("path", asset.ref().path()));
        }
        if (content.size() != asset.artifact().sizeBytes()
                || !MediaDevProjectRenderRuntime.sha256Hex(content.toByteArray()).equals(asset.artifact().sha256())) {
            throw new RigRefusedException(409, "RIG_PROJECT_SOURCE_MISMATCH",
                    "the source bytes no longer match the exact registered texture version", Map.of("path", asset.ref().path()));
        }
        requireNotCancelled(cancellation);
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(content.toByteArray()))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw unsupported(asset);
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_ASSET_PIXELS) {
                    throw MediaDevRigSpec.budget(asset.ref().path(), "asset pixels", MAX_ASSET_PIXELS, pixels);
                }
                BufferedImage image = reader.read(0);
                int width = image.getWidth();
                int height = image.getHeight();
                int[] argb = image.getRGB(0, 0, width, height, null, 0, width);
                image.flush();
                return new MediaDevRigRaster.Texture(width, height, argb);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof RigRefusedException refused) throw refused;
            throw unsupported(asset);
        }
    }

    private static RigRefusedException unsupported(ResolvedAsset asset) {
        return new RigRefusedException(422, "ASSET_NOT_SUPPORTED", "the asset bytes are not a decodable image",
                Map.of("path", asset.ref().path()));
    }

    // ------------------------------------------------------------------ registration

    private Render register(MediaDevProjectRenderRuntime.RegistrationContext context,
                            String tenantId, String principalId, RenderRequest request, String requestFingerprint,
                            MediaDevRigSpec.Parsed parsed, ProjectBinding projectBinding,
                            MediaArtifact rigSpecArtifact, Resolution rigSpecRights,
                            String frameSetSha, List<Map<String, Object>> frames, Map<String, Object> verification,
                            Map<String, Object> quality, long timescale, List<ResolvedAsset> assets, byte[] mp4,
                            GlbArtifact glb, MediaDevRenderCancellation cancellation) {
        if (rigSpecArtifact != null) revalidateSourceRights(tenantId, rigSpecArtifact, rigSpecRights, assets);
        revalidateCurrentProjectRevision(request);
        if (!cancellation.beginCommit()) throw new RigCancelledException();
        List<Map<String, Object>> assetRefs = new ArrayList<>();
        List<String> attestations = new ArrayList<>();
        for (ResolvedAsset asset : assets) {
            Map<String, Object> ref = artifactRef(asset.artifact());
            ref.put("assetId", asset.ref().id());
            ref.put("contentType", asset.artifact().contentType());
            Map<String, Object> admission = new LinkedHashMap<>();
            admission.put("scope", "PROCESSING");
            admission.put("verdict", asset.resolution().verdict().name());
            admission.put("resolverId", asset.resolution().resolverId());
            admission.put("attestationIds", asset.resolution().attestationIds());
            ref.put("rights", admission);
            assetRefs.add(ref);
            attestations.addAll(asset.resolution().attestationIds());
        }
        if (rigSpecRights != null) attestations.addAll(0, rigSpecRights.attestationIds());
        Map<String, Object> encoder = new LinkedHashMap<>();
        encoder.put("videoCodec", "libx264");
        encoder.put("preset", "medium");
        encoder.put("crf", request.crf());
        encoder.put("profile", "high");
        encoder.put("bFrames", 0);
        encoder.put("threads", 1);
        encoder.put("pixelFormat", "yuv420p");
        encoder.put("colorMatrix", COLOR_MATRIX);
        encoder.put("range", "tv");
        encoder.put("timescale", timescale);
        encoder.put("tool", ffmpegVersion());
        Map<String, Object> rightsDecision = new LinkedHashMap<>();
        rightsDecision.put("kind", "RIGHTS_CONSENT_ATTESTATION");
        rightsDecision.put("scope", Scope.PROCESSING.name());
        rightsDecision.put("assetCount", assets.size());
        if (rigSpecArtifact != null) {
            rightsDecision.put("rigSpecArtifactId", rigSpecArtifact.artifactId());
            rightsDecision.put("rigSpecVersionId", rigSpecArtifact.versionId());
        }
        rightsDecision.put("attestationIds", attestations);
        rightsDecision.put("sourceBindingDisposition", projectBinding == null
                ? "LOCAL_INLINE_SPEC_NO_ARTIFACT_VERSION" : "EXACT_REGISTERED_PROJECT_REVISION_SOURCE");
        rightsDecision.put("productionGrant", false);
        Map<String, Object> fps = Map.of("numerator", parsed.fpsNumerator(), "denominator", parsed.fpsDenominator());
        Map<String, Object> coordinateFrame = new LinkedHashMap<>();
        coordinateFrame.put("frameRef", MediaDevRigSpec.FRAME_REF);
        coordinateFrame.put("frameVersionRef", MediaDevRigSpec.FRAME_VERSION);
        coordinateFrame.put("handedness", "RIGHT_HANDED");
        coordinateFrame.put("axisDirections", List.of("POS_X", "POS_Y", "POS_Z"));
        coordinateFrame.put("upAxis", "Y");
        coordinateFrame.put("positionUnitRef", SpatialRigEngine.GLB_METRE_UNIT_REF);
        coordinateFrame.put("orientationUnitRef", SpatialRigEngine.GLB_QUATERNION_UNIT_REF);
        List<Map<String, Object>> sourceOperationReferences = List.of(
                Map.of("role", "scene", "operationRef", SOURCE_SCENE_OPERATION_REF, "operationVersion", 1,
                        "bindingDisposition", "SOURCE_REFERENCE_ONLY", "executionAdmission", "NOT_ADMITTED"),
                Map.of("role", "video", "operationRef", SOURCE_VIDEO_OPERATION_REF, "operationVersion", 1,
                        "bindingDisposition", "SOURCE_REFERENCE_ONLY", "executionAdmission", "NOT_ADMITTED"),
                Map.of("role", "glb", "operationRef", SOURCE_GLB_OPERATION_REF, "operationVersion", 1,
                        "bindingDisposition", "SOURCE_REFERENCE_ONLY", "executionAdmission", "NOT_ADMITTED"));
        Map<String, Object> localPlanBinding = projectBinding == null
                ? Map.of("schemaRef", MediaDevRigSpec.SCHEMA,
                        "inlineSpecSha256", "sha256:" + parsed.specSha256(),
                        "planIssuanceDisposition", "LOCAL_INLINE_SPEC_NOT_P1_VERSIONED", "scope", "DEV_ONLY")
                : Map.ofEntries(
                        Map.entry("schemaRef", MediaDevRigSpec.SCHEMA),
                        Map.entry("sourceArtifactId", projectBinding.rigSpec().artifactId()),
                        Map.entry("sourceArtifactVersionId", projectBinding.rigSpec().versionId()),
                        Map.entry("sourceContentSha256", projectBinding.rigSpec().sha256()),
                        Map.entry("projectId", projectBinding.projectId()),
                        Map.entry("projectRevisionId", projectBinding.revisionId()),
                        Map.entry("projectRevisionDigest", projectBinding.revisionDigest()),
                        Map.entry("animationIntentDigest", projectBinding.animationIntentDigest()),
                        Map.entry("animationIntentBinding", "EXACT_CALLER_TEXT_SHA256"),
                        Map.entry("planIssuanceDisposition", "DEV_ONLY_DERIVED_FROM_REGISTERED_SPEC_NOT_P1_VERSIONED"),
                        Map.entry("scope", "DEV_ONLY"));
        Map<String, Object> coordinateProfileBinding = Map.of(
                "profileRef", MediaDevRigSpec.FRAME_REF,
                "profileVersionRef", MediaDevRigSpec.FRAME_VERSION,
                "versionedProfileRef", MediaDevRigSpec.FRAME_REF + "@" + MediaDevRigSpec.FRAME_VERSION,
                "coordinateFrame", coordinateFrame,
                "glbTimeEncoding", glb.timeEncoding(),
                "glbLossDisposition", glb.lossDisposition());
        Map<String, Object> outputProfile = new LinkedHashMap<>();
        outputProfile.put("width", parsed.width());
        outputProfile.put("height", parsed.height());
        outputProfile.put("fpsNumerator", parsed.fpsNumerator());
        outputProfile.put("fpsDenominator", parsed.fpsDenominator());
        outputProfile.put("frameCount", parsed.frameCount());
        outputProfile.put("durationSecondsNumerator", Long.toString((long) parsed.frameCount() * parsed.fpsDenominator()));
        outputProfile.put("durationSecondsDenominator", Integer.toString(parsed.fpsNumerator()));
        List<Map<String, Object>> sourceVersions = glb.sourceVersions().stream().map(source -> Map.<String, Object>of(
                "tenantId", source.tenantId(), "artifactId", source.artifactId(), "versionId", source.versionId())).toList();
        Map<String, Object> profileConfiguration = Map.of(
                "sourcePlanBinding", localPlanBinding,
                "outputProfile", outputProfile,
                "coordinateFrame", coordinateFrame,
                "coordinateProfileBinding", coordinateProfileBinding,
                "encoder", encoder);
        String profileConfigurationDigest = "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(
                MediaJobRequestFingerprint.canonicalJson(profileConfiguration));
        Map<String, Object> localProfileBinding = Map.of(
                "scope", "DEV_ONLY",
                "issuanceDisposition", "LOCAL_DERIVED_FROM_VALIDATED_SPEC",
                "sourcePlanBinding", localPlanBinding,
                "configurationDigest", profileConfigurationDigest);
        String claims = "DEV_ONLY deterministic 3D rig render: forward kinematics by the verified spatial rig engine, frames "
                + "by a CPU software rasterizer, the MP4 a lossy YUV420 H.264 encode of them, the GLB a float32 "
                + "approximation of the keyframes. No quality, rights, approval or production claim";

        Map<String, Object> shared = new LinkedHashMap<>();
        shared.put("rigSchema", SCHEMA);
        shared.put("scope", "DEV_ONLY");
        shared.put("requestId", request.requestId());
        shared.put("requestFingerprint", requestFingerprint);
        shared.put("p1OperationDisposition", request.canonicalExecution() == null
                ? "NOT_ADMITTED_NO_CANONICAL_JOB_OR_P1_EFFECT"
                : "NOT_ADMITTED_NO_P1_EFFECT_DEV_ONLY_JOB_COMPLETED");
        if (request.canonicalExecution() != null) {
            shared.put("canonicalJobId", request.canonicalExecution().jobId());
            shared.put("canonicalOperationSnapshotDigest",
                    creativeSnapshotDigest(request.canonicalExecution().snapshot()));
        }
        shared.put("specSha256", parsed.specSha256());
        shared.put("frameSetSha256", frameSetSha);
        shared.put("frameCount", parsed.frameCount());
        shared.put("width", parsed.width());
        shared.put("height", parsed.height());
        shared.put("fps", fps);
        shared.put("coordinateFrame", coordinateFrame);
        shared.put("sourceOperationReferences", sourceOperationReferences);
        shared.put("localPlanBinding", localPlanBinding);
        if (projectBinding != null) shared.put("projectBinding", projectBinding.toJsonValue());
        shared.put("localProfileBinding", localProfileBinding);
        shared.put("coordinateProfileBinding", coordinateProfileBinding);
        shared.put("profile", outputProfile);
        shared.put("profileConfigurationDigest", profileConfigurationDigest);
        shared.put("sourceVersions", sourceVersions);
        if (!assetRefs.isEmpty()) {
            shared.put("sources", assetRefs);
            shared.put("parent", assetRefs.getFirst()); // erasure and rights follow parent/sources to derived outputs
        }
        shared.put("encoder", encoder);
        shared.put("rightsDecision", rightsDecision);
        shared.put("claims", claims);
        shared.put("qualificationDisposition", "NOT_EVALUATED");

        String outputIdentity = (projectBinding == null ? "inline-dev:" : "bound-dev:") + request.requestId();
        MediaArtifact sceneArtifact = null;
        if (request.canonicalExecution() != null) {
            CreativeOperationSubmissionSnapshot snapshot = request.canonicalExecution().snapshot();
            CreativeOperationStageSnapshot stage = snapshot.stages().getFirst();
            Map<String, Object> sceneDocument = Map.ofEntries(
                    Map.entry("schema", "media.dev.j13.rig-scene-descriptor.v1"),
                    Map.entry("scope", "DEV_ONLY"),
                    Map.entry("requestId", request.requestId()),
                    Map.entry("representation", "VALIDATED_RIG_SCENE_DESCRIPTOR"),
                    Map.entry("specSha256", "sha256:" + parsed.specSha256()),
                    Map.entry("spec", parsed.canonical()),
                    Map.entry("projectBinding", projectBinding.toJsonValue()),
                    Map.entry("sourceVersions", projectSourceRefs(snapshot)),
                    Map.entry("coordinateProfileBinding", stage.binding().get("coordinateProfileBinding")),
                    Map.entry("geometryPlanBinding", stage.binding().get("geometryPlanBinding")),
                    Map.entry("profileRef", stage.profileRef()),
                    Map.entry("profileVersion", stage.profileVersion()),
                    Map.entry("profileConfigurationDigest", stage.profileConfigurationDigest()),
                    Map.entry("operationRef", stage.operationRef()),
                    Map.entry("operationVersion", stage.operationVersion()),
                    Map.entry("operationBinding", stage.binding()),
                    Map.entry("canonicalOperationSnapshotDigest", creativeSnapshotDigest(snapshot)));
            byte[] sceneBytes = MediaDevDubSupport.json(sceneDocument);
            Map<String, Object> sceneLineage = new LinkedHashMap<>(shared);
            sceneLineage.put("kind", KIND_SCENE);
            sceneLineage.put("resultSha256", MediaDevProjectRenderRuntime.sha256Hex(sceneBytes));
            bindCanonicalStage(sceneLineage, request, 0);
            revalidateCurrentProjectRevision(request);
            sceneArtifact = registerOne(context, tenantId, principalId, "scene", request.requestId(), outputIdentity,
                    sceneBytes, "application/json", "json",
                    "rig-scene-" + MediaDevDubSupport.safeName(request.requestId()), sceneLineage);
        }

        Map<String, Object> videoLineage = new LinkedHashMap<>(shared);
        videoLineage.put("kind", KIND_VIDEO);
        videoLineage.put("resultSha256", MediaDevProjectRenderRuntime.sha256Hex(mp4));
        bindCanonicalStage(videoLineage, request, 1, sceneArtifact);
        if (sceneArtifact == null) revalidateCurrentProjectRevision(request);
        MediaArtifact video = registerOne(context, tenantId, principalId, "video", request.requestId(), outputIdentity,
                mp4, "video/mp4", "mp4",
                "rig-" + MediaDevDubSupport.safeName(request.requestId()), videoLineage);

        Map<String, Object> glbLineage = new LinkedHashMap<>(shared);
        glbLineage.put("kind", KIND_GLB);
        glbLineage.put("resultSha256", glb.sha256());
        bindCanonicalStage(glbLineage, request, 2, sceneArtifact);
        Map<String, Object> glbInfo = new LinkedHashMap<>();
        glbInfo.put("format", "GLB 2.0 node/skeleton animation (translation + rotation channels, LINEAR)");
        if (glb.sourceProjectRevisionRef() != null) glbInfo.put("sourceProjectRevisionRef", glb.sourceProjectRevisionRef());
        glbInfo.put("timeEncoding", glb.timeEncoding());
        glbInfo.put("lossDisposition", glb.lossDisposition());
        glbInfo.put("bytes", glb.bytes().length);
        glbInfo.put("sourceVersions", sourceVersions);
        glbInfo.put("projectBindingStatus", projectBinding == null ? "UNKNOWN" : "DEV_ONLY_EXACT_PROJECT_REVISION");
        glbInfo.put("sourceProjectRevisionDisposition", projectBinding == null
                ? "NOT_BOUND" : "CURRENT_HEAD_RESOLVED_DEV_ONLY");
        glbLineage.put("glb", glbInfo);
        MediaArtifact glbArtifact = registerOne(context, tenantId, principalId, "glb", request.requestId(), outputIdentity,
                glb.bytes(),
                "model/gltf-binary", "glb", "rig-" + MediaDevDubSupport.safeName(request.requestId()), glbLineage);

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schema", MANIFEST_SCHEMA);
        manifest.put("scope", "DEV_ONLY");
        manifest.put("requestId", request.requestId());
        manifest.put("specSha256", parsed.specSha256());
        manifest.put("spec", parsed.canonical());
        manifest.put("video", artifactRef(video));
        manifest.put("glb", artifactRef(glbArtifact));
        if (sceneArtifact != null) manifest.put("scene", artifactRef(sceneArtifact));
        manifest.put("coordinateFrame", coordinateFrame);
        manifest.put("requestFingerprint", requestFingerprint);
        manifest.put("p1OperationDisposition", shared.get("p1OperationDisposition"));
        if (request.canonicalExecution() != null) {
            CreativeOperationSubmissionSnapshot snapshot = request.canonicalExecution().snapshot();
            manifest.put("canonicalOperation", Map.of("scope", "DEV_ONLY",
                    "jobId", request.canonicalExecution().jobId(),
                    "snapshotDigest", creativeSnapshotDigest(snapshot),
                    "operationRef", snapshot.operationRef(), "operationVersion", snapshot.operationVersion(),
                    "stageBindings", snapshot.stages().stream().map(stage -> Map.of(
                            "operationRef", stage.operationRef(), "operationVersion", stage.operationVersion(),
                            "profileRef", stage.profileRef(), "profileVersion", stage.profileVersion(),
                            "configurationDigest", stage.profileConfigurationDigest(),
                            "binding", stage.binding())).toList()));
        }
        if (projectBinding != null) manifest.put("projectBinding", projectBinding.toJsonValue());
        manifest.put("sourceOperationReferences", sourceOperationReferences);
        manifest.put("localPlanBinding", localPlanBinding);
        manifest.put("localProfileBinding", localProfileBinding);
        manifest.put("coordinateProfileBinding", coordinateProfileBinding);
        manifest.put("profile", outputProfile);
        manifest.put("profileConfigurationDigest", profileConfigurationDigest);
        manifest.put("sourceVersions", sourceVersions);
        MediaDevRigSpec.CameraSpec cam = parsed.camera();
        Map<String, Object> camera = new LinkedHashMap<>();
        camera.put("position", vec(cam.position()));
        camera.put("lookAt", vec(cam.lookAt()));
        camera.put("orientationXyzw", quat(MediaDevRigSpec.lookAt(cam.position(), cam.lookAt())));
        camera.put("verticalFovDegrees", cam.fovDegrees());
        camera.put("near", cam.near());
        camera.put("far", cam.far());
        camera.put("projection", "pinhole perspective; looks along local -Z; x_px = W/2 + f*x/depth, y_px = H/2 - f*y/depth, "
                + "f = H / (2 tan(fov/2)); pixel i covers [i, i+1)");
        manifest.put("camera", camera);
        manifest.put("frames", frames);
        manifest.put("frameSetSha256", frameSetSha);
        manifest.put("frameSetDefinition", "SHA-256 over lines 'index:pixelSha256' (pixelSha256 = SHA-256 of the pre-encode "
                + "RGB24 frame bytes, row 0 first)");
        manifest.put("encoder", encoder);
        manifest.put("verification", verification);
        manifest.put("quality", quality);
        manifest.put("qualificationDisposition", "NOT_EVALUATED");
        manifest.put("glbExport", glbInfo);
        manifest.put("assets", assetRefs);
        manifest.put("claims", claims);
        Map<String, Object> manifestLineage = new LinkedHashMap<>(shared);
        manifestLineage.put("kind", KIND_MANIFEST);
        Map<String, Object> siblings = new LinkedHashMap<>();
        if (sceneArtifact != null) siblings.put("scene", artifactRef(sceneArtifact));
        siblings.put("video", artifactRef(video));
        siblings.put("glb", artifactRef(glbArtifact));
        manifestLineage.put("siblings", siblings);
        bindCanonicalArtifact(manifestLineage, request);
        byte[] manifestBytes = MediaDevDubSupport.json(manifest);
        MediaArtifact manifestArtifact = registerOne(context, tenantId, principalId, "manifest", request.requestId(),
                outputIdentity, manifestBytes,
                "application/json", "json", "rig-manifest-" + MediaDevDubSupport.safeName(request.requestId()), manifestLineage);
        return new Render(video, glbArtifact, manifestArtifact, manifest, videoLineage, glbLineage, false,
                sceneArtifact);
    }

    private void revalidateSourceRights(String tenantId, MediaArtifact rigSpecArtifact,
                                        Resolution rigSpecRights, List<ResolvedAsset> assets) {
        Resolution currentRigSpec = admit(tenantId, rigSpecArtifact, "$.rigSpec");
        if (!currentRigSpec.equals(rigSpecRights)) {
            throw new RigRefusedException(409, "RIGHTS_CHANGED",
                    "the rig specification PROCESSING admission changed before output registration; nothing was published",
                    Map.of("artifactId", rigSpecArtifact.artifactId()));
        }
        for (ResolvedAsset asset : assets) {
            Resolution current = admit(tenantId, asset.artifact(), asset.ref().path());
            if (!current.equals(asset.resolution())) {
                throw new RigRefusedException(409, "RIGHTS_CHANGED",
                        "a texture asset's PROCESSING admission changed before output registration; nothing was published",
                        Map.of("path", asset.ref().path(), "artifactId", asset.artifact().artifactId()));
            }
        }
    }

    private MediaArtifact registerOne(MediaDevProjectRenderRuntime.RegistrationContext context,
                                      String tenantId, String principalId, String role, String requestId,
                                      String outputIdentity, byte[] bytes,
                                      String contentType, String extension, String namePrefix, Map<String, Object> lineage) {
        String sha256 = MediaDevProjectRenderRuntime.sha256Hex(bytes);
        Map<String, Object> metadata = new LinkedHashMap<>(lineage);
        metadata.put("purpose", "rig-render-output");
        UploadRequest upload = new UploadRequest(tenantId, principalId, namePrefix + "." + extension, contentType,
                bytes.length, sha256, "INTERNAL", Duration.ofDays(30), metadata);
        String idempotencyKey = "dev-rig:" + role + ":" + MediaDevProjectRenderRuntime.sha256Hex(
                tenantId + "\u0000" + principalId + "\u0000" + outputIdentity);
        MediaDevProjectRenderRuntime.Registered registered;
        try {
            registered = registrar.register(context, upload, idempotencyKey, bytes);
        } catch (IllegalArgumentException conflict) {
            if (conflict.getMessage() != null && conflict.getMessage().contains("Idempotency-Key")) {
                throw new RigRequestReusedException();
            }
            throw new RigRegistrationFailedException(conflict);
        } catch (MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException authorityFailure) {
            throw authorityFailure;
        } catch (RuntimeException failure) {
            throw new RigRegistrationFailedException(failure);
        }
        MediaArtifact artifact = registered.artifact();
        if (!artifact.sha256().equals(sha256)) {
            throw new RigRegistrationFailedException(
                    new IllegalStateException("registered artifact digest does not match produced bytes"));
        }
        return artifact;
    }

    private static Map<String, Object> artifactRef(MediaArtifact artifact) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("artifactId", artifact.artifactId());
        ref.put("artifactVersionId", artifact.versionId());
        ref.put("sha256", artifact.sha256());
        return ref;
    }

    // ------------------------------------------------------------------ helpers

    private static Path privateTempDirectory() {
        try {
            return Files.createTempDirectory("media-dev-rig-",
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
