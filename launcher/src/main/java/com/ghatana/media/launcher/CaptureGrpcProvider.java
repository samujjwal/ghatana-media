package com.ghatana.media.launcher;

import com.ghatana.audio.streaming.GrpcAudioSourceCapture;
import com.ghatana.media.capture.v1.BatchItem;
import com.ghatana.media.capture.v1.BatchRequest;
import com.ghatana.media.capture.v1.CaptureSourceGrpc;
import com.ghatana.media.capture.v1.CapturedFrame;
import com.ghatana.media.capture.v1.Completion;
import com.ghatana.media.capture.v1.Decision;
import com.ghatana.media.capture.v1.Position;
import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.CaptureFrameProof;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.video.streaming.GrpcVideoSourceCapture;
import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * Private, read-only capture service. A source owner supplies the verified workload permissions,
 * immutable source index and current consent. No path, digest, grant or ACK comes from the caller.
 * The canonical Media session is the only committed cursor, including after a lost response.
 */
public final class CaptureGrpcProvider {
    private CaptureGrpcProvider() { }

    /** One source-owned frame range. Video timing is native PTS, never inferred from transport time. */
    public record Segment(long offset, int length, String sha256, long transportMillis, VideoTiming video) {
        public Segment {
            if (offset < 0 || length <= 0 || length > GrpcVideoSourceCapture.MAX_BATCH_BYTES
                    || offset > Long.MAX_VALUE - length || !sha256.matches("[a-f0-9]{64}")
                    || video != null && (!video.hasTicks() || !video.hasKeyFrame()
                    || video.getNumerator() <= 0 || video.getDenominator() <= 0)) {
                throw new IllegalArgumentException("Invalid capture source segment");
            }
        }
    }

    /** Index of a sealed source or a stable prefix of a growing capture, in source cursor order. */
    public record Source(Scope scope, long firstCursor, Path file, List<Segment> frames, boolean sealed) {
        public Source {
            frames = List.copyOf(frames);
            boolean video = scope.getKind() == Scope.Kind.VIDEO;
            boolean mixed = scope.getKind() == Scope.Kind.MULTIMODAL;
            if (!file.isAbsolute() || !scope.hasSequenceStart() || scope.getSequenceStart() < 0
                    || !video && !mixed && scope.getKind() != Scope.Kind.AUDIO
                    || firstCursor < 0 || firstCursor >= Long.MAX_VALUE - frames.size()
                    || scope.getSequenceStart() > Integer.MAX_VALUE - 1L - frames.size()
                    || frames.stream().anyMatch(f -> !mixed && (f.video() != null) != video
                            || f.video() == null && f.length() > GrpcAudioSourceCapture.MAX_BATCH_BYTES)
                    || mixed && (frames.stream().noneMatch(f -> f.video() == null)
                            || frames.stream().noneMatch(f -> f.video() != null))) {
                throw new IllegalArgumentException("Invalid capture source index");
            }
        }
    }

    // Payload digest precedes any legacy wire encoding. The scope independently pins the clock epoch.
    static String fingerprint(String payloadSha256, long millis, Boolean keyFrame, SourcePresentationTime pts) {
        String timing = pts == null ? "audio" : "video:" + keyFrame + ":" + pts.status() + ":" + pts.ticks()
                + ":" + pts.timebaseNumerator() + ":" + pts.timebaseDenominator();
        return MediaDevProjectRenderRuntime.sha256Hex("capture-v1:" + payloadSha256 + ":" + millis + ":" + timing);
    }

    private static CaptureFrameProof proof(Source source, long sequence) {
        Segment segment = source.frames().get(Math.toIntExact(sequence - source.scope().getSequenceStart()));
        var video = segment.video();
        var pts = video == null ? null : SourcePresentationTime.known(video.getTicks(), video.getNumerator(),
                video.getDenominator(), source.scope().getClockEpoch());
        return new CaptureFrameProof(fingerprint(segment.sha256(), segment.transportMillis(),
                video == null ? null : video.getKeyFrame(), pts), pts);
    }

    /** The source and the canonical committed cursor select the whole interval. A caller's
     * requested sequence can select a receipt within it, but can never shorten the interval. */
    record CommittedInterval(long first, long last) {
        boolean contains(long sequence) { return sequence >= first && sequence <= last; }
    }

    static Optional<CommittedInterval> committedInterval(Source source, StreamSession session) {
        Scope scope = source.scope();
        long first = session.sequenceStart(), last = session.lastSequence();
        if (!scope.getTenant().equals(session.tenantId()) || !scope.getPrincipal().equals(session.principalId())
                || !scope.getSession().equals(session.sessionId()) || !scope.getKind().name().equals(session.streamKind().name())
                || !scope.getSource().equals(session.sourceRef()) || !scope.getVersion().equals(session.sourceVersion())
                || !scope.getClockEpoch().equals(session.clockDomainRef()) || scope.getSequenceStart() != first
                || !scope.getPurpose().equals(session.metadata().get("governance.purpose"))
                || session.inFlightSequence() != null || session.finality() != StreamFinality.NONE
                || last < first || last - first >= source.frames().size() || session.sourceCursor() == null) {
            return Optional.empty();
        }
        // Source construction bounds firstCursor plus the number of frames against overflow.
        if (session.sourceCursor() != source.firstCursor() + (last - first)) return Optional.empty();
        return Optional.of(new CommittedInterval(first, last));
    }

    public record Access(Decision.Status status, Source source) {
        public Access {
            if (Objects.requireNonNull(status) == Decision.Status.UNRECOGNIZED
                    || (status == Decision.Status.AUTHORIZED) != (source != null)) {
                throw new IllegalArgumentException("Invalid source authorization");
            }
        }
    }

    /** Must independently authenticate workload identity, verify current rights/consent and resolve the
     * exact owner, workspace, session, clock and device version. Requested fields are selectors only. */
    @FunctionalInterface
    public interface Authority {
        Access resolve(X509Certificate verifiedPeer, Scope requested);

        /** Metadata-only receipt authorization. Implementations may retain the stricter live check. */
        default Access resolveReceipt(X509Certificate verifiedPeer, Scope requested) {
            return resolve(verifiedPeer, requested);
        }
    }

    public static Server start(int port, Path trustRoots, Path certificateChain, Path privateKey,
                               MediaRuntime runtime, Authority authority) throws IOException {
        io.grpc.ServerCredentials credentials;
        try (var key = CaptureGrpcClient.openPrivateKey(privateKey);
             var chain = java.nio.file.Files.newInputStream(certificateChain, LinkOption.NOFOLLOW_LINKS)) {
            credentials = TlsServerCredentials.newBuilder()
                    .trustManager(trustRoots.toFile()).keyManager(chain, key)
                    .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE).build();
        }
        return Grpc.newServerBuilderForPort(port, credentials).maxInboundMessageSize(16384)
                .intercept(new PeerIdentity()).addService(new Service(runtime, authority)).build().start();
    }

    private static final Context.Key<X509Certificate> PEER = Context.key("capture-verified-peer");

    private static final class PeerIdentity implements ServerInterceptor {
        @Override public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                                    ServerCallHandler<Q, R> next) {
            var tls = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            try {
                if (tls != null && tls.getPeerCertificates()[0] instanceof X509Certificate peer) {
                    return Contexts.interceptCall(Context.current().withValue(PEER, peer), call, headers, next);
                }
            } catch (SSLPeerUnverifiedException ignored) {
                // Never use a metadata header as a substitute for transport identity.
            }
            call.close(Status.UNAUTHENTICATED, new Metadata());
            return new ServerCall.Listener<>() { };
        }
    }

    private record Lookup(Decision decision, Source source, StreamSession session) {
        // A live producer may append or seal during a pull. The already observed index,
        // including every native timestamp and digest, must remain an immutable prefix.
        boolean continues(Lookup previous) {
            if (source == null || session.version() != previous.session.version()) return false;
            Source before = previous.source;
            if (before == source) return true;
            if (before.sealed()) return before.equals(source);
            int size = before.frames().size();
            return before.scope().equals(source.scope()) && before.firstCursor() == source.firstCursor()
                    && before.file().equals(source.file()) && source.frames().size() >= size
                    && before.frames().equals(source.frames().subList(0, size));
        }
    }

    private static final class Service extends CaptureSourceGrpc.CaptureSourceImplBase {
        private final MediaRuntime runtime;
        private final Authority authority;

        Service(MediaRuntime runtime, Authority authority) {
            this.runtime = Objects.requireNonNull(runtime);
            this.authority = Objects.requireNonNull(authority);
        }

        private static Lookup refused(Decision.Status status) {
            return new Lookup(Decision.newBuilder().setStatus(status).build(), null, null);
        }

        private Lookup lookup(Position p, boolean batch) {
            Scope s = p.getScope();
            if (!p.hasSequence() || !s.hasSequenceStart() || s.getVersion().isBlank()
                    || s.getSource().isBlank() || s.getClockEpoch().isBlank() || s.getPurpose().isBlank()
                    || s.getWorkspace().isBlank() || s.getTenant().isBlank() || s.getSession().isBlank()
                    || s.getPrincipal().isBlank()) return refused(Decision.Status.DENIED);
            var access = authority.resolve(Objects.requireNonNull(PEER.get()), s);
            if (access.source() == null) return refused(access.status());
            Source source = access.source();
            if (!source.scope().equals(s)) return refused(Decision.Status.DENIED);
            var session = runtime.stream(s.getTenant(), s.getPrincipal(), s.getSession()).orElse(null);
            if (session == null || !MediaGrpcCapture.matchesVersion(session, s.getVersion())
                    || session.finality() != StreamFinality.NONE
                    || session.state() != StreamState.CONNECTED && session.state() != StreamState.DEGRADED
                    || session.leaseExpiresAt() == null || !session.leaseExpiresAt().isAfter(runtime.currentTime())
                    || session.reconnectCount() < 1 || batch && session.inFlightSequence() != null
                    || !s.getKind().name().equals(session.streamKind().name())
                    || s.getKind() == Scope.Kind.MULTIMODAL && !runtime.supportsPerFrameModalityCheckpoint()
                    || !s.getSource().equals(session.sourceRef()) || !s.getClockEpoch().equals(session.clockDomainRef())
                    || !s.getPurpose().equals(session.metadata().get("governance.purpose"))
                    || s.getSequenceStart() != session.sequenceStart() || p.getSequence() != session.lastSequence() + 1
                    || !runtime.streamWorkspaceId(s.getTenant(), s.getPrincipal(), s.getSession())
                            .filter(s.getWorkspace()::equals).isPresent()) return refused(Decision.Status.DENIED);
            long index = p.getSequence() - s.getSequenceStart();
            if (index < 0 || index > source.frames().size()) return refused(Decision.Status.UNKNOWN);
            long cursor = source.firstCursor() + index;
            // The final pre-commit readback sees the same reservation, but no second batch may be fetched.
            if (index == 0 ? session.sourceCursor() != null || session.sourceVersion() != null
                    : !s.getVersion().equals(session.sourceVersion()) || !Objects.equals(session.sourceCursor(), cursor - 1)
                            || !p.hasCursor()) return refused(Decision.Status.DENIED);
            if (p.hasCursor() && p.getCursor() != cursor) return refused(Decision.Status.DENIED);
            if (!runtime.captureDisclosureAllowed(session)) return refused(Decision.Status.DENIED);
            return new Lookup(Decision.newBuilder().setStatus(Decision.Status.AUTHORIZED)
                    .setAuthorizedPosition(p.toBuilder().setCursor(cursor)).build(), source, session);
        }

        @Override public void readback(Position p, StreamObserver<Decision> out) {
            try {
                Lookup lookup = lookup(p, false);
                var decision = lookup.decision().toBuilder();
                if (lookup.source() != null) {
                    Source source = lookup.source();
                    int index = Math.toIntExact(p.getSequence() - source.scope().getSequenceStart());
                    if (index < source.frames().size()) {
                        decision.setFrameFingerprint(proof(source, p.getSequence()).fingerprint()).setEndOfStream(false);
                    } else if (source.sealed()) {
                        decision.setEndOfStream(true);
                    }
                }
                out.onNext(decision.build());
                out.onCompleted();
            } catch (RuntimeException failure) {
                out.onError(Status.UNAVAILABLE.asRuntimeException());
            }
        }

        /**
         * Reconcile a lost response against the durable source-bound prefix. This path never reads
         * payload bytes or dispatches a provider. Unknown, EOS and changed generations stay closed.
         */
        @Override public void inspectCommitted(Position p, StreamObserver<Decision> out) {
            try {
                Decision decision = committed(p);
                out.onNext(decision);
                out.onCompleted();
            } catch (RuntimeException failure) {
                out.onError(Status.UNAVAILABLE.asRuntimeException());
            }
        }

        /** Reauthorize only a durable terminal receipt; a lease is not renewed or used to read media. */
        @Override public void inspectTerminal(Position p, StreamObserver<Decision> out) {
            try {
                out.onNext(terminal(p));
                out.onCompleted();
            } catch (RuntimeException failure) {
                out.onError(Status.UNAVAILABLE.asRuntimeException());
            }
        }

        private Decision terminal(Position p) {
            Scope s = p.getScope();
            Decision denied = Decision.newBuilder().setStatus(Decision.Status.DENIED).build();
            if (!p.hasSequence() || p.hasCursor() || p.getSequence() < 0 || !s.hasSequenceStart()
                    || s.getTenant().isBlank() || s.getPrincipal().isBlank() || s.getSession().isBlank()
                    || s.getWorkspace().isBlank() || s.getPurpose().isBlank() || s.getSource().isBlank()
                    || s.getVersion().isBlank() || s.getClockEpoch().isBlank()) return denied;
            var peer = Objects.requireNonNull(PEER.get());
            Access access = authority.resolveReceipt(peer, s);
            Source source = access.source();
            if (source == null || !source.scope().equals(s)) return denied;
            StreamSession session = runtime.stream(s.getTenant(), s.getPrincipal(), s.getSession()).orElse(null);
            if (session == null || !MediaGrpcCapture.configuredSession(session)
                    || !MediaGrpcCapture.matchesVersion(session, s.getVersion())
                    || !s.getKind().name().equals(session.streamKind().name())
                    || !s.getSource().equals(session.sourceRef()) || !s.getClockEpoch().equals(session.clockDomainRef())
                    || session.sourceVersion() != null && !s.getVersion().equals(session.sourceVersion())
                    || !s.getPurpose().equals(session.metadata().get("governance.purpose"))
                    || s.getSequenceStart() != session.sequenceStart()
                    || !runtime.streamWorkspaceId(s.getTenant(), s.getPrincipal(), s.getSession())
                            .filter(s.getWorkspace()::equals).isPresent()
                    || !runtime.terminalReceiptMatches(session, p.getSequence())
                    || !runtime.terminalReceiptDisclosureAllowed(session)) return denied;
            // A grant or session may change while consent or the durable receipt is read.
            Access current = authority.resolveReceipt(peer, s);
            if (!source.equals(current.source())
                    || !runtime.stream(s.getTenant(), s.getPrincipal(), s.getSession()).filter(session::equals).isPresent()
                    || !runtime.terminalReceiptDisclosureAllowed(session)) return denied;
            return Decision.newBuilder().setStatus(Decision.Status.AUTHORIZED).setAuthorizedPosition(p).build();
        }

        private Decision committed(Position p) {
            Scope s = p.getScope();
            Decision denied = Decision.newBuilder().setStatus(Decision.Status.DENIED).build();
            Decision unknown = Decision.newBuilder().setStatus(Decision.Status.UNKNOWN).build();
            if (!p.hasSequence() || p.hasCursor() || !s.hasSequenceStart()
                    || s.getTenant().isBlank() || s.getPrincipal().isBlank() || s.getSession().isBlank()
                    || s.getWorkspace().isBlank() || s.getPurpose().isBlank() || s.getSource().isBlank()
                    || s.getVersion().isBlank() || s.getClockEpoch().isBlank()) return denied;
            var peer = Objects.requireNonNull(PEER.get());
            Access access = authority.resolveReceipt(peer, s);
            Source source = access.source();
            if (source == null) return Decision.newBuilder().setStatus(access.status()).build();
            if (!source.scope().equals(s)) return denied;
            StreamSession session = runtime.stream(s.getTenant(), s.getPrincipal(), s.getSession()).orElse(null);
            if (session == null || !MediaGrpcCapture.configuredSession(session)
                    || !MediaGrpcCapture.matchesVersion(session, s.getVersion())
                    || session.finality() != StreamFinality.NONE || session.inFlightSequence() != null
                    || session.state() != StreamState.CONNECTED && session.state() != StreamState.DEGRADED
                    || session.reconnectCount() < 1 || !s.getKind().name().equals(session.streamKind().name())
                    || !s.getSource().equals(session.sourceRef()) || !s.getVersion().equals(session.sourceVersion())
                    || !s.getClockEpoch().equals(session.clockDomainRef())
                    || !s.getPurpose().equals(session.metadata().get("governance.purpose"))
                    || s.getSequenceStart() != session.sequenceStart()
                    || !runtime.streamWorkspaceId(s.getTenant(), s.getPrincipal(), s.getSession())
                            .filter(s.getWorkspace()::equals).isPresent()
                    || !runtime.terminalReceiptDisclosureAllowed(session)) return denied;
            var interval = committedInterval(source, session).orElse(null);
            long requested = p.getSequence();
            if (interval == null || !interval.contains(requested)) return unknown;
            if (!runtime.matchesCaptureHistory(session, sequence -> proof(source, sequence))) return unknown;
            // Recheck the grant and exact session generation after the durable read.
            Access current = authority.resolveReceipt(peer, s);
            StreamSession refreshed = runtime.stream(s.getTenant(), s.getPrincipal(), s.getSession()).orElse(null);
            if (!source.equals(current.source()) || !session.equals(refreshed)
                    || !runtime.terminalReceiptDisclosureAllowed(refreshed)) return denied;
            var position = p.toBuilder().setCursor(source.firstCursor() + (requested - interval.first())).build();
            return Decision.newBuilder().setStatus(Decision.Status.AUTHORIZED).setAuthorizedPosition(position)
                    .setFrameFingerprint(proof(source, requested).fingerprint()).setEndOfStream(false).build();
        }

        @Override public void readBatch(BatchRequest request, StreamObserver<BatchItem> out) {
            var start = request.getStart();
            boolean video = start.getScope().getKind() == Scope.Kind.VIDEO
                    || start.getScope().getKind() == Scope.Kind.MULTIMODAL;
            long remaining = request.getMaxBytes();
            if (!start.hasCursor() || request.getMaxFrames() < 1 || remaining < 1
                    || request.getMaxFrames() > (video ? GrpcVideoSourceCapture.MAX_BATCH_FRAMES
                                                      : GrpcAudioSourceCapture.MAX_BATCH_FRAMES)
                    || remaining > (video ? GrpcVideoSourceCapture.MAX_BATCH_BYTES : GrpcAudioSourceCapture.MAX_BATCH_BYTES)) {
                out.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                return;
            }
            try {
                Lookup observed = lookup(start, true);
                Source source = observed.source();
                if (source == null) {
                    out.onError(Status.PERMISSION_DENIED.asRuntimeException());
                    return;
                }
                int index = Math.toIntExact(start.getCursor() - source.firstCursor());
                // Validate the entire committed prefix once, before opening the next payload.
                // Each later lookup must still match this generation and preserve the same index.
                if (index > 0 && !runtime.matchesCaptureHistory(observed.session(), sequence -> proof(source, sequence))) {
                    out.onError(Status.FAILED_PRECONDITION.asRuntimeException());
                    return;
                }
                try (var file = FileChannel.open(source.file(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    for (int count = 0; count < request.getMaxFrames() && index < source.frames().size(); count++) {
                        Segment segment = source.frames().get(index);
                        if (remaining < segment.length()) {
                            if (count == 0) {
                                out.onError(Status.RESOURCE_EXHAUSTED.asRuntimeException());
                                return;
                            }
                            break;
                        }
                        if (Context.current().isCancelled()) return;
                        var bytes = ByteBuffer.allocate(segment.length());
                        file.position(segment.offset());
                        while (bytes.hasRemaining()) {
                            if (file.read(bytes) <= 0) throw new IOException("Incomplete frame");
                        }
                        if (!segment.sha256().equals(MediaDevProjectRenderRuntime.sha256Hex(bytes.array()))) {
                            throw new IOException("Source version changed");
                        }
                        Lookup refreshed = lookup(start, true);
                        if (!refreshed.continues(observed)) {
                            out.onError(Status.PERMISSION_DENIED.asRuntimeException());
                            return;
                        }
                        observed = refreshed;
                        var position = start.toBuilder().setCursor(start.getCursor() + count)
                                .setSequence(start.getSequence() + count);
                        var frame = CapturedFrame.newBuilder().setPosition(position)
                                .setTransportMillis(segment.transportMillis()).setPayload(ByteString.copyFrom(bytes.array()));
                        if (segment.video() != null) frame.setVideo(segment.video());
                        out.onNext(BatchItem.newBuilder().setFrame(frame).build());
                        remaining -= segment.length();
                        index++;
                    }
                }
                Lookup completed = lookup(start, true);
                if (!completed.continues(observed)) {
                    out.onError(Status.PERMISSION_DENIED.asRuntimeException());
                    return;
                }
                out.onNext(BatchItem.newBuilder().setCompletion(Completion.newBuilder().setStart(start)
                        .setEndOfStream(completed.source().sealed() && index == completed.source().frames().size())).build());
                out.onCompleted();
            } catch (IOException | RuntimeException failure) {
                out.onError(Status.UNAVAILABLE.asRuntimeException());
            }
        }
    }
}
