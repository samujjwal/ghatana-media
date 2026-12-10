package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.AudioStreamSession;
import com.ghatana.audio.streaming.CanonicalStreamFramePort;
import com.ghatana.video.streaming.CanonicalVideoStreamFramePort;
import com.ghatana.video.streaming.VideoFrameTimebase;
import com.ghatana.video.streaming.VideoStreamSession;
import com.ghatana.media.provider.aws.PostgresqlMediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaStreamingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamAck;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.CanonicalStreamSessionOpenRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTimeStatus;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Separate JVM seed and recovery phases for canonical PostgreSQL audio and video stream state. */
public final class MediaRuntimePostgresqlAudioStreamRestartWorker {
    private static final String PRINCIPAL_ID = "principal-audio-restart";
    private static final String PRINCIPAL_VIDEO_ID = "principal-video-restart";
    private static final String PROVIDER_ID = "fixture-audio-streaming-provider";
    private static final String VIDEO_PROVIDER_ID = "fixture-video-streaming-provider";
    private static final String MULTIMODAL_PROVIDER_ID = "fixture-multimodal-streaming-provider";
    private static final String AUDIO_WORKSPACE_ID = "workspace-audio-restart";
    private static final String VIDEO_WORKSPACE_ID = "workspace-video-restart";
    private static final String MULTIMODAL_WORKSPACE_ID = "workspace-multimodal-restart";
    private static final String MULTIMODAL_PRINCIPAL_ID = "principal-multimodal-restart";
    private static final String PURPOSE = "media.stream.audio.capture";
    private static final String VIDEO_PURPOSE = "media.stream.video.capture";
    private static final String MULTIMODAL_PURPOSE = "media.stream.multimodal.capture";
    private static final String SOURCE_VERSION = "source@v1";
    private static final String MULTIMODAL_SOURCE_REF = "source-multimodal@v1";
    private static final String MULTIMODAL_CLOCK_DOMAIN = "camera.clock.v1";
    private static final long INITIAL_SOURCE_CURSOR = 900L;
    private static final VideoFrameTimebase.SourceTimestamp INITIAL_VIDEO_PTS =
            VideoFrameTimebase.SourceTimestamp.known(-9_007_199_254_740_993L, 1001, 30000, "camera.clock.v1");
    private static final VideoFrameTimebase.SourceTimestamp NEXT_VIDEO_PTS =
            VideoFrameTimebase.SourceTimestamp.known(Long.MIN_VALUE + 17, 1, 90_000, "camera.clock.v1");
    private static final VideoFrameTimebase.SourceTimestamp UNKNOWN_VIDEO_PTS =
            VideoFrameTimebase.SourceTimestamp.unknown("source omitted presentation time");

    private record RuntimeFixture(MediaRuntime runtime, CountingLocalStreamingProvider provider) { }
    private record MultimodalRuntimeFixture(MediaRuntime runtime, RecordingMultimodalStreamingProvider provider) { }

    private MediaRuntimePostgresqlAudioStreamRestartWorker() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("mode, binding file, marker, tenant required");
        String mode = args[0];
        Path bindingFile = Path.of(args[1]);
        Path marker = Path.of(args[2]);
        String tenantId = args[3];
        switch (mode) {
            case "seed" -> seedAndWait(bindingFile, marker, tenantId);
            case "recover" -> recover(bindingFile, marker, tenantId);
            case "seed-video" -> seedVideoAndWait(bindingFile, marker, tenantId);
            case "recover-video" -> recoverVideo(bindingFile, marker, tenantId);
            case "seed-multimodal" -> seedMultimodalAndWait(bindingFile, marker, tenantId);
            case "recover-multimodal" -> recoverMultimodal(bindingFile, marker, tenantId);
            default -> throw new IllegalArgumentException("unsupported media stream restart mode: " + mode);
        }
    }

    private static void seedAndWait(Path bindingFile, Path marker, String tenantId) throws Exception {
        Path root = marker.getParent().resolve("media-audio-runtime-root");
        Files.createDirectories(root);
        RuntimeFixture fixture = newRuntime(root, StreamKind.AUDIO);
        MediaRuntime runtime = fixture.runtime();
        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    tenantId, PRINCIPAL_ID, "audio-restart-correlation", StreamKind.AUDIO,
                    PROVIDER_ID, 128, Duration.ofMinutes(5), Map.of(), governance()),
                    new AuthenticatedPrincipal(tenantId, PRINCIPAL_ID, Instant.now()), AUDIO_WORKSPACE_ID);
            runtime.connectStream(tenantId, registration.session().sessionId(), registration.connectionToken());
            CanonicalStreamFramePort port = runtime.audioStreamFramePort(
                    tenantId, PRINCIPAL_ID, registration.session().sessionId(), registration.connectionToken());
            CanonicalStreamFramePort.Binding binding = port.currentBinding(
                    tenantId, registration.session().sessionId(), PRINCIPAL_ID).orElseThrow();
            require(binding.lastAcknowledgedSequence() == -1, "new audio session must start before frame zero");
            require(port.offer(binding, frame(0, INITIAL_SOURCE_CURSOR))
                            .equals(CanonicalStreamFramePort.Result.acknowledged(0)),
                    "seed frame zero must be acknowledged by the canonical store");
            var stored = runtime.stream(tenantId, binding.streamId()).orElseThrow();
            require(stored.lastSequence() == 0,
                    "frame zero cursor must be durable before process termination");
            require(SOURCE_VERSION.equals(stored.sourceVersion())
                            && stored.sourceCursor() == INITIAL_SOURCE_CURSOR,
                    "synthetic source checkpoint must commit with the frame-zero ACK before process termination");

            Properties properties = new Properties();
            properties.setProperty("tenantId", binding.tenantId());
            properties.setProperty("principalId", binding.principalId());
            properties.setProperty("streamId", binding.streamId());
            properties.setProperty("purposeRef", binding.purposeRef());
            properties.setProperty("sessionRevision", Long.toString(binding.sessionRevision()));
            properties.setProperty("storeVersion", Long.toString(binding.storeVersion()));
            properties.setProperty("lastAcknowledgedSequence", Long.toString(binding.lastAcknowledgedSequence()));
            properties.setProperty("leaseExpiresAt", binding.leaseExpiresAt().toString());
            properties.setProperty("connectionToken", registration.connectionToken());
            try (var output = Files.newOutputStream(bindingFile)) {
                properties.store(output, "synthetic caller-held token and pre-ACK binding for restart test");
            }
            write(marker, "FRAME_ZERO_ACKNOWLEDGED");
            // The parent terminates this process after the durable ACK marker appears.
            while (true) Thread.sleep(60_000);
        } finally {
            runtime.close();
        }
    }

    private static void recover(Path bindingFile, Path marker, String tenantId) throws Exception {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(bindingFile)) {
            properties.load(input);
        }
        CanonicalStreamFramePort.Binding preRestartBinding = new CanonicalStreamFramePort.Binding(
                properties.getProperty("streamId"), properties.getProperty("tenantId"),
                properties.getProperty("principalId"), properties.getProperty("purposeRef"),
                Long.parseLong(properties.getProperty("sessionRevision")),
                Long.parseLong(properties.getProperty("storeVersion")),
                Long.parseLong(properties.getProperty("lastAcknowledgedSequence")),
                Instant.parse(properties.getProperty("leaseExpiresAt")));
        String token = properties.getProperty("connectionToken");
        Path root = marker.getParent().resolve("media-audio-runtime-root");
        RuntimeFixture fixture = newRuntime(root, StreamKind.AUDIO);
        MediaRuntime runtime = fixture.runtime();
        try {
            require(runtime.streamWorkspaceId(tenantId, PRINCIPAL_ID, preRestartBinding.streamId())
                            .orElseThrow().equals(AUDIO_WORKSPACE_ID),
                    "exact host-resolved workspace attribution must survive PostgreSQL process restart");
            runtime.connectStream(tenantId, preRestartBinding.streamId(), token);
            CanonicalStreamFramePort port = runtime.audioStreamFramePort(
                    tenantId, PRINCIPAL_ID, preRestartBinding.streamId(), token);
            CanonicalStreamFramePort.Binding resumed = port.currentBinding(
                    tenantId, preRestartBinding.streamId(), PRINCIPAL_ID).orElseThrow();

            require(resumed.streamId().equals(preRestartBinding.streamId()), "stream identity changed on restart");
            require(resumed.tenantId().equals(preRestartBinding.tenantId()), "tenant binding changed on restart");
            require(resumed.principalId().equals(preRestartBinding.principalId()), "principal changed on restart");
            require(resumed.purposeRef().equals(PURPOSE), "source-defined stream purpose changed on restart");
            require(resumed.sessionRevision() == preRestartBinding.sessionRevision() + 1,
                    "reconnect generation must advance after restart");
            require(resumed.lastAcknowledgedSequence() == 0,
                    "frame zero ACK cursor must be restored from PostgreSQL");
            var restored = runtime.stream(tenantId, resumed.streamId()).orElseThrow();
            require(SOURCE_VERSION.equals(restored.sourceVersion())
                            && restored.sourceCursor() == INITIAL_SOURCE_CURSOR,
                    "exact synthetic source checkpoint must be restored from PostgreSQL after process restart");

            var beforeForeignResume = runtime.stream(tenantId, resumed.streamId()).orElseThrow();
            requireReconnectRejected(runtime, tenantId, "foreign-audio-principal",
                    resumed.streamId(), token, "foreign audio principal");
            requireReconnectRejected(runtime, "foreign-audio-tenant", PRINCIPAL_ID,
                    resumed.streamId(), token, "foreign audio tenant");
            require(runtime.stream(tenantId, resumed.streamId()).orElseThrow().equals(beforeForeignResume),
                    "foreign audio reconnect attempts must leave the restored session and checkpoint unchanged");
            require(fixture.provider().calls() == 0,
                    "foreign audio reconnect attempts must not dispatch a provider frame");

            // Old generation and duplicate sequence are refused before any provider invocation.
            require(port.offer(preRestartBinding, frame(1, INITIAL_SOURCE_CURSOR + 1)).disposition()
                            == CanonicalStreamFramePort.Disposition.NOT_ADMITTED,
                    "pre-restart binding must not submit into the new connection generation");
            require(port.offer(resumed, frame(0, INITIAL_SOURCE_CURSOR)).disposition()
                            == CanonicalStreamFramePort.Disposition.NOT_ADMITTED,
                    "durably acknowledged frame zero must not be replayed");
            require(fixture.provider().calls() == 0,
                    "stale and duplicate frames must not invoke the provider");

            require(port.offer(resumed, frame(1, INITIAL_SOURCE_CURSOR + 2)).disposition()
                            == CanonicalStreamFramePort.Disposition.NOT_ADMITTED,
                    "a skipped source cursor must be rejected before provider dispatch");
            var afterRejectedSourceCursor = runtime.stream(tenantId, resumed.streamId()).orElseThrow();
            require(afterRejectedSourceCursor.lastSequence() == 0
                            && SOURCE_VERSION.equals(afterRejectedSourceCursor.sourceVersion())
                            && afterRejectedSourceCursor.sourceCursor() == INITIAL_SOURCE_CURSOR,
                    "rejected source cursor must not advance the ACK or durable source checkpoint");
            require(fixture.provider().calls() == 0,
                    "rejected source cursor must not invoke the provider");

            require(port.offer(resumed, frame(1, INITIAL_SOURCE_CURSOR + 1))
                            .equals(CanonicalStreamFramePort.Result.acknowledged(1)),
                    "frame one must be the next accepted sequence after restart");
            require(fixture.provider().calls() == 1, "only the new frame may invoke the provider");
            var durable = runtime.stream(tenantId, resumed.streamId()).orElseThrow();
            require(durable.lastSequence() == 1, "next frame ACK must be durable after process restart");
            require(SOURCE_VERSION.equals(durable.sourceVersion())
                            && durable.sourceCursor() == INITIAL_SOURCE_CURSOR + 1,
                    "accepted frame must atomically advance the durable source checkpoint with its ACK");
            require(durable.reconnectCount() == 2, "durable reconnect generation must be two");
            write(marker, "SOURCE_CHECKPOINT_DURABLE_CURSOR_AND_REPLAY_FENCE_VERIFIED");
        } finally {
            runtime.close();
        }
    }

    private static void seedVideoAndWait(Path bindingFile, Path marker, String tenantId) throws Exception {
        Path root = marker.getParent().resolve("media-video-runtime-root");
        Files.createDirectories(root);
        RuntimeFixture fixture = newRuntime(root, StreamKind.VIDEO);
        MediaRuntime runtime = fixture.runtime();
        try {
            var registration = runtime.openStream(new StreamSessionRequest(
                    tenantId, PRINCIPAL_VIDEO_ID, "video-restart-correlation", StreamKind.VIDEO,
                    VIDEO_PROVIDER_ID, 128, Duration.ofMinutes(5), Map.of(), videoGovernance(),
                    "camera.clock.v1"),
                    new AuthenticatedPrincipal(tenantId, PRINCIPAL_VIDEO_ID, Instant.now()), VIDEO_WORKSPACE_ID);
            runtime.connectStream(tenantId, PRINCIPAL_VIDEO_ID,
                    registration.session().sessionId(), registration.connectionToken());
            CanonicalVideoStreamFramePort port = runtime.videoStreamFramePort(
                    tenantId, PRINCIPAL_VIDEO_ID,
                    registration.session().sessionId(), registration.connectionToken());
            CanonicalVideoStreamFramePort.Binding binding = port.currentBinding(
                    tenantId, registration.session().sessionId(), PRINCIPAL_VIDEO_ID).orElseThrow();
            require(binding.lastAcknowledgedSequence() == -1,
                    "new video session must start before frame zero");
            require(port.offer(binding, videoFrame(0, INITIAL_SOURCE_CURSOR, INITIAL_VIDEO_PTS)).equals(
                            CanonicalVideoStreamFramePort.Result.acknowledged(0)),
                    "seed video frame zero must be acknowledged by the canonical store");
            var stored = runtime.stream(tenantId, PRINCIPAL_VIDEO_ID, binding.streamId()).orElseThrow();
            require(stored.lastSequence() == 0,
                    "video frame zero cursor must be durable before process termination");
            require(SOURCE_VERSION.equals(stored.sourceVersion())
                            && stored.sourceCursor() == INITIAL_SOURCE_CURSOR,
                    "video source version and cursor must commit with frame-zero ACK");
            require("camera.clock.v1".equals(stored.clockDomainRef()),
                    "session clock-domain binding must persist with the frame-zero ACK");
            require(binding.sourcePresentationTime() == null,
                    "pre-ACK binding must not claim frame-zero source presentation time");
            require(sourcePresentationTimeMatches(stored.sourcePresentationTime(), INITIAL_VIDEO_PTS),
                    "exact synthetic video PTS must be durable with frame-zero source position");

            Properties properties = new Properties();
            properties.setProperty("tenantId", binding.tenantId());
            properties.setProperty("principalId", binding.principalId());
            properties.setProperty("streamId", binding.streamId());
            properties.setProperty("purposeRef", binding.purposeRef());
            properties.setProperty("sessionRevision", Long.toString(binding.sessionRevision()));
            properties.setProperty("storeVersion", Long.toString(binding.storeVersion()));
            properties.setProperty("lastAcknowledgedSequence", Long.toString(binding.lastAcknowledgedSequence()));
            properties.setProperty("leaseExpiresAt", binding.leaseExpiresAt().toString());
            properties.setProperty("connectionToken", registration.connectionToken());
            try (var output = Files.newOutputStream(bindingFile)) {
                properties.store(output, "synthetic caller-held token and pre-ACK video binding for restart test");
            }
            write(marker, "VIDEO_FRAME_ZERO_ACKNOWLEDGED");
            // The parent terminates this process after the durable ACK marker appears.
            while (true) Thread.sleep(60_000);
        } finally {
            runtime.close();
        }
    }

    private static void recoverVideo(Path bindingFile, Path marker, String tenantId) throws Exception {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(bindingFile)) {
            properties.load(input);
        }
        CanonicalVideoStreamFramePort.Binding preRestartBinding = new CanonicalVideoStreamFramePort.Binding(
                properties.getProperty("streamId"), properties.getProperty("tenantId"),
                properties.getProperty("principalId"), properties.getProperty("purposeRef"),
                Long.parseLong(properties.getProperty("sessionRevision")),
                Long.parseLong(properties.getProperty("storeVersion")),
                Long.parseLong(properties.getProperty("lastAcknowledgedSequence")),
                Instant.parse(properties.getProperty("leaseExpiresAt")));
        String token = properties.getProperty("connectionToken");
        Path root = marker.getParent().resolve("media-video-runtime-root");
        RuntimeFixture fixture = newRuntime(root, StreamKind.VIDEO);
        MediaRuntime runtime = fixture.runtime();
        try {
            require(runtime.streamWorkspaceId(tenantId, PRINCIPAL_VIDEO_ID, preRestartBinding.streamId())
                            .orElseThrow().equals(VIDEO_WORKSPACE_ID),
                    "exact host-resolved video workspace attribution must survive PostgreSQL process restart");
            runtime.connectStream(tenantId, PRINCIPAL_VIDEO_ID, preRestartBinding.streamId(), token);
            CanonicalVideoStreamFramePort port = runtime.videoStreamFramePort(
                    tenantId, PRINCIPAL_VIDEO_ID, preRestartBinding.streamId(), token);
            CanonicalVideoStreamFramePort.Binding resumed = port.currentBinding(
                    tenantId, preRestartBinding.streamId(), PRINCIPAL_VIDEO_ID).orElseThrow();

            require(resumed.streamId().equals(preRestartBinding.streamId()), "video stream identity changed on restart");
            require(resumed.tenantId().equals(preRestartBinding.tenantId()), "video tenant binding changed on restart");
            require(resumed.principalId().equals(preRestartBinding.principalId()), "video principal changed on restart");
            require(resumed.purposeRef().equals(VIDEO_PURPOSE), "video source-defined purpose changed on restart");
            require(resumed.sessionRevision() == preRestartBinding.sessionRevision() + 1,
                    "video reconnect generation must advance after restart");
            require(resumed.lastAcknowledgedSequence() == 0,
                    "video frame zero ACK cursor must be restored from PostgreSQL");
            var restored = runtime.stream(tenantId, PRINCIPAL_VIDEO_ID, resumed.streamId()).orElseThrow();
            require(SOURCE_VERSION.equals(restored.sourceVersion())
                            && restored.sourceCursor() == INITIAL_SOURCE_CURSOR,
                    "video source version and cursor must be restored exactly after restart");
            require(INITIAL_VIDEO_PTS.equals(resumed.sourcePresentationTime())
                            && sourcePresentationTimeMatches(restored.sourcePresentationTime(), INITIAL_VIDEO_PTS),
                    "signed ticks, rational timebase, opaque clock ID and status must round-trip after restart");
            require("camera.clock.v1".equals(restored.clockDomainRef()),
                    "session clock-domain binding must remain exact across restart and reconnect");

            var beforeForeignResume = runtime.stream(tenantId, resumed.streamId()).orElseThrow();
            requireReconnectRejected(runtime, tenantId, "foreign-video-principal",
                    resumed.streamId(), token, "foreign video principal");
            requireReconnectRejected(runtime, "foreign-video-tenant", PRINCIPAL_VIDEO_ID,
                    resumed.streamId(), token, "foreign video tenant");
            require(runtime.stream(tenantId, resumed.streamId()).orElseThrow().equals(beforeForeignResume),
                    "foreign video reconnect attempts must leave restored source position and PTS unchanged");
            require(fixture.provider().calls() == 0,
                    "foreign video reconnect attempts must not dispatch a provider frame");

            require(port.offer(preRestartBinding,
                            videoFrame(1, INITIAL_SOURCE_CURSOR + 1, NEXT_VIDEO_PTS)).disposition()
                            == CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED,
                    "pre-restart video binding must not submit into the new connection generation");
            require(port.offer(resumed,
                            videoFrame(0, INITIAL_SOURCE_CURSOR, INITIAL_VIDEO_PTS)).disposition()
                            == CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED,
                    "durably acknowledged video frame zero must not be replayed");
            require(fixture.provider().calls() == 0,
                    "stale and duplicate video frames must not invoke the provider");

            require(port.offer(resumed, videoFrame(1, INITIAL_SOURCE_CURSOR + 1)).disposition()
                            == CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED,
                    "a source-bound VIDEO frame without an observation must be rejected");
            var afterMissingPts = runtime.stream(tenantId, PRINCIPAL_VIDEO_ID, resumed.streamId()).orElseThrow();
            require(afterMissingPts.lastSequence() == 0
                            && SOURCE_VERSION.equals(afterMissingPts.sourceVersion())
                            && afterMissingPts.sourceCursor() == INITIAL_SOURCE_CURSOR
                            && sourcePresentationTimeMatches(
                                    afterMissingPts.sourcePresentationTime(), INITIAL_VIDEO_PTS),
                    "missing PTS must leave video ACK, cursor and prior PTS unchanged");
            require(fixture.provider().calls() == 0,
                    "missing source PTS must be rejected before provider dispatch");

            require(port.offer(resumed, videoFrame(1, INITIAL_SOURCE_CURSOR + 2, NEXT_VIDEO_PTS)).disposition()
                            == CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED,
                    "a skipped source cursor must be rejected before provider dispatch");
            var afterRejectedCursor = runtime.stream(tenantId, PRINCIPAL_VIDEO_ID, resumed.streamId()).orElseThrow();
            require(afterRejectedCursor.lastSequence() == 0
                            && SOURCE_VERSION.equals(afterRejectedCursor.sourceVersion())
                            && afterRejectedCursor.sourceCursor() == INITIAL_SOURCE_CURSOR
                            && sourcePresentationTimeMatches(
                                    afterRejectedCursor.sourcePresentationTime(), INITIAL_VIDEO_PTS),
                    "rejected cursor must leave ACK, cursor and PTS unchanged");
            require(fixture.provider().calls() == 0,
                    "rejected video source cursor must not invoke the provider");

            require(port.offer(resumed, videoFrame(1, INITIAL_SOURCE_CURSOR + 1, NEXT_VIDEO_PTS)).equals(
                            CanonicalVideoStreamFramePort.Result.acknowledged(1)),
                    "video frame one must be the next accepted sequence after restart");
            require(fixture.provider().calls() == 1, "only the new video frame may invoke the provider");
            var durable = runtime.stream(tenantId, PRINCIPAL_VIDEO_ID, resumed.streamId()).orElseThrow();
            require(durable.lastSequence() == 1, "next video frame ACK must be durable after process restart");
            require(SOURCE_VERSION.equals(durable.sourceVersion())
                            && durable.sourceCursor() == INITIAL_SOURCE_CURSOR + 1
                            && sourcePresentationTimeMatches(durable.sourcePresentationTime(), NEXT_VIDEO_PTS),
                    "accepted next cursor, exact PTS and Media ACK must commit atomically");

            var afterKnown = port.currentBinding(tenantId, resumed.streamId(), PRINCIPAL_VIDEO_ID).orElseThrow();
            require(port.offer(afterKnown, videoFrame(2, INITIAL_SOURCE_CURSOR + 2, UNKNOWN_VIDEO_PTS)).equals(
                            CanonicalVideoStreamFramePort.Result.acknowledged(2)),
                    "explicit UNKNOWN PTS must be accepted for the exact next source cursor");
            require(fixture.provider().calls() == 2, "one provider call is expected for each accepted VIDEO frame");
            var durableUnknown = runtime.stream(tenantId, PRINCIPAL_VIDEO_ID, resumed.streamId()).orElseThrow();
            require(durableUnknown.lastSequence() == 2
                            && durableUnknown.sourceCursor() == INITIAL_SOURCE_CURSOR + 2
                            && sourcePresentationTimeMatches(durableUnknown.sourcePresentationTime(), UNKNOWN_VIDEO_PTS),
                    "UNKNOWN must persist its reason without fabricated ticks or clock fields");

            var beforeEos = port.currentBinding(tenantId, resumed.streamId(), PRINCIPAL_VIDEO_ID).orElseThrow();
            require(port.endOfStreamWithFeedback(beforeEos).result().equals(
                            CanonicalVideoStreamFramePort.Result.acknowledged(3)),
                    "video EOS must receive the next canonical Media ACK");
            var afterEos = runtime.stream(tenantId, PRINCIPAL_VIDEO_ID, resumed.streamId()).orElseThrow();
            require(afterEos.lastSequence() == 3
                            && SOURCE_VERSION.equals(afterEos.sourceVersion())
                            && afterEos.sourceCursor() == INITIAL_SOURCE_CURSOR + 2
                            && sourcePresentationTimeMatches(afterEos.sourcePresentationTime(), UNKNOWN_VIDEO_PTS),
                    "EOS ACK must preserve the last source checkpoint and exact PTS observation");
            require(durable.reconnectCount() == 2, "durable video reconnect generation must be two");
            write(marker, "VIDEO_DURABLE_SOURCE_PTS_ACK_AND_REPLAY_FENCE_VERIFIED");
        } finally {
            runtime.close();
        }
    }

    private static void seedMultimodalAndWait(Path bindingFile, Path marker, String tenantId) throws Exception {
        Path root = marker.getParent().resolve("media-multimodal-runtime-root");
        Files.createDirectories(root);
        MultimodalRuntimeFixture fixture = newMultimodalRuntime(root);
        MediaRuntime runtime = fixture.runtime();
        try {
            StreamSessionRequest request = new StreamSessionRequest(
                    tenantId, MULTIMODAL_PRINCIPAL_ID, "multimodal-restart-correlation", StreamKind.MULTIMODAL,
                    MULTIMODAL_PROVIDER_ID, 512, Duration.ofMinutes(5), Map.of(), multimodalGovernance(),
                    MULTIMODAL_CLOCK_DOMAIN);
            var registration = runtime.openCanonicalStreamSession(
                    new CanonicalStreamSessionOpenRequest(request, MULTIMODAL_SOURCE_REF, 0),
                    new AuthenticatedPrincipal(tenantId, MULTIMODAL_PRINCIPAL_ID, Instant.now()),
                    MULTIMODAL_WORKSPACE_ID);
            String sessionId = registration.session().sessionId();
            String token = registration.connectionToken();
            runtime.connectStream(tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId, token);

            CanonicalStreamFramePort audioPort = runtime.audioStreamFramePort(
                    tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId, token);
            CanonicalVideoStreamFramePort videoPort = runtime.videoStreamFramePort(
                    tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId, token);
            var initialAudioBinding = audioPort.currentBinding(tenantId, sessionId, MULTIMODAL_PRINCIPAL_ID)
                    .orElseThrow();
            var initialSession = runtime.stream(tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId).orElseThrow();
            require(initialAudioBinding.streamId().equals(sessionId)
                            && initialAudioBinding.lastAcknowledgedSequence() == -1
                            && initialAudioBinding.sourceCursor() == null
                            && MULTIMODAL_CLOCK_DOMAIN.equals(initialAudioBinding.clockDomainRef())
                            && MULTIMODAL_SOURCE_REF.equals(initialSession.sourceRef()),
                    "audio bridge must bind to the new shared MULTIMODAL session and empty cursor");
            require(audioPort.offer(initialAudioBinding, frame(0, INITIAL_SOURCE_CURSOR))
                            .equals(CanonicalStreamFramePort.Result.acknowledged(0)),
                    "AUDIO frame zero must be accepted on the shared session");
            require(fixture.provider().modalities().equals(List.of(StreamFrameModality.AUDIO)),
                    "canonical provider must observe the explicit AUDIO modality tag");

            var afterAudio = runtime.stream(tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId).orElseThrow();
            require(afterAudio.streamKind() == StreamKind.MULTIMODAL
                            && afterAudio.lastSequence() == 0
                            && SOURCE_VERSION.equals(afterAudio.sourceVersion())
                            && afterAudio.sourceCursor() == INITIAL_SOURCE_CURSOR
                            && afterAudio.lastFrameModality() == StreamFrameModality.AUDIO
                            && afterAudio.sourcePresentationTime() == null
                            && MULTIMODAL_SOURCE_REF.equals(afterAudio.sourceRef())
                            && MULTIMODAL_CLOCK_DOMAIN.equals(afterAudio.clockDomainRef()),
                    "AUDIO must advance the shared sequence/source cursor and clear VIDEO PTS");
            var staleAudioBinding = audioPort.currentBinding(tenantId, sessionId, MULTIMODAL_PRINCIPAL_ID)
                    .orElseThrow();

            var videoBinding = videoPort.currentBinding(tenantId, sessionId, MULTIMODAL_PRINCIPAL_ID)
                    .orElseThrow();
            require(videoBinding.streamId().equals(sessionId)
                            && videoBinding.lastAcknowledgedSequence() == 0
                            && videoBinding.sourceCursor() == INITIAL_SOURCE_CURSOR
                            && MULTIMODAL_CLOCK_DOMAIN.equals(videoBinding.clockDomainRef())
                            && MULTIMODAL_SOURCE_REF.equals(
                                    runtime.stream(tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId)
                                            .orElseThrow().sourceRef())
                            && videoBinding.sourcePresentationTime() == null,
                    "video bridge must resolve the same session and shared AUDIO checkpoint");
            require(videoPort.offer(videoBinding,
                            videoFrame(1, INITIAL_SOURCE_CURSOR + 1, INITIAL_VIDEO_PTS)).equals(
                            CanonicalVideoStreamFramePort.Result.acknowledged(1)),
                    "VIDEO frame one must interleave on the same session-global sequence");
            require(fixture.provider().modalities().equals(
                            List.of(StreamFrameModality.AUDIO, StreamFrameModality.VIDEO)),
                    "the provider must observe AUDIO then VIDEO tags from the shared session");

            var afterVideo = runtime.stream(tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId).orElseThrow();
            require(afterVideo.sessionId().equals(sessionId)
                            && afterVideo.lastSequence() == 1
                            && afterVideo.sourceCursor() == INITIAL_SOURCE_CURSOR + 1
                            && afterVideo.lastFrameModality() == StreamFrameModality.VIDEO
                            && MULTIMODAL_SOURCE_REF.equals(afterVideo.sourceRef())
                            && MULTIMODAL_CLOCK_DOMAIN.equals(afterVideo.clockDomainRef())
                            && sourcePresentationTimeMatches(afterVideo.sourcePresentationTime(), INITIAL_VIDEO_PTS),
                    "VIDEO must atomically advance the shared cursor/ACK and retain its exact PTS");

            var afterVideoBinding = videoPort.currentBinding(tenantId, sessionId, MULTIMODAL_PRINCIPAL_ID)
                    .orElseThrow();
            require(audioPort.offer(staleAudioBinding, frame(1, INITIAL_SOURCE_CURSOR + 1)).disposition()
                            == CanonicalStreamFramePort.Disposition.NOT_ADMITTED,
                    "a stale AUDIO binding cannot write over the newer VIDEO ACK");
            require(videoPort.offer(afterVideoBinding,
                            videoFrame(2, INITIAL_SOURCE_CURSOR + 3, NEXT_VIDEO_PTS)).disposition()
                            == CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED,
                    "a source cursor gap cannot advance the shared VIDEO sequence");
            try {
                runtime.acceptFrame(new StreamFrame(
                        tenantId, sessionId, token, 2, new byte[] {9}, false, Instant.now(),
                        SOURCE_VERSION, INITIAL_SOURCE_CURSOR + 2,
                        SourcePresentationTime.known(33, 1, 30_000, MULTIMODAL_CLOCK_DOMAIN),
                        StreamFrameModality.AUDIO));
                throw new AssertionError("AUDIO-tagged frame with VIDEO PTS must reject before provider dispatch");
            } catch (IllegalArgumentException expected) {
                // The internal modality/PTS contract fails before frame reservation and provider effect.
            }
            require(fixture.provider().modalities().equals(
                            List.of(StreamFrameModality.AUDIO, StreamFrameModality.VIDEO)),
                    "stale, gap, and wrong-modality/PTS submissions must have no provider effects");
            var afterRejections = runtime.stream(tenantId, MULTIMODAL_PRINCIPAL_ID, sessionId).orElseThrow();
            require(afterRejections.lastSequence() == 1
                            && afterRejections.sourceCursor() == INITIAL_SOURCE_CURSOR + 1
                            && afterRejections.lastFrameModality() == StreamFrameModality.VIDEO
                            && sourcePresentationTimeMatches(
                                    afterRejections.sourcePresentationTime(), INITIAL_VIDEO_PTS),
                    "rejected multimodal frames must preserve the exact prior shared ACK/source/PTS state");

            Properties properties = new Properties();
            properties.setProperty("tenantId", tenantId);
            properties.setProperty("principalId", MULTIMODAL_PRINCIPAL_ID);
            properties.setProperty("streamId", sessionId);
            properties.setProperty("sourceRef", MULTIMODAL_SOURCE_REF);
            properties.setProperty("purposeRef", MULTIMODAL_PURPOSE);
            properties.setProperty("connectionToken", token);
            properties.setProperty("lastAcknowledgedSequence", Long.toString(afterRejections.lastSequence()));
            properties.setProperty("sourceCursor", Long.toString(afterRejections.sourceCursor()));
            properties.setProperty("lastFrameModality", afterRejections.lastFrameModality().name());
            try (var output = Files.newOutputStream(bindingFile)) {
                properties.store(output, "synthetic caller-held token and shared multimodal ACK for restart test");
            }
            write(marker, "MULTIMODAL_AUDIO_VIDEO_SHARED_ACK_SOURCE_CURSOR_AND_MODALITY_VERIFIED");
            while (true) Thread.sleep(60_000);
        } finally {
            runtime.close();
        }
    }

    private static void recoverMultimodal(Path bindingFile, Path marker, String tenantId) throws Exception {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(bindingFile)) {
            properties.load(input);
        }
        String principalId = properties.getProperty("principalId");
        String sessionId = properties.getProperty("streamId");
        String token = properties.getProperty("connectionToken");
        Path root = marker.getParent().resolve("media-multimodal-runtime-root");
        MultimodalRuntimeFixture fixture = newMultimodalRuntime(root);
        MediaRuntime runtime = fixture.runtime();
        try {
            var persisted = runtime.stream(tenantId, principalId, sessionId).orElseThrow();
            require(persisted.streamKind() == StreamKind.MULTIMODAL
                            && MULTIMODAL_SOURCE_REF.equals(persisted.sourceRef())
                            && persisted.lastSequence() == 1
                            && SOURCE_VERSION.equals(persisted.sourceVersion())
                            && persisted.sourceCursor() == INITIAL_SOURCE_CURSOR + 1
                            && persisted.lastFrameModality() == StreamFrameModality.VIDEO
                            && MULTIMODAL_CLOCK_DOMAIN.equals(persisted.clockDomainRef())
                            && sourcePresentationTimeMatches(persisted.sourcePresentationTime(), INITIAL_VIDEO_PTS),
                    "PostgreSQL restart must recover the same multimodal session and VIDEO ACK checkpoint");
            require(runtime.streamWorkspaceId(tenantId, principalId, sessionId)
                            .orElseThrow().equals(MULTIMODAL_WORKSPACE_ID),
                    "the one shared session workspace attribution must survive runtime/store reconstruction");
            require(properties.getProperty("lastAcknowledgedSequence").equals("1")
                            && properties.getProperty("sourceCursor").equals(Long.toString(INITIAL_SOURCE_CURSOR + 1))
                            && properties.getProperty("sourceRef").equals(MULTIMODAL_SOURCE_REF)
                            && properties.getProperty("lastFrameModality").equals("VIDEO"),
                    "caller-held pre-restart values must match the durable shared cursor");

            runtime.connectStream(tenantId, principalId, sessionId, token);
            CanonicalStreamFramePort audioPort = runtime.audioStreamFramePort(
                    tenantId, principalId, sessionId, token);
            CanonicalVideoStreamFramePort videoPort = runtime.videoStreamFramePort(
                    tenantId, principalId, sessionId, token);
            var audioBinding = audioPort.currentBinding(tenantId, sessionId, principalId).orElseThrow();
            var videoBinding = videoPort.currentBinding(tenantId, sessionId, principalId).orElseThrow();
            require(audioBinding.streamId().equals(sessionId)
                            && videoBinding.streamId().equals(sessionId)
                            && audioBinding.lastAcknowledgedSequence() == 1
                            && videoBinding.lastAcknowledgedSequence() == 1
                            && audioBinding.sourceCursor() == INITIAL_SOURCE_CURSOR + 1
                            && videoBinding.sourceCursor() == INITIAL_SOURCE_CURSOR + 1
                            && MULTIMODAL_SOURCE_REF.equals(
                                    runtime.stream(tenantId, principalId, sessionId).orElseThrow().sourceRef())
                            && MULTIMODAL_CLOCK_DOMAIN.equals(audioBinding.clockDomainRef())
                            && MULTIMODAL_CLOCK_DOMAIN.equals(videoBinding.clockDomainRef()),
                    "both recovered adapters must bind the same session-global ACK and source cursor");
            require(sourcePresentationTimeMatches(
                            runtime.stream(tenantId, principalId, sessionId).orElseThrow().sourcePresentationTime(),
                            INITIAL_VIDEO_PTS),
                    "the exact last VIDEO PTS must survive the process restart and reconnect");

            require(audioPort.offer(audioBinding, frame(1, INITIAL_SOURCE_CURSOR + 2)).disposition()
                            == CanonicalStreamFramePort.Disposition.NOT_ADMITTED,
                    "the shared durable ACK must reject duplicate sequence one after restart");
            require(videoPort.offer(videoBinding,
                            videoFrame(2, INITIAL_SOURCE_CURSOR + 3, NEXT_VIDEO_PTS)).disposition()
                            == CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED,
                    "the shared source cursor must reject a gap after restart");
            require(fixture.provider().modalities().isEmpty(),
                    "duplicate and gap attempts must have no post-restart provider effects");

            require(audioPort.offer(audioBinding, frame(2, INITIAL_SOURCE_CURSOR + 2))
                            .equals(CanonicalStreamFramePort.Result.acknowledged(2)),
                    "the next AUDIO frame must continue the shared sequence after restart");
            var afterAudio = runtime.stream(tenantId, principalId, sessionId).orElseThrow();
            require(afterAudio.lastSequence() == 2
                            && afterAudio.sourceCursor() == INITIAL_SOURCE_CURSOR + 2
                            && afterAudio.lastFrameModality() == StreamFrameModality.AUDIO
                            && MULTIMODAL_SOURCE_REF.equals(afterAudio.sourceRef())
                            && MULTIMODAL_CLOCK_DOMAIN.equals(afterAudio.clockDomainRef())
                            && afterAudio.sourcePresentationTime() == null,
                    "AUDIO ACK after restart must advance the shared cursor and clear last VIDEO PTS");
            require(fixture.provider().modalities().equals(List.of(StreamFrameModality.AUDIO)),
                    "post-restart provider must receive the explicit AUDIO tag");

            var nextVideoBinding = videoPort.currentBinding(tenantId, sessionId, principalId).orElseThrow();
            require(videoPort.offer(nextVideoBinding,
                            videoFrame(3, INITIAL_SOURCE_CURSOR + 3, NEXT_VIDEO_PTS)).equals(
                            CanonicalVideoStreamFramePort.Result.acknowledged(3)),
                    "the next VIDEO frame must continue the same shared sequence and source cursor");
            var afterVideo = runtime.stream(tenantId, principalId, sessionId).orElseThrow();
            require(afterVideo.sessionId().equals(sessionId)
                            && afterVideo.lastSequence() == 3
                            && afterVideo.sourceCursor() == INITIAL_SOURCE_CURSOR + 3
                            && afterVideo.lastFrameModality() == StreamFrameModality.VIDEO
                            && MULTIMODAL_SOURCE_REF.equals(afterVideo.sourceRef())
                            && MULTIMODAL_CLOCK_DOMAIN.equals(afterVideo.clockDomainRef())
                            && sourcePresentationTimeMatches(afterVideo.sourcePresentationTime(), NEXT_VIDEO_PTS),
                    "recovered VIDEO ACK must persist on the original shared session and restore its PTS");
            require(fixture.provider().modalities().equals(
                            List.of(StreamFrameModality.AUDIO, StreamFrameModality.VIDEO)),
                    "provider modality tags must remain explicit after recovery");
            write(marker, "MULTIMODAL_SHARED_SESSION_RECOVERED_AND_INTERLEAVED_ACK_ADVANCED");
        } finally {
            runtime.close();
        }
    }

    private static void requireReconnectRejected(
            MediaRuntime runtime,
            String tenantId,
            String principalId,
            String streamId,
            String token,
            String description) {
        try {
            runtime.connectStream(tenantId, principalId, streamId, token);
            throw new AssertionError(description + " must not reconnect the persisted stream");
        } catch (IllegalArgumentException expected) {
            // Owner-scoped lookup intentionally hides persisted sessions from foreign callers.
        }
    }

    private static RuntimeFixture newRuntime(Path root, StreamKind kind) {
        boolean video = kind == StreamKind.VIDEO;
        CountingLocalStreamingProvider provider = new CountingLocalStreamingProvider(
                video ? VIDEO_PROVIDER_ID : PROVIDER_ID, kind);
        MediaRuntime runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(5), 1, "", "", false, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new PostgresqlMediaStreamSessionStore(),
                null,
                List.of(),
                List.of(provider));
        return new RuntimeFixture(runtime, provider);
    }

    private static MultimodalRuntimeFixture newMultimodalRuntime(Path root) {
        RecordingMultimodalStreamingProvider provider = new RecordingMultimodalStreamingProvider();
        MediaRuntime runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "test", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(5), 1, "", "", false, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(),
                new PostgresqlMediaStreamSessionStore(),
                null,
                List.of(),
                List.of(provider));
        return new MultimodalRuntimeFixture(runtime, provider);
    }

    private static MediaGovernanceContext governance() {
        return new MediaGovernanceContext("synthetic-local-consent", PURPOSE, "local", Set.of("local"),
                false, false);
    }

    private static MediaGovernanceContext videoGovernance() {
        return new MediaGovernanceContext("synthetic-local-consent", VIDEO_PURPOSE, "local", Set.of("local"),
                false, false);
    }

    private static MediaGovernanceContext multimodalGovernance() {
        return new MediaGovernanceContext("synthetic-local-consent", MULTIMODAL_PURPOSE,
                "local", Set.of("local"), false, false);
    }

    private static AudioStreamSession.DecodedFrame frame(int sequence, long sourceCursor) {
        return new AudioStreamSession.DecodedFrame(
                sequence, sequence * 20L, new byte[] {1, 2, 3}, SOURCE_VERSION, sourceCursor);
    }

    private static VideoStreamSession.DecodedFrame videoFrame(int sequence) {
        return new VideoStreamSession.DecodedFrame(sequence, sequence == 0, sequence * 33L, new byte[] {4, 5, 6});
    }

    private static VideoStreamSession.DecodedFrame videoFrame(
            int sequence, long sourceCursor, VideoFrameTimebase.SourceTimestamp presentationPts) {
        return new VideoStreamSession.DecodedFrame(sequence, sequence == 0, sequence * 33L,
                new byte[] {4, 5, 6}, SOURCE_VERSION, sourceCursor, presentationPts);
    }

    private static VideoStreamSession.DecodedFrame videoFrame(int sequence, long sourceCursor) {
        return videoFrame(sequence, sourceCursor, null);
    }

    private static boolean sourcePresentationTimeMatches(
            SourcePresentationTime actual, VideoFrameTimebase.SourceTimestamp expected) {
        if (actual == null || expected == null) return actual == null && expected == null;
        if (expected.status() == VideoFrameTimebase.Status.KNOWN) {
            return actual.status() == SourcePresentationTimeStatus.KNOWN
                    && java.util.Objects.equals(actual.ticks(), expected.ticks())
                    && java.util.Objects.equals(actual.timebaseNumerator(), expected.timebaseNumerator())
                    && java.util.Objects.equals(actual.timebaseDenominator(), expected.timebaseDenominator())
                    && java.util.Objects.equals(actual.clockId(), expected.clockId())
                    && actual.unknownReason() == null;
        }
        return actual.status() == SourcePresentationTimeStatus.UNKNOWN
                && actual.ticks() == null
                && actual.timebaseNumerator() == null
                && actual.timebaseDenominator() == null
                && actual.clockId() == null
                && java.util.Objects.equals(actual.unknownReason(), expected.unknownReason());
    }

    private static void write(Path marker, String value) throws Exception {
        Files.writeString(marker, value, StandardCharsets.UTF_8);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class CountingLocalStreamingProvider implements MediaStreamingProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private final String providerId;
        private final StreamKind kind;

        CountingLocalStreamingProvider(String providerId, StreamKind kind) {
            this.providerId = providerId;
            this.kind = kind;
        }

        @Override public String providerId() { return providerId; }
        @Override public Set<StreamKind> capabilities() { return Set.of(kind); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new StreamAck(frame.sequence(), frame.payload().length, false));
        }

        int calls() { return calls.get(); }
    }

    private static final class RecordingMultimodalStreamingProvider implements MediaStreamingProvider {
        private final List<StreamFrameModality> modalities = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override public String providerId() { return MULTIMODAL_PROVIDER_ID; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.MULTIMODAL); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override
        public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            modalities.add(frame.modality());
            return CompletableFuture.completedFuture(
                    new StreamAck(frame.sequence(), frame.payload().length, false));
        }

        List<StreamFrameModality> modalities() { return List.copyOf(modalities); }
    }
}
