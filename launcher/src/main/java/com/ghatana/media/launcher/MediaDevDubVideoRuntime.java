package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRequestLedgerContracts.OutputRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Registers an unreviewed video only after proving the source and dub share the same decoded clock. */
final class MediaDevDubVideoRuntime {
    static final String SCHEMA = "media.dev.dub-video.v1";
    static final String PURPOSE = "media.dev.dub.mux.v1";
    static final String ANIMATE_SCHEMA = "media.dev.dub-animated-video.v1";
    static final String ANIMATE_PURPOSE = "media.dev.dub.animate.v1";
    private static final String LANE = "dub.video";
    private static final String ANIMATE_LANE = "dub.animated-video";
    private static final List<String> LINEAGE = List.of("dubVideoSchema", "scope", "kind", "requestId", "source",
            "parent", "audio", "captions", "sourceClock", "measurements", "reviewStatus", "rightsDecision", "toolPins");
    private final MediaRuntime runtime;
    private final MediaDevDubSupport support;
    private final MediaDevDubbingRuntime dubbing;
    private final MediaDevRequestLedger ledger;
    private final MediaDevDubVideoMuxer muxer;

    MediaDevDubVideoRuntime(MediaRuntime runtime, MediaDevDubSupport support, MediaDevDubbingRuntime dubbing,
                           MediaDevRequestLedger ledger, MediaDevDubVideoMuxer muxer) {
        this.runtime = runtime;
        this.support = support;
        this.dubbing = dubbing;
        this.ledger = ledger;
        this.muxer = muxer;
    }

    record Request(String requestId, String videoId, String videoVersion, String timingId, String timingVersion) {
        Request {
            requestId = MediaDevDubSupport.boundedId(requestId, "requestId");
            videoId = MediaDevDubSupport.boundedId(videoId, "videoArtifactId");
            videoVersion = MediaDevDubSupport.boundedId(videoVersion, "videoArtifactVersionId");
            timingId = MediaDevDubSupport.boundedId(timingId, "timingArtifactId");
            timingVersion = MediaDevDubSupport.boundedId(timingVersion, "timingArtifactVersionId");
        }
    }

    MediaDevDubSupport.Output create(MediaDevProjectRenderRuntime.RegistrationContext context, Request request) {
        return create(context, request, false);
    }

    MediaDevDubSupport.Output animate(MediaDevProjectRenderRuntime.RegistrationContext context, Request request) {
        return create(context, request, true);
    }

    private MediaDevDubSupport.Output create(MediaDevProjectRenderRuntime.RegistrationContext context, Request request,
                                              boolean animate) {
        String purpose = animate ? ANIMATE_PURPOSE : PURPOSE;
        String lane = animate ? ANIMATE_LANE : LANE;
        String tenant = context.tenantId(), principal = context.principalId();
        MediaDevDubSupport.requireContext(context, tenant, principal, request.requestId());
        context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        return runtime.devAdmission().run(MediaDevRenderAdmission.LANE_CREATIVE,
                animate ? "dub_video_animate" : "dub_video_mux", tenant, () -> {
            MediaArtifact video = support.exact(tenant, principal, request.videoId(), request.videoVersion());
            MediaArtifact timing = support.exact(tenant, principal, request.timingId(), request.timingVersion());
            if (animate && !MediaDevDubFaceRenderer.SOURCE_SHA.equals(video.sha256())) {
                throw refused("animation requires the exact authored vector face");
            }
            if (!"video/mp4".equalsIgnoreCase(video.contentType())
                    || video.sizeBytes() > MediaDevDubVideoMuxer.MAX_VIDEO_BYTES) {
                throw refused("the source must be a bounded MP4 video");
            }
            var dub = dubbing.reopen(tenant, principal, timing.artifactId())
                    .orElseThrow(() -> refused("the exact dub timing and its registered siblings are required"));
            if (!timing.versionId().equals(dub.timing().artifact().versionId())) throw refused("dub version changed");
            Object clock = timing.metadata().get("sourceClock");
            if (!(clock instanceof Map<?, ?> clockMap) || !(clockMap.get("source") instanceof Map<?, ?> sourceRef)
                    || !(sourceRef.get("artifactId") instanceof String sourceId)
                    || !(sourceRef.get("artifactVersionId") instanceof String sourceVersion)
                    || !(sourceRef.get("sha256") instanceof String sourceDigest)
                    || !(timing.metadata().get("source") instanceof Map<?, ?> inherited)
                    || !sourceId.equals(inherited.get("artifactId"))
                    || !sourceVersion.equals(inherited.get("artifactVersionId"))
                    || !sourceDigest.equals(inherited.get("sha256"))) {
                throw refused("the dub must name its exact decoded source clock");
            }
            MediaArtifact source = support.exact(tenant, principal, sourceId, sourceVersion);
            if (!source.sha256().equals(sourceDigest)) throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
            List<MediaArtifact> inputs = List.of(video, timing, source, dub.audio().artifact(), dub.captions().artifact());
            List<MediaDevDubSupport.Rights> rights = new ArrayList<>();
            for (MediaArtifact input : inputs) {
                support.requireOutputWorkspace(context, input);
                rights.add(support.requireProcessing(tenant, principal, input, purpose));
            }
            Runnable authorize = () -> {
                context.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
                for (int i = 0; i < inputs.size(); i++) {
                    support.requireOutputWorkspace(context, inputs.get(i));
                    support.requireCurrentProcessing(tenant, principal, inputs.get(i), purpose, rights.get(i));
                }
            };
            String fingerprint = MediaDevRequestLedger.fingerprint(purpose, MediaDevDubSupport.ref(video),
                    MediaDevDubSupport.ref(timing), MediaDevDubSupport.ref(source));
            return ledger.run(tenant, principal, lane, request.requestId(), fingerprint, outputs -> {
                authorize.run();
                if (outputs.size() != 1 || !"video".equals(outputs.get(0).role())) throw MediaDevRequestLedger.outputUnavailable(lane);
                var result = reopen(tenant, principal, outputs.get(0).artifactId(), animate)
                        .filter(found -> MediaDevRequestLedger.matchesOutput(found.artifact(), outputs.get(0)))
                        .orElseThrow(() -> MediaDevRequestLedger.outputUnavailable(lane));
                support.requireOutputWorkspace(context, result.artifact());
                finalizeRights(context, result, inputs, animate);
                return result;
            }, () -> {
                var result = produce(context, request, video, source, timing, dub, rights, clock, authorize, animate);
                finalizeRights(context, result, inputs, animate);
                return result;
            },
                    output -> List.of(new OutputRef("video", output.artifact().artifactId(), output.artifact().versionId())),
                    () -> new MediaDevSpeechRuntime.SpeechRequestReusedException(new IllegalArgumentException("requestId reused")));
        });
    }

    private void finalizeRights(MediaDevProjectRenderRuntime.RegistrationContext context,
                                MediaDevDubSupport.Output output, List<MediaArtifact> inputs, boolean animate) {
        if (!support.hasDerivedAuthority()) return;
        if (!(output.lineage().get("toolPins") instanceof Map<?, ?> rawPins)) {
            throw new MediaDevSpeechRuntime.SpeechRefusedException(503, "DUB_VIDEO_PROVENANCE_UNAVAILABLE",
                    "the recorded mux tool pins are unavailable");
        }
        Map<String, Object> pins = new LinkedHashMap<>();
        rawPins.forEach((key, value) -> { if (key instanceof String name) pins.put(name, value); });
        String version = MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubSupport.json(pins));
        support.finalizeChildren(context, List.of(output.artifact()), inputs, animate ? ANIMATE_PURPOSE : PURPOSE,
                animate ? "DUB_VIDEO_ANIMATE" : "DUB_VIDEO_MUX", "ffmpeg",
                version, Map.of("requestId", output.lineage().get("requestId"), "toolPins", pins,
                        "inputs", inputs.stream().map(MediaDevDubSupport::ref).toList()));
    }

    private MediaDevDubSupport.Output produce(MediaDevProjectRenderRuntime.RegistrationContext context, Request request,
            MediaArtifact video, MediaArtifact source, MediaArtifact timing, MediaDevDubbingRuntime.Dub dub,
            List<MediaDevDubSupport.Rights> rights, Object clock, Runnable authorize, boolean animate) {
        Path work = null;
        String stage = "SOURCE_READBACK";
        try {
            authorize.run();
            work = Files.createTempDirectory("media-dev-dub-video-");
            Path videoFile = stage(context, video, work.resolve("source.mp4"), MediaDevDubVideoMuxer.MAX_VIDEO_BYTES);
            Path sourceFile = stage(context, source, work.resolve("source.wav"), MediaDevSpeechRuntime.MAX_SOURCE_BYTES);
            Path audioFile = stage(context, dub.audio().artifact(), work.resolve("dub.wav"), MediaDevDubVideoMuxer.MAX_OUTPUT_BYTES);
            Path captionsFile = stage(context, dub.captions().artifact(), work.resolve("captions.vtt"), MediaDevWebVtt.MAX_BYTES);
            Path output = work.resolve(animate ? "animated.mp4" : "dub.mp4");
            String purpose = animate ? ANIMATE_PURPOSE : PURPOSE;
            String provenance = MediaDevRequestLedger.fingerprint(purpose, context.tenantId(), context.principalId(), request.requestId());
            Map<String, Object> measurements;
            if (animate) {
                Path baseline = work.resolve("mux.mp4");
                var document = support.readDocument(context.tenantId(), context.principalId(), timing);
                stage = "PREDICTED_POSE_VALIDATION";
                MediaDevDubFaceRenderer.poses(document, dub.audio().artifact().sha256());
                stage = "SOURCE_MUX";
                Map<String, Object> mux = muxer.mux(videoFile, sourceFile, audioFile, captionsFile, baseline, provenance, authorize);
                stage = "ANIMATED_RENDER_READBACK";
                Map<String, Object> rendered = muxer.animate(videoFile, baseline, audioFile, document, output, authorize, provenance);
                measurements = Map.of("sourceMux", mux, "animation", rendered);
            } else {
                stage = "SOURCE_MUX";
                measurements = muxer.mux(videoFile, sourceFile, audioFile, captionsFile, output, provenance, authorize);
            }
            stage = "OUTPUT_READBACK";
            Map<String, Object> lineage = new LinkedHashMap<>();
            lineage.put("dubVideoSchema", animate ? ANIMATE_SCHEMA : SCHEMA);
            lineage.put("scope", "DEV_ONLY");
            lineage.put("kind", animate ? "LOCAL_ANIMATED_DUB_VIDEO_UNREVIEWED" : "LOCAL_DUBBED_VIDEO_UNREVIEWED");
            lineage.put("requestId", request.requestId());
            lineage.put("source", MediaDevDubSupport.ref(video));
            lineage.put("parent", MediaDevDubSupport.ref(dub.timing().artifact()));
            lineage.put("audio", MediaDevDubSupport.ref(dub.audio().artifact()));
            lineage.put("captions", MediaDevDubSupport.ref(dub.captions().artifact()));
            lineage.put("sourceClock", clock);
            lineage.put("measurements", measurements);
            lineage.put("toolPins", muxer.toolPins());
            lineage.put("reviewStatus", "UNREVIEWED");
            lineage.put("rightsDecision", rights.stream().map(MediaDevDubSupport.Rights::evidenceRef).toList());
            authorize.run();
            return support.register(context, MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE,
                    context.tenantId(), context.principalId(), "INTERNAL", animate ? ANIMATE_LANE : LANE,
                    request.requestId(), Files.readAllBytes(output),
                    "video/mp4", "mp4", animate ? "dub-animated-video" : "dub-video", purpose, lineage, authorize);
        } catch (IOException failure) {
            Map<String, Object> details = failure instanceof MediaDevDubFaceRenderer.PoseValidationException pose
                    ? Map.of("stage", stage, "reason", pose.reason()) : Map.of("stage", stage);
            throw new MediaDevSpeechRuntime.SpeechRefusedException(422, "DUB_VIDEO_MUX_UNAVAILABLE",
                    "the bounded protected mux or independent readback could not complete; nothing was registered",
                    details);
        } finally {
            if (work != null) try (var files = Files.walk(work)) {
                files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (IOException ignored) { }
        }
    }

    private Path stage(MediaDevProjectRenderRuntime.RegistrationContext context, MediaArtifact artifact,
                       Path file, long limit) throws IOException {
        if (artifact.sizeBytes() <= 0 || artifact.sizeBytes() > limit) throw refused("artifact exceeds its staging limit");
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        try (OutputStream output = new DigestOutputStream(Files.newOutputStream(file), hash)) {
            runtime.copyArtifactContent(context.tenantId(), context.principalId(), artifact.artifactId(), artifact.version(),
                    output, limit).orElseThrow(MediaDevProjectRenderRuntime.SourceVersionUnavailableException::new);
        }
        if (Files.size(file) != artifact.sizeBytes() || !HexFormat.of().formatHex(hash.digest()).equals(artifact.sha256())) {
            throw new MediaDevProjectRenderRuntime.SourceVersionUnavailableException();
        }
        return file;
    }

    java.util.Optional<MediaDevDubSupport.Output> reopen(String tenant, String principal, String id) {
        return reopen(tenant, principal, id, false);
    }

    java.util.Optional<MediaDevDubSupport.Output> reopen(String tenant, String principal, String id, boolean animate) {
        return support.reopen(tenant, principal, id, "dubVideoSchema", animate ? ANIMATE_SCHEMA : SCHEMA, LINEAGE)
                .map(output -> {
                    support.requireProcessing(tenant, principal, output.artifact(), animate ? ANIMATE_PURPOSE : PURPOSE);
                    return output;
                });
    }

    private static MediaDevSpeechRuntime.SpeechRefusedException refused(String reason) {
        return new MediaDevSpeechRuntime.SpeechRefusedException(422, "DUB_VIDEO_SOURCE_INVALID", reason);
    }
}
