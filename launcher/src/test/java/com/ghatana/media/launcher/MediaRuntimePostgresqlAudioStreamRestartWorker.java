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
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSessionRequest;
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
    private static final String AUDIO_WORKSPACE_ID = "workspace-audio-restart";
    private static final String VIDEO_WORKSPACE_ID = "workspace-video-restart";
    private static final String PURPOSE = "media.stream.audio.capture";
    private static final String VIDEO_PURPOSE = "media.stream.video.capture";
    private static final String SOURCE_VERSION = "source@v1";
    private static final long INITIAL_SOURCE_CURSOR = 900L;
    private static final VideoFrameTimebase.SourceTimestamp INITIAL_VIDEO_PTS =
            VideoFrameTimebase.SourceTimestamp.known(-9_007_199_254_740_993L, 1001, 30000, "camera.clock.v1");
    private static final VideoFrameTimebase.SourceTimestamp NEXT_VIDEO_PTS =
            VideoFrameTimebase.SourceTimestamp.known(Long.MIN_VALUE + 17, 1, 90_000, "camera.clock.v1");
    private static final VideoFrameTimebase.SourceTimestamp UNKNOWN_VIDEO_PTS =
            VideoFrameTimebase.SourceTimestamp.unknown("source omitted presentation time");

    private record RuntimeFixture(MediaRuntime runtime, CountingLocalStreamingProvider provider) { }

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

    private static MediaGovernanceContext governance() {
        return new MediaGovernanceContext("synthetic-local-consent", PURPOSE, "local", Set.of("local"),
                false, false);
    }

    private static MediaGovernanceContext videoGovernance() {
        return new MediaGovernanceContext("synthetic-local-consent", VIDEO_PURPOSE, "local", Set.of("local"),
                false, false);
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
}
