package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.capture.v1.BatchRequest;
import com.ghatana.media.capture.v1.CaptureSourceGrpc;
import com.ghatana.media.capture.v1.CapturedFrame;
import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Position;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.video.streaming.GrpcVideoSourceCapture;
import com.ghatana.video.streaming.VideoFrameTimebase;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.video.streaming.VideoStreamSession;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Host-owned, mutually authenticated client for the private capture source. The deployment
 * selects the endpoint and credentials. A Media connection token never crosses this boundary.
 * Every capture resumes from the durable session, never from a transport-side read offset.
 */
public final class CaptureGrpcClient implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(CaptureGrpcClient.class);
    private final ManagedChannel channel;
    private final long timeoutMillis;

    public static CaptureGrpcClient connect(String host, int port, Path trustRoots,
            Path certificateChain, Path privateKey, Duration timeout) throws IOException {
        long millis = checkedTimeout(timeout);
        io.grpc.ChannelCredentials credentials;
        try (var key = openPrivateKey(privateKey);
             var chain = Files.newInputStream(certificateChain)) {
            credentials = TlsChannelCredentials.newBuilder().trustManager(trustRoots.toFile())
                    .keyManager(chain, key).build();
        }
        return new CaptureGrpcClient(Grpc.newChannelBuilderForAddress(host, port, credentials)
                .disableRetry().maxInboundMessageSize(Math.toIntExact(GrpcVideoSourceCapture.MAX_BATCH_BYTES + 16384))
                .build(), millis);
    }

    /** Apply the same private-key boundary to both ends of the capture connection. */
    static InputStream openPrivateKey(Path privateKey) throws IOException {
        if (!Files.isRegularFile(privateKey, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Capture key must be a regular non-symlink file");
        }
        var posix = Files.getFileAttributeView(privateKey, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            var permissions = posix.readAttributes().permissions();
            if (!permissions.contains(PosixFilePermission.OWNER_READ)
                    || !Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE).containsAll(permissions)) {
                throw new IllegalArgumentException("Capture key must be private to its owner");
            }
        }
        return Files.newInputStream(privateKey, LinkOption.NOFOLLOW_LINKS);
    }

    private static long checkedTimeout(Duration timeout) {
        if (timeout.toMillis() < 1 || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Capture RPC deadline must be 1ms to 30s");
        }
        return timeout.toMillis();
    }

    CaptureGrpcClient(ManagedChannel channel, long timeoutMillis) {
        this.channel = Objects.requireNonNull(channel);
        this.timeoutMillis = checkedTimeout(Duration.ofMillis(timeoutMillis));
    }

    @Override public void close() { channel.shutdownNow(); }

    private CaptureSourceGrpc.CaptureSourceBlockingStub stub() {
        return CaptureSourceGrpc.newBlockingStub(channel).withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    /** Read-only proof of an already committed data frame. No source payload is requested. */
    Decision inspectCommitted(Scope scope, long sequence) {
        Position requested = position(scope, -1, sequence);
        Decision decision = stub().withMaxInboundMessageSize(16384).inspectCommitted(requested);
        if (decision.getStatus() == Decision.Status.AUTHORIZED) {
            Position observed = decision.getAuthorizedPosition();
            require(observed.hasCursor() && observed.getCursor() >= 0 && observed.getCursor() < Long.MAX_VALUE
                    && requested.toBuilder().setCursor(observed.getCursor()).build().equals(observed)
                    && decision.hasEndOfStream() && !decision.getEndOfStream()
                    && decision.hasFrameFingerprint() && decision.getFrameFingerprint().matches("[a-f0-9]{64}"));
        } else {
            require(!decision.hasAuthorizedPosition() && !decision.hasFrameFingerprint() && !decision.hasEndOfStream());
        }
        return decision;
    }

    /** Checks current source authority for terminal metadata, without requesting a frame. */
    Decision inspectTerminal(Scope scope, long sequence) {
        Position requested = position(scope, -1, sequence);
        Decision decision = stub().withMaxInboundMessageSize(16384).inspectTerminal(requested);
        require(!decision.hasFrameFingerprint() && !decision.hasEndOfStream());
        if (decision.getStatus() == Decision.Status.AUTHORIZED) {
            require(decision.hasAuthorizedPosition() && requested.equals(decision.getAuthorizedPosition()));
        } else {
            require(!decision.hasAuthorizedPosition() && decision.getStatus() != Decision.Status.UNRECOGNIZED);
        }
        return decision;
    }

    public GrpcAudioSourceCapture.Result captureAudio(MediaRuntime runtime, String tenant, String principal,
            String session, String token, String sourceVersion) {
        String workspace = runtime.streamWorkspaceId(tenant, principal, session).orElseThrow();
        return runtime.captureAudioSource(tenant, principal, session, token, sourceVersion, audio(workspace));
    }

    public GrpcVideoSourceCapture.Result captureVideo(MediaRuntime runtime, String tenant, String principal,
            String session, String token, String sourceVersion) {
        String workspace = runtime.streamWorkspaceId(tenant, principal, session).orElseThrow();
        return runtime.captureVideoSource(tenant, principal, session, token, sourceVersion, video(workspace));
    }

    /**
     * Offer exactly one source-selected AV packet on the shared canonical cursor. The peer owns
     * the packet's modality and clock; neither is selected by the caller. EOS is a separate offer.
     */
    MediaGrpcCapture.BatchView captureMixed(MediaRuntime runtime, StreamSession session, String token,
            String workspace, String source, String version, String clock, long sequence) {
        if (!runtime.streamConnectionTokenMatches(session.tenantId(), session.sessionId(), token)) {
            throw new SecurityException("Invalid stream token");
        }
        if (!runtime.stream(session.tenantId(), session.principalId(), session.sessionId()).filter(session::equals).isPresent()
                || session.inFlightSequence() != null || session.lastSequence() + 1 != sequence
                || session.leaseExpiresAt() == null || !session.leaseExpiresAt().isAfter(runtime.currentTime())
                || session.state() != StreamState.CONNECTED && session.state() != StreamState.DEGRADED
                || !source.equals(session.sourceRef()) || !clock.equals(session.clockDomainRef())
                || session.sourceVersion() != null && !version.equals(session.sourceVersion())) {
            return new MediaGrpcCapture.BatchView("UNKNOWN", 0, "-1");
        }
        Scope scope = Scope.newBuilder().setKind(Scope.Kind.MULTIMODAL).setWorkspace(workspace)
                .setTenant(session.tenantId()).setPrincipal(session.principalId()).setSession(session.sessionId())
                .setPurpose(String.valueOf(session.metadata().get("governance.purpose")))
                .setSource(source).setVersion(version).setClockEpoch(clock)
                .setSequenceStart(session.sequenceStart()).build();
        long cursor = session.sourceCursor() == null ? -1 : Math.addExact(session.sourceCursor(), 1);
        Decision admitted;
        Position position;
        StreamFrame frame;
        try {
            admitted = authorize(position(scope, cursor, sequence));
            if (admitted.getStatus() != Decision.Status.AUTHORIZED) {
                return new MediaGrpcCapture.BatchView(admitted.getStatus().name(), 0, "-1");
            }
            require(admitted.hasEndOfStream());
            position = admitted.getAuthorizedPosition();
            if (admitted.getEndOfStream()) {
                require(!admitted.hasFrameFingerprint());
                StreamFrameModality modality = session.lastFrameModality();
                require(modality != null);
                frame = new StreamFrame(session.tenantId(), session.sessionId(), token, sequence, new byte[0],
                        true, runtime.currentTime(), null, null, null, modality);
            } else {
                require(admitted.hasFrameFingerprint());
                var frames = new ArrayList<CapturedFrame>();
                read(position, 1, GrpcVideoSourceCapture.MAX_BATCH_BYTES, Function.identity(), frames);
                require(frames.size() == 1);
                var packet = frames.getFirst();
                var timing = packet.hasVideo() ? packet.getVideo() : null;
                SourcePresentationTime pts = timing == null ? null : SourcePresentationTime.known(timing.getTicks(),
                        timing.getNumerator(), timing.getDenominator(), clock);
                require(timing == null || timing.hasTicks() && timing.hasKeyFrame()
                        && timing.getNumerator() > 0 && timing.getDenominator() > 0);
                byte[] payload = packet.getPayload().toByteArray();
                require(payload.length > 0 && admitted.getFrameFingerprint().equals(CaptureGrpcProvider.fingerprint(
                        MediaDevProjectRenderRuntime.sha256Hex(payload), packet.getTransportMillis(),
                        timing == null ? null : timing.getKeyFrame(), pts)));
                boolean video = timing != null;
                if (video) payload = new VideoStreamSession().encodeFrame(Math.toIntExact(sequence),
                        timing.getKeyFrame(), packet.getTransportMillis(), payload);
                frame = new StreamFrame(session.tenantId(), session.sessionId(), token, sequence, payload, false,
                        runtime.currentTime(), version, position.getCursor(), pts,
                        video ? StreamFrameModality.VIDEO : StreamFrameModality.AUDIO);
            }
        } catch (RuntimeException unavailable) {
            return new MediaGrpcCapture.BatchView("UNKNOWN", 0, "-1");
        }
        try {
            var ack = runtime.acceptFrameForBinding(frame, session.reconnectCount(), session.version(),
                    session.lastSequence(), session.leaseExpiresAt(),
                    () -> admitted.equals(authorize(position)),
                    frame.endOfStream() ? null : admitted.getFrameFingerprint());
            var persisted = runtime.stream(session.tenantId(), session.principalId(), session.sessionId()).orElse(null);
            if (persisted == null || ack.acceptedSequence() != sequence || persisted.lastSequence() != sequence
                    || persisted.version() != session.version() + 2 || persisted.inFlightSequence() != null
                    || persisted.lastFrameModality() != frame.modality()
                    || !Objects.equals(persisted.sourceVersion(), frame.endOfStream() ? session.sourceVersion() : version)
                    || !Objects.equals(persisted.sourceCursor(), frame.endOfStream() ? session.sourceCursor() : position.getCursor())) {
                return new MediaGrpcCapture.BatchView("OUTCOME_UNKNOWN", 0, "-1");
            }
            return new MediaGrpcCapture.BatchView(frame.endOfStream() ? "EOS" : ack.backpressured() ? "BACKPRESSURED" : "ACCEPTED",
                    frame.endOfStream() ? 0 : 1, frame.endOfStream() ? "-1" : Long.toString(position.getCursor()));
        } catch (RuntimeException uncertain) {
            return new MediaGrpcCapture.BatchView("OUTCOME_UNKNOWN", 0, "-1");
        }
    }

    GrpcAudioSourceCapture.AuthenticatedGrpcSource audio(String workspace) {
        return audio(workspace, null);
    }

    GrpcAudioSourceCapture.AuthenticatedGrpcSource audio(String workspace, Long expectedSequence) {
        return audio(workspace, expectedSequence, GrpcAudioSourceCapture.MAX_BATCH_FRAMES);
    }

    GrpcAudioSourceCapture.AuthenticatedGrpcSource audio(String workspace, Long expectedSequence, int batchFrames) {
        if (batchFrames < 1 || batchFrames > GrpcAudioSourceCapture.MAX_BATCH_FRAMES) {
            throw new IllegalArgumentException("Invalid capture audio batch frame limit");
        }
        return new GrpcAudioSourceCapture.AuthenticatedGrpcSource() {
            private final Proofs proofs = new Proofs();
            private Scope scope(GrpcAudioSourceCapture.Request r) {
                return Scope.newBuilder().setKind(Scope.Kind.AUDIO).setWorkspace(workspace)
                        .setTenant(r.tenantId()).setPrincipal(r.principalId()).setSession(r.streamId())
                        .setPurpose(r.purposeRef()).setSource(r.sourceRef()).setVersion(r.sourceVersion())
                        .setSequenceStart(r.sequenceStart()).setClockEpoch(r.clockDomainRef()).build();
            }

            @Override public GrpcAudioSourceCapture.Readback readback(
                    GrpcAudioSourceCapture.Request r, long cursor, long sequence) {
                var position = position(scope(r), cursor, sequence);
                var decision = authorize(position);
                proofs.verify(position, decision);
                var status = GrpcAudioSourceCapture.Authorization.valueOf(decision.getStatus().name());
                if (status != GrpcAudioSourceCapture.Authorization.AUTHORIZED) {
                    return new GrpcAudioSourceCapture.Readback(status, null, Math.max(cursor, 0), sequence);
                }
                return new GrpcAudioSourceCapture.Readback(status, r.sourceVersion(),
                        decision.getAuthorizedPosition().getCursor(), sequence,
                        r.streamId(), r.sourceRef(), r.sequenceStart(), r.clockDomainRef());
            }

            @Override public GrpcAudioSourceCapture.Batch readBatch(GrpcAudioSourceCapture.Request r,
                    GrpcAudioSourceCapture.Readback admitted, int maxFrames, long maxBytes) {
                require(admitted.authorization() == GrpcAudioSourceCapture.Authorization.AUTHORIZED);
                // The canonical cursor may have advanced since the HTTP precondition was read.
                require(expectedSequence == null || admitted.mediaSequence() == expectedSequence);
                var start = position(scope(r), admitted.sourceCursor(), admitted.mediaSequence());
                var frames = new ArrayList<GrpcAudioSourceCapture.SourceFrame>();
                proofs.begin();
                boolean eos = read(start, Math.min(maxFrames, batchFrames), maxBytes, f -> {
                    require(!f.hasVideo());
                    proofs.frame(f);
                    var p = f.getPosition();
                    return new GrpcAudioSourceCapture.SourceFrame(r.sourceVersion(), p.getCursor(),
                            Math.toIntExact(p.getSequence()), f.getTransportMillis(), f.getPayload().toByteArray(),
                            r.streamId(), r.sourceRef(), r.sequenceStart(), r.clockDomainRef());
                }, frames);
                proofs.finish(start, frames.size(), eos);
                return new GrpcAudioSourceCapture.Batch(frames, eos);
            }
        };
    }

    GrpcVideoSourceCapture.AuthenticatedGrpcSource video(String workspace) {
        return video(workspace, null);
    }

    GrpcVideoSourceCapture.AuthenticatedGrpcSource video(String workspace, Long expectedSequence) {
        return video(workspace, expectedSequence, GrpcVideoSourceCapture.MAX_BATCH_FRAMES);
    }

    GrpcVideoSourceCapture.AuthenticatedGrpcSource video(String workspace, Long expectedSequence, int batchFrames) {
        if (batchFrames < 1 || batchFrames > GrpcVideoSourceCapture.MAX_BATCH_FRAMES) {
            throw new IllegalArgumentException("Invalid capture video batch frame limit");
        }
        return new GrpcVideoSourceCapture.AuthenticatedGrpcSource() {
            private final Proofs proofs = new Proofs();
            private Scope scope(GrpcVideoSourceCapture.Request r) {
                return Scope.newBuilder().setKind(Scope.Kind.VIDEO).setWorkspace(workspace)
                        .setTenant(r.tenantId()).setPrincipal(r.principalId()).setSession(r.streamId())
                        .setPurpose(r.purposeRef()).setSource(r.sourceRef()).setVersion(r.sourceVersion())
                        .setSequenceStart(r.sequenceStart()).setClockEpoch(r.clockDomainRef()).build();
            }

            @Override public GrpcVideoSourceCapture.Readback readback(
                    GrpcVideoSourceCapture.Request r, long cursor, long sequence) {
                var position = position(scope(r), cursor, sequence);
                var decision = authorize(position);
                proofs.verify(position, decision);
                var status = GrpcVideoSourceCapture.Authorization.valueOf(decision.getStatus().name());
                return status == GrpcVideoSourceCapture.Authorization.AUTHORIZED
                        ? new GrpcVideoSourceCapture.Readback(status, r.sourceVersion(),
                                decision.getAuthorizedPosition().getCursor(), sequence,
                                r.sourceRef() == null ? null : r.streamId(), r.sourceRef(),
                                r.sequenceStart(), r.clockDomainRef())
                        : new GrpcVideoSourceCapture.Readback(status, null, Math.max(cursor, 0), sequence);
            }

            @Override public GrpcVideoSourceCapture.Batch readBatch(GrpcVideoSourceCapture.Request r,
                    GrpcVideoSourceCapture.Readback admitted, int maxFrames, long maxBytes) {
                require(admitted.authorization() == GrpcVideoSourceCapture.Authorization.AUTHORIZED);
                // The canonical cursor may have advanced since the HTTP precondition was read.
                require(expectedSequence == null || admitted.mediaSequence() == expectedSequence);
                var start = position(scope(r), admitted.sourceCursor(), admitted.mediaSequence());
                var frames = new ArrayList<GrpcVideoSourceCapture.SourceFrame>();
                proofs.begin();
                boolean eos = read(start, Math.min(maxFrames, batchFrames), maxBytes, f -> {
                    proofs.frame(f);
                    var p = f.getPosition();
                    var v = f.getVideo();
                    require(v.hasTicks() && v.hasKeyFrame());
                    var pts = VideoFrameTimebase.SourceTimestamp.known(
                            v.getTicks(), v.getNumerator(), v.getDenominator(), r.clockDomainRef());
                    return new GrpcVideoSourceCapture.SourceFrame(r.sourceVersion(), p.getCursor(),
                            Math.toIntExact(p.getSequence()), v.getKeyFrame(), f.getTransportMillis(),
                            pts, f.getPayload().toByteArray(), r.sourceRef() == null ? null : r.streamId(), r.sourceRef(),
                            r.sequenceStart(), r.clockDomainRef());
                }, frames);
                proofs.finish(start, frames.size(), eos);
                return new GrpcVideoSourceCapture.Batch(frames, eos);
            }
        };
    }

    private static Position position(Scope scope, long cursor, long sequence) {
        var p = Position.newBuilder().setScope(scope).setSequence(sequence);
        if (cursor >= 0) p.setCursor(cursor);
        return p.build();
    }

    /** Bind every offered frame and EOS to the exact source observation returned in the batch. */
    static final class Proofs {
        private record At(long cursor, long sequence) { }
        private record Proof(String fingerprint, boolean end) { }
        private final HashMap<At, Proof> expected = new HashMap<>();
        private boolean started;

        synchronized void begin() { expected.clear(); started = true; }

        synchronized void frame(CapturedFrame frame) {
            var position = frame.getPosition();
            var video = frame.hasVideo() ? frame.getVideo() : null;
            require(video == null || video.hasTicks() && video.hasKeyFrame()
                    && video.getNumerator() > 0 && video.getDenominator() > 0);
            SourcePresentationTime pts = video == null ? null : SourcePresentationTime.known(video.getTicks(),
                    video.getNumerator(), video.getDenominator(), position.getScope().getClockEpoch());
            String fingerprint = CaptureGrpcProvider.fingerprint(
                    MediaDevProjectRenderRuntime.sha256Hex(frame.getPayload().toByteArray()), frame.getTransportMillis(),
                    video == null ? null : video.getKeyFrame(), pts);
            require(expected.put(new At(position.getCursor(), position.getSequence()), new Proof(fingerprint, false)) == null);
        }

        synchronized void finish(Position start, int count, boolean eos) {
            if (eos) require(expected.put(new At(Math.addExact(start.getCursor(), count),
                    Math.addExact(start.getSequence(), count)), new Proof(null, true)) == null);
        }

        synchronized void verify(Position position, Decision decision) {
            if (decision.getStatus() != Decision.Status.AUTHORIZED || !started) return;
            require(position.hasCursor());
            Proof proof = expected.get(new At(position.getCursor(), position.getSequence()));
            require(proof != null && decision.hasEndOfStream() && decision.getEndOfStream() == proof.end());
            require(proof.end() ? !decision.hasFrameFingerprint()
                    : decision.hasFrameFingerprint() && proof.fingerprint().equals(decision.getFrameFingerprint()));
        }
    }

    private Decision authorize(Position requested) {
        Decision decision;
        try {
            decision = stub().withMaxInboundMessageSize(16384).readback(requested);
        } catch (StatusRuntimeException failure) {
            LOG.warn("Capture RPC READBACK failed: {}", failure.getStatus().getCode());
            throw failure;
        }
        if (decision.getStatus() == Decision.Status.AUTHORIZED) {
            var p = decision.getAuthorizedPosition();
            require(p.hasCursor() && p.getCursor() >= 0 && p.getCursor() < Long.MAX_VALUE
                    && requested.toBuilder().setCursor(p.getCursor()).build().equals(p)
                    && (!requested.hasCursor() || requested.getCursor() == p.getCursor()));
            require(!decision.hasFrameFingerprint() || decision.hasEndOfStream() && !decision.getEndOfStream()
                    && decision.getFrameFingerprint().matches("[a-f0-9]{64}"));
        } else {
            require(!decision.hasAuthorizedPosition() && !decision.hasFrameFingerprint() && !decision.hasEndOfStream()
                    && decision.getStatus() != Decision.Status.UNRECOGNIZED);
        }
        return decision;
    }

    private <T> boolean read(Position start, int maxFrames, long maxBytes,
            Function<CapturedFrame, T> decode, ArrayList<T> frames) {
        var request = BatchRequest.newBuilder().setStart(start)
                .setMaxFrames(maxFrames).setMaxBytes(maxBytes).build();
        // Closing the RPC context cancels even a malformed or over-budget producer immediately.
        try (var context = Context.current().withCancellation()) {
            Context previous = context.attach();
            try {
                var stream = stub().withMaxInboundMessageSize(Math.toIntExact(maxBytes + 16384)).readBatch(request);
                long remaining = maxBytes;
                while (stream.hasNext()) {
                    var item = stream.next();
                    if (item.hasCompletion()) {
                        var done = item.getCompletion();
                        require(done.hasEndOfStream() && done.getStart().equals(start) && !stream.hasNext());
                        return done.getEndOfStream();
                    }
                    var frame = item.getFrame();
                    var p = frame.getPosition();
                    require(frames.size() < maxFrames && p.hasSequence() && p.hasCursor()
                            && p.getScope().equals(start.getScope()) && frame.hasTransportMillis()
                            && p.getSequence() == Math.addExact(start.getSequence(), frames.size())
                            && p.getCursor() == Math.addExact(start.getCursor(), frames.size())
                            && frame.getPayload().size() <= remaining);
                    remaining -= frame.getPayload().size();
                    frames.add(decode.apply(frame));
                }
                throw new IllegalStateException("Capture source omitted batch completion");
            } finally {
                context.detach(previous);
            }
        } catch (StatusRuntimeException failure) {
            LOG.warn("Capture RPC BATCH failed: {}", failure.getStatus().getCode());
            throw failure;
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Invalid capture source response");
    }
}
