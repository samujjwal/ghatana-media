package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.media.provider.aws.PostgresqlMediaStreamSessionStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.video.streaming.VideoStreamSession;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Child JVM for generated WAV/JPEG fixtures only. No operational grants, devices or accounts. */
public final class MediaCaptureRestartWorker {
    private static final String TENANT = "capture-test";
    private static final String CLOCK = "fixture.clock.v1";
    private static final String VERSION = "fixture-v1";
    private static final String SOURCE = "capture://test-device/session@v1";
    private static final String PURPOSE = "media.stream.fixture.capture";

    private record Binding(Scope scope, String token) { }

    public static void main(String[] args) throws Exception {
        boolean seed = "seed".equals(args[0]);
        Path root = Path.of(args[1]);
        var sources = new ConcurrentHashMap<Scope, CaptureGrpcProvider.Source>();
        var writer = new Writer(root);
        var config = new MediaRuntimeConfig(true, "test", 8093, 8192, 4096, 8192,
                Duration.ofSeconds(30), 1, "", "", false, false, root);
        try (var runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(), new PostgresqlMediaStreamSessionStore(), null,
                List.of(), List.of(writer));
             var input = Files.newInputStream(root.resolve("client.pem"))) {
            var clientCertificate = CertificateFactory.getInstance("X.509").generateCertificate(input);
            var server = CaptureGrpcProvider.start(0, root.resolve("client.pem"), root.resolve("server.pem"),
                    root.resolve("server.key"), runtime, (peer, scope) -> {
                        var source = sources.get(scope);
                        if (!clientCertificate.equals(peer) || source == null) {
                            return new CaptureGrpcProvider.Access(Decision.Status.DENIED, null);
                        }
                        if (writer.revoked.contains(scope.getSession())) {
                            return new CaptureGrpcProvider.Access(Decision.Status.REVOKED, null);
                        }
                        return new CaptureGrpcProvider.Access(Decision.Status.AUTHORIZED, source);
                    });
            try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                int index = 0;
                for (int clients : List.of(1, 16, 64)) {
                    var barrier = new CyclicBarrier(clients);
                    var tasks = new ArrayList<Future<?>>();
                    for (int n = 0; n < clients; n++) {
                        int id = index++;
                        Binding binding = binding(runtime, root, id, seed);
                        var scope = binding.scope();
                        sources.put(scope, source(root, scope, id, seed));
                        tasks.add(callers.submit(() -> {
                            try (var client = client(root, server.getPort())) {
                                barrier.await(45, TimeUnit.SECONDS);
                                capture(runtime, client, binding, seed);
                            }
                            return null;
                        }));
                    }
                    for (var task : tasks) task.get(90, TimeUnit.SECONDS);
                }
                var aborted = binding(runtime, root, -2, seed);
                String abortedId = aborted.scope().getSession();
                if (seed) {
                    sources.put(aborted.scope(), source(root, aborted.scope(), -2, true));
                    try (var client = client(root, server.getPort())) {
                        runtime.connectStream(TENANT, abortedId, aborted.token());
                        var pending = callers.submit(() -> client.captureAudio(runtime, TENANT, "aborted",
                                abortedId, aborted.token(), VERSION));
                        assertThat(writer.abortEntered.await(15, TimeUnit.SECONDS)).isTrue();
                        runtime.closeStream(TENANT, "aborted", abortedId, aborted.token());
                        assertThat(writer.abortPending.isCancelled()).isTrue();
                        assertThat(writer.abortPending.complete(new StreamAck(8, 0, false))).isFalse();
                        assertThat(pending.get(15, TimeUnit.SECONDS).disposition())
                                .isEqualTo(GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN);
                    }
                }
                assertThat(root.resolve(abortedId + ".closed")).exists();
                assertThatThrownBy(() -> runtime.connectStream(TENANT, abortedId, aborted.token()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("FAILED");
                var terminal = runtime.closeStream(TENANT, "aborted", abortedId, aborted.token());
                assertThat(terminal.state()).isEqualTo(StreamState.FAILED);
                assertThat(terminal.finality()).isEqualTo(StreamFinality.UNKNOWN);
                assertThat(terminal.inFlightSequence()).isEqualTo(8);
                if (seed) {
                    var revoked = binding(runtime, root, -1, true);
                    Scope scope = revoked.scope();
                    sources.put(scope, source(root, scope, -1, true));
                    try (var client = client(root, server.getPort())) {
                        runtime.connectStream(TENANT, scope.getSession(), revoked.token());
                        var result = client.captureAudio(runtime, TENANT, "revoked", scope.getSession(),
                                revoked.token(), VERSION);
                        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN);
                    }
                    // The parent only knows the session and token written before the first dispatch.
                    Files.createFile(root.resolve("committed"));
                    Thread.sleep(TimeUnit.MINUTES.toMillis(4));
                }
            } finally {
                server.shutdownNow();
            }
        }
    }

    private static CaptureGrpcClient client(Path root, int port) throws Exception {
        return CaptureGrpcClient.connect("127.0.0.1", port, root.resolve("server.pem"), root.resolve("client.pem"),
                root.resolve("client.key"), Duration.ofSeconds(30));
    }

    private static Binding binding(MediaRuntime runtime, Path root, int id, boolean seed) throws Exception {
        String owner = switch (id) {
            case -2 -> "aborted";
            case -1 -> "revoked";
            default -> "owner-" + id;
        };
        StreamKind kind = id % 2 == 1 ? StreamKind.VIDEO : StreamKind.AUDIO;
        Path file = root.resolve(owner + ".binding");
        if (seed) {
            var request = new StreamSessionRequest(TENANT, owner, "capture-" + owner, kind, "capture-fixture",
                    4096, Duration.ofMinutes(10), Map.of(), new MediaGovernanceContext("test-only", PURPOSE,
                    "local", Set.of("local"), false, false), CLOCK);
            var opened = runtime.openCanonicalStreamSession(new CanonicalStreamSessionOpenRequest(request, SOURCE, 8),
                    new AuthenticatedPrincipal(TENANT, owner, Instant.now()), "workspace-" + owner);
            Files.write(file, List.of(opened.session().sessionId(), opened.connectionToken()), StandardOpenOption.CREATE_NEW);
        }
        var held = Files.readAllLines(file);
        var scope = Scope.newBuilder().setTenant(TENANT).setPrincipal(owner).setSession(held.getFirst())
                .setWorkspace("workspace-" + owner).setKind(Scope.Kind.valueOf(kind.name()))
                .setClockEpoch(CLOCK).setPurpose(PURPOSE).setSequenceStart(8).setSource(SOURCE).setVersion(VERSION).build();
        return new Binding(scope, held.getLast());
    }

    private static void capture(MediaRuntime runtime, CaptureGrpcClient client, Binding binding, boolean seed) {
        Scope s = binding.scope();
        String id = s.getSession();
        String owner = s.getPrincipal();
        var connected = runtime.connectStream(TENANT, id, binding.token());
        assertThat(connected.lastSequence()).isEqualTo(seed ? 7 : 8);
        String disposition;
        if (s.getKind() == Scope.Kind.AUDIO) {
            var request = new GrpcAudioSourceCapture.Request(TENANT, id, owner, PURPOSE, VERSION, SOURCE, 8, CLOCK);
            var reader = client.audio(s.getWorkspace());
            // A future sequence and a replay of the pre-crash start are both outside the exact next position.
            assertThat(reader.readback(request, -1, seed ? 9 : 8).authorization())
                    .isEqualTo(GrpcAudioSourceCapture.Authorization.DENIED);
            disposition = client.captureAudio(runtime, TENANT, owner, id, binding.token(), VERSION).disposition().name();
        } else {
            disposition = client.captureVideo(runtime, TENANT, owner, id, binding.token(), VERSION).disposition().name();
        }
        assertThat(disposition).isEqualTo(seed ? "BACKPRESSURED" : "EOS");
        if (!seed && "owner-0".equals(owner)) {
            assertThatThrownBy(() -> runtime.connectStream(TENANT, id, binding.token()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("DRAINING");
        }
    }

    private static CaptureGrpcProvider.Source source(Path root, Scope scope, int id, boolean seed) throws Exception {
        Path file = root.resolve(scope.getPrincipal() + ".frames");
        var bytes = new ByteArrayOutputStream();
        var frames = new ArrayList<CaptureGrpcProvider.Segment>();
        for (int frame = 0; frame < 2; frame++) {
            var payload = new ByteArrayOutputStream();
            VideoTiming timing = null;
            if (scope.getKind() == Scope.Kind.VIDEO) {
                var image = new BufferedImage(16, 8, BufferedImage.TYPE_INT_RGB);
                image.setRGB(0, 0, 0xffffff - id * 65536 - frame * 32768);
                assertThat(ImageIO.write(image, "jpeg", payload)).isTrue();
                timing = VideoTiming.newBuilder().setTicks((frame + 1) * 3003L).setNumerator(1)
                        .setDenominator(90000).setKeyFrame(true).build();
            } else {
                byte[] samples = {(byte) id, (byte) frame, 42, 0};
                try (var pcm = new AudioInputStream(new ByteArrayInputStream(samples),
                        new AudioFormat(16000, 16, 1, true, false), 2)) {
                    AudioSystem.write(pcm, AudioFileFormat.Type.WAVE, payload);
                }
            }
            frames.add(new CaptureGrpcProvider.Segment(bytes.size(), payload.size(),
                    MediaDevProjectRenderRuntime.sha256Hex(payload.toByteArray()), 100 + frame, timing));
            payload.writeTo(bytes);
        }
        if (seed) Files.write(file, bytes.toByteArray(), StandardOpenOption.CREATE_NEW);
        else assertThat(Files.readAllBytes(file)).isEqualTo(bytes.toByteArray());
        return new CaptureGrpcProvider.Source(scope, 1000L + id, file, frames, true);
    }

    private static final class Writer implements MediaStreamingProvider {
        private final Path root;
        private final Set<String> revoked = ConcurrentHashMap.newKeySet();

        private final CountDownLatch abortEntered = new CountDownLatch(1);
        private final CompletableFuture<StreamAck> abortPending = new CompletableFuture<>();

        Writer(Path root) { this.root = root; }

        @Override public String providerId() { return "capture-fixture"; }
        @Override public Set<StreamKind> capabilities() { return Set.of(StreamKind.AUDIO, StreamKind.VIDEO); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 1; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public String processingRegion() { return "local"; }

        @Override public void closeSession(StreamContext context) {
            if ("aborted".equals(context.session().principalId())) {
                try {
                    Files.createFile(root.resolve(context.session().sessionId() + ".closed"));
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            }
        }

        @Override public CompletableFuture<StreamAck> accept(StreamContext context, StreamFrame frame) {
            try {
                // CREATE_NEW survives the JVM kill and fails any duplicate provider dispatch.
                Files.createFile(root.resolve(frame.sessionId() + "-" + frame.sequence() + ".dispatch"));
                if ("revoked".equals(context.session().principalId())) revoked.add(frame.sessionId());
                if (frame.endOfStream()) {
                    assertThat(frame.sequence()).isEqualTo(10);
                } else if (context.session().streamKind() == StreamKind.VIDEO) {
                    var decoded = new VideoStreamSession().decodeFrame(frame.payload());
                    assertThat(ImageIO.read(new ByteArrayInputStream(decoded.payload())).getWidth()).isEqualTo(16);
                    assertThat(frame.sourcePresentationTime().ticks()).isEqualTo((frame.sequence() - 7) * 3003L);
                } else {
                    try (var audio = AudioSystem.getAudioInputStream(new ByteArrayInputStream(frame.payload()))) {
                        assertThat(audio.getFormat().getSampleRate()).isEqualTo(16000f);
                        assertThat(audio.readAllBytes()[1]).isEqualTo((byte) (frame.sequence() - 8));
                    }
                }
                if ("aborted".equals(context.session().principalId())) {
                    abortEntered.countDown();
                    return abortPending;
                }
                return CompletableFuture.completedFuture(new StreamAck(frame.sequence(), 0, frame.sequence() == 8));
            } catch (Exception failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
    }
}
