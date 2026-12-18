package com.ghatana.video.streaming;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Bounded adapter for an authenticated gRPC video source. The adapter owns no Media session
 * state: every accepted frame and EOS marker is sent to {@link CanonicalVideoStreamFramePort}.
 *
 * <p>Source version, cursor, and rational PTS remain immutable per-frame capture provenance. A
 * missing source PTS must be represented as {@link VideoFrameTimebase.SourceTimestamp#unknown(String)};
 * the legacy wire timestamp is passed through unchanged and is never used to manufacture PTS.
 * The canonical Media port persists the exact source version and ordinal cursor with its Media
 * sequence ACK; rational PTS remains separate and is not part of this cursor checkpoint. An ACK
 * from a local port does not prove that the source adapter was authenticated or qualified.</p>
 */
public final class GrpcVideoSourceCapture {

    public static final int MAX_BATCH_FRAMES = 128;
    public static final long MAX_BATCH_BYTES = VideoStreamSession.MAX_FRAME_PAYLOAD_BYTES;
    private static final int MAX_OPAQUE_ID_LENGTH = 128;
    private static final int MAX_VERSION_REF_LENGTH = 384;

    public enum Authorization { AUTHORIZED, DENIED, REVOKED, UNKNOWN }
    public enum Disposition {
        ACCEPTED, GAP, DENIED, REVOKED, LEASE_EXPIRED, UNKNOWN, NOT_ADMITTED,
        BACKPRESSURED, OUTCOME_UNKNOWN, EOS
    }

    public record Request(
            String tenantId, String streamId, String principalId, String purposeRef, String sourceVersion,
            /** Exact persisted stream source identity, separate from sourceVersion/sourceCursor. */
            String sourceRef, long sequenceStart, String clockDomainRef) {
        public Request {
            tenantId = opaqueId(tenantId, "tenantId");
            streamId = opaqueId(streamId, "streamId");
            principalId = opaqueId(principalId, "principalId");
            purposeRef = versionRef(purposeRef, "purposeRef");
            sourceVersion = versionRef(sourceVersion, "sourceVersion");
            validateSourceBinding(sourceRef, sequenceStart, clockDomainRef);
        }

        /** Legacy source request shape binds only an unqualified stream starting at sequence zero. */
        public Request(String tenantId, String streamId, String principalId, String purposeRef, String sourceVersion) {
            this(tenantId, streamId, principalId, purposeRef, sourceVersion, null, 0, null);
        }
    }

    /** Exact authorized source version, cursor and session tuple returned by trusted readback. */
    public record Readback(
            Authorization authorization, String sourceVersion, long sourceCursor, long mediaSequence,
            String streamId, String sourceRef, long sequenceStart, String clockDomainRef) {
        public Readback {
            Objects.requireNonNull(authorization, "authorization");
            if (sourceCursor < 0 || mediaSequence < 0
                    || mediaSequence > VideoStreamSession.MAX_FRAME_SEQUENCE) {
                throw new IllegalArgumentException("source cursor or Media sequence is outside the supported range");
            }
            if (authorization == Authorization.AUTHORIZED) {
                sourceVersion = versionRef(sourceVersion, "sourceVersion");
                validateSourceAuthorityTuple(streamId, sourceRef, sequenceStart, clockDomainRef);
            } else if (sourceVersion != null || streamId != null || sourceRef != null
                    || sequenceStart != 0 || clockDomainRef != null) {
                throw new IllegalArgumentException("non-authorized readback cannot disclose source binding");
            }
        }

        /** Legacy readback is valid only for an unbound source session. */
        public Readback(Authorization authorization, String sourceVersion, long sourceCursor, long mediaSequence) {
            this(authorization, sourceVersion, sourceCursor, mediaSequence, null, null, 0, null);
        }

        private boolean matches(Request request) {
            return Objects.equals(streamId, request.sourceRef() == null ? null : request.streamId())
                    && Objects.equals(sourceRef, request.sourceRef())
                    && Objects.equals(sourceVersion, request.sourceVersion())
                    && sequenceStart == request.sequenceStart()
                    && Objects.equals(clockDomainRef, request.clockDomainRef());
        }
    }

    /** PTS is explicit evidence; unknown values contain no inferred clock or tick. */
    public record SourceFrame(
            String sourceVersion,
            long sourceCursor,
            int mediaSequence,
            boolean keyFrame,
            long transportTimestampMillis,
            VideoFrameTimebase.SourceTimestamp presentationPts,
            byte[] payload,
            String streamId, String sourceRef, long sequenceStart, String clockDomainRef) {
        public SourceFrame {
            sourceVersion = versionRef(sourceVersion, "sourceVersion");
            if (sourceCursor < 0 || mediaSequence < 0 || mediaSequence > VideoStreamSession.MAX_FRAME_SEQUENCE) {
                throw new IllegalArgumentException("source frame cursor is outside the supported range");
            }
            Objects.requireNonNull(presentationPts, "presentationPts");
            if (payload == null || payload.length == 0 || payload.length > VideoStreamSession.MAX_FRAME_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("video source frame payload is outside the supported size");
            }
            payload = payload.clone();
            validateSourceAuthorityTuple(streamId, sourceRef, sequenceStart, clockDomainRef);
        }

        /** Legacy frames are valid only for an unbound source session. */
        public SourceFrame(String sourceVersion, long sourceCursor, int mediaSequence, boolean keyFrame,
                long transportTimestampMillis, VideoFrameTimebase.SourceTimestamp presentationPts, byte[] payload) {
            this(sourceVersion, sourceCursor, mediaSequence, keyFrame, transportTimestampMillis, presentationPts,
                    payload, null, null, 0, null);
        }

        private boolean matches(Request request) {
            return Objects.equals(streamId, request.sourceRef() == null ? null : request.streamId())
                    && Objects.equals(sourceRef, request.sourceRef())
                    && sourceVersion.equals(request.sourceVersion())
                    && sequenceStart == request.sequenceStart()
                    && Objects.equals(clockDomainRef, request.clockDomainRef());
        }

        @Override public byte[] payload() { return payload.clone(); }
    }

    public record Batch(List<SourceFrame> frames, boolean endOfStream) {
        public Batch {
            frames = copyBoundedBatchFrames(Objects.requireNonNull(frames, "frames"));
            if (frames.isEmpty() && !endOfStream) {
                throw new IllegalArgumentException("empty non-terminal video source batch is invalid");
            }
        }
    }

    private static List<SourceFrame> copyBoundedBatchFrames(List<SourceFrame> frames) {
        ArrayList<SourceFrame> copy = new ArrayList<>();
        java.util.Iterator<SourceFrame> iterator = frames.iterator();
        long bytes = 0;
        while (iterator.hasNext()) {
            if (copy.size() >= MAX_BATCH_FRAMES) {
                throw new IllegalArgumentException("video source batch exceeds the frame bound");
            }
            SourceFrame frame = Objects.requireNonNull(iterator.next(), "frame");
            long frameBytes = frame.payload.length;
            if (frameBytes > MAX_BATCH_BYTES - bytes) {
                throw new IllegalArgumentException("video source batch exceeds the byte bound");
            }
            bytes += frameBytes;
            copy.add(frame);
        }
        return List.copyOf(copy);
    }

    /** Implemented by an authenticated gRPC transport and trusted source-readback authority. */
    public interface AuthenticatedGrpcSource {
        Readback readback(Request request, long requestedSourceCursor, long requestedMediaSequence);
        Batch readBatch(Request request, Readback admittedReadback, int maxFrames, long maxBytes);
    }

    private final CanonicalVideoStreamFramePort canonical;
    private final AuthenticatedGrpcSource source;

    public GrpcVideoSourceCapture(CanonicalVideoStreamFramePort canonical, AuthenticatedGrpcSource source) {
        this.canonical = Objects.requireNonNull(canonical, "canonical");
        this.source = Objects.requireNonNull(source, "source");
    }

    /** Reads one bounded source batch and offers only a contiguous authorized prefix. */
    public Result capture(Request request) {
        Objects.requireNonNull(request, "request");
        Optional<CanonicalVideoStreamFramePort.Binding> initial = binding(request);
        if (initial.isEmpty()) return new Result(Disposition.NOT_ADMITTED, 0, -1, "canonical binding unavailable");
        CanonicalVideoStreamFramePort.Binding binding = initial.get();
        long nextMedia = binding.lastAcknowledgedSequence() + 1;
        if (nextMedia > VideoStreamSession.MAX_FRAME_SEQUENCE) {
            return new Result(Disposition.UNKNOWN, 0, -1, "canonical video sequence is exhausted");
        }
        if ((binding.sourceVersion() == null
                        && binding.lastAcknowledgedSequence() != binding.sequenceStart() - 1)
                || (binding.sourceVersion() != null
                        && !request.sourceVersion().equals(binding.sourceVersion()))) {
            return new Result(Disposition.UNKNOWN, 0, -1,
                    "canonical source checkpoint does not bind this source version and cursor");
        }
        if (binding.sourceCursor() != null && binding.sourceCursor() == Long.MAX_VALUE - 1) {
            return new Result(Disposition.UNKNOWN, 0, -1, "canonical source cursor is exhausted");
        }
        long requestedSourceCursor = binding.sourceCursor() == null ? -1 : binding.sourceCursor() + 1;
        Readback admitted = readback(request, requestedSourceCursor, nextMedia);
        if (!admitted(admitted, request, requestedSourceCursor, nextMedia)) return blocked(admitted);

        // Source authorization can take time. Confirm the canonical session
        // generation and ACK cursor again before fetching source bytes; each
        // canonical offer is fenced independently below as well.
        Optional<CanonicalVideoStreamFramePort.Binding> beforeRead = binding(request);
        if (beforeRead.isEmpty() || !sameGeneration(binding, beforeRead.get())
                || beforeRead.get().lastAcknowledgedSequence() != binding.lastAcknowledgedSequence()
                || !Objects.equals(beforeRead.get().sourceVersion(), binding.sourceVersion())
                || !Objects.equals(beforeRead.get().sourceCursor(), binding.sourceCursor())) {
            return new Result(Disposition.UNKNOWN, 0, -1, "canonical cursor changed before source read");
        }
        if (!canonical.isLeaseCurrent(beforeRead.get())) {
            return new Result(Disposition.LEASE_EXPIRED, 0, -1, "canonical video lease expired before source read");
        }

        Batch batch;
        try {
            batch = source.readBatch(request, admitted, MAX_BATCH_FRAMES, MAX_BATCH_BYTES);
            if (batch == null) return new Result(Disposition.UNKNOWN, 0, -1, "source batch unavailable");
        } catch (RuntimeException unavailable) {
            return new Result(Disposition.UNKNOWN, 0, -1, "source batch readback unavailable");
        }
        Set<Integer> sequences = new HashSet<>();
        Set<Long> cursors = new HashSet<>();
        if (batch.frames().stream().anyMatch(frame -> !frame.matches(request)
                || !sequences.add(frame.mediaSequence()) || !cursors.add(frame.sourceCursor()))) {
            return new Result(Disposition.UNKNOWN, 0, -1, "source batch version or cursor identity is inconsistent");
        }

        List<SourceFrame> ordered = new ArrayList<>(batch.frames());
        ordered.sort(Comparator.comparingInt(SourceFrame::mediaSequence));
        int accepted = 0;
        long lastCursor = -1;
        long expectedSourceCursor = admitted.sourceCursor();
        VideoFrameTimebase.SourceTimestamp previousKnownPts = binding.sourcePresentationTime();
        if (previousKnownPts != null && previousKnownPts.status() == VideoFrameTimebase.Status.UNKNOWN) {
            previousKnownPts = null;
        }
        for (SourceFrame frame : ordered) {
            long expectedMediaSequence = nextMedia + accepted;
            if (frame.mediaSequence() < expectedMediaSequence) {
                // Retransmitted acknowledged frames may be present, but they must remain
                // before the currently admitted source cursor. Otherwise the batch's two
                // ordering coordinates disagree and cannot be safely treated as stale.
                if (frame.sourceCursor() >= admitted.sourceCursor()) {
                    return new Result(Disposition.UNKNOWN, accepted, lastCursor,
                            "stale source sequence is not before the admitted cursor");
                }
                continue;
            }
            if (frame.mediaSequence() != expectedMediaSequence || frame.sourceCursor() != expectedSourceCursor) {
                return new Result(Disposition.GAP, accepted, lastCursor, "source cursor or Media sequence gap");
            }
            Readback current = readback(request, expectedSourceCursor, expectedMediaSequence);
            if (!admitted(current, request, expectedSourceCursor, expectedMediaSequence)) {
                return blocked(current, accepted, lastCursor);
            }
            if (expectedSourceCursor == Long.MAX_VALUE) {
                return new Result(Disposition.UNKNOWN, accepted, lastCursor, "source cursor is exhausted");
            }
            if (!monotonic(previousKnownPts, frame.presentationPts())) {
                return new Result(Disposition.UNKNOWN, accepted, lastCursor, "source PTS clock or ordering changed");
            }
            Optional<CanonicalVideoStreamFramePort.Binding> refreshed = binding(request);
            if (refreshed.isEmpty() || !sameGeneration(binding, refreshed.get())
                    || refreshed.get().lastAcknowledgedSequence() != expectedMediaSequence - 1) {
                return new Result(Disposition.UNKNOWN, accepted, lastCursor, "canonical cursor changed");
            }
            VideoStreamSession.DecodedFrame decoded = new VideoStreamSession.DecodedFrame(
                    frame.mediaSequence(), frame.keyFrame(), frame.transportTimestampMillis(), frame.payload(),
                    frame.sourceVersion(), frame.sourceCursor(), frame.presentationPts());
            CanonicalVideoStreamFramePort.OfferFeedback offered;
            try {
                offered = canonical.offerWithFeedback(refreshed.get(), decoded,
                        () -> current.equals(readback(request, frame.sourceCursor(), expectedMediaSequence)));
            } catch (RuntimeException unknown) {
                return new Result(Disposition.OUTCOME_UNKNOWN, accepted, lastCursor, "canonical offer outcome unknown");
            }
            if (offered == null || offered.result() == null) {
                return new Result(Disposition.OUTCOME_UNKNOWN, accepted, lastCursor, "canonical offer outcome unknown");
            }
            if (offered.result().disposition() == CanonicalVideoStreamFramePort.Disposition.OUTCOME_UNKNOWN) {
                return new Result(Disposition.OUTCOME_UNKNOWN, accepted, lastCursor, "canonical offer outcome unknown");
            }
            if (offered.result().disposition() == CanonicalVideoStreamFramePort.Disposition.LEASE_EXPIRED) {
                return new Result(Disposition.LEASE_EXPIRED, accepted, lastCursor,
                        "canonical video stream lease expired before frame acceptance");
            }
            if (offered.result().disposition() != CanonicalVideoStreamFramePort.Disposition.ACKNOWLEDGED
                    || offered.result().acknowledgedSequence() != expectedMediaSequence) {
                return new Result(Disposition.UNKNOWN, accepted, lastCursor, "canonical frame was not acknowledged");
            }
            accepted++;
            lastCursor = frame.sourceCursor();
            expectedSourceCursor++;
            if (frame.presentationPts().status() == VideoFrameTimebase.Status.KNOWN) {
                previousKnownPts = frame.presentationPts();
            }
            if (!offered.feedbackAvailable()) {
                return new Result(Disposition.UNKNOWN, accepted, lastCursor,
                        "canonical backpressure feedback is unavailable");
            }
            if (offered.backpressured()) {
                return new Result(Disposition.BACKPRESSURED, accepted, lastCursor, "canonical stream is backpressured");
            }
        }

        if (!batch.endOfStream()) {
            return new Result(accepted == 0 ? Disposition.GAP : Disposition.ACCEPTED, accepted, lastCursor,
                    accepted == 0 ? "source batch made no contiguous progress" : "");
        }
        long eosMediaSequence = nextMedia + accepted;
        if (eosMediaSequence > VideoStreamSession.MAX_FRAME_SEQUENCE) {
            return new Result(Disposition.UNKNOWN, accepted, lastCursor,
                    "canonical sequence is exhausted before EOS");
        }
        Readback eosReadback = readback(request, expectedSourceCursor, eosMediaSequence);
        if (!admitted(eosReadback, request, expectedSourceCursor, eosMediaSequence)) {
            return blocked(eosReadback, accepted, lastCursor);
        }
        Optional<CanonicalVideoStreamFramePort.Binding> eosBinding = binding(request);
        if (eosBinding.isEmpty() || !sameGeneration(binding, eosBinding.get())
                || eosBinding.get().lastAcknowledgedSequence() != eosMediaSequence - 1) {
            return new Result(Disposition.UNKNOWN, accepted, lastCursor, "canonical cursor changed before EOS");
        }
        if (!canonical.isLeaseCurrent(eosBinding.get())) {
            return new Result(Disposition.LEASE_EXPIRED, accepted, lastCursor,
                    "canonical video lease expired before EOS");
        }
        try {
            CanonicalVideoStreamFramePort.OfferFeedback eos = canonical.endOfStreamWithFeedback(eosBinding.get(),
                    () -> eosReadback.equals(readback(request, eosReadback.sourceCursor(), eosMediaSequence)));
            if (eos == null || eos.result() == null) {
                return new Result(Disposition.OUTCOME_UNKNOWN, accepted, lastCursor, "canonical EOS outcome unknown");
            }
            if (eos.result().disposition() == CanonicalVideoStreamFramePort.Disposition.ACKNOWLEDGED
                    && eos.result().acknowledgedSequence() == eosMediaSequence) {
                return new Result(Disposition.EOS, accepted, lastCursor, "");
            }
            if (eos.result().disposition() == CanonicalVideoStreamFramePort.Disposition.ACKNOWLEDGED) {
                return new Result(Disposition.UNKNOWN, accepted, lastCursor,
                        "canonical EOS acknowledgement sequence did not match the requested cursor");
            }
            Disposition disposition = switch (eos.result().disposition()) {
                case OUTCOME_UNKNOWN -> Disposition.OUTCOME_UNKNOWN;
                case LEASE_EXPIRED -> Disposition.LEASE_EXPIRED;
                default -> Disposition.UNKNOWN;
            };
            return new Result(disposition, accepted, lastCursor, "canonical EOS was not acknowledged");
        } catch (RuntimeException unknown) {
            return new Result(Disposition.OUTCOME_UNKNOWN, accepted, lastCursor, "canonical EOS outcome unknown");
        }
    }

    private Optional<CanonicalVideoStreamFramePort.Binding> binding(Request request) {
        try {
            Optional<CanonicalVideoStreamFramePort.Binding> found = canonical.currentBinding(
                    request.tenantId(), request.streamId(), request.principalId());
            if (found.isEmpty()) return Optional.empty();
            CanonicalVideoStreamFramePort.Binding value = found.get();
            return value.tenantId().equals(request.tenantId()) && value.streamId().equals(request.streamId())
                    && value.principalId().equals(request.principalId()) && value.purposeRef().equals(request.purposeRef())
                    && Objects.equals(value.sourceRef(), request.sourceRef())
                    && value.sequenceStart() == request.sequenceStart()
                    && Objects.equals(value.clockDomainRef(), request.clockDomainRef())
                    ? found : Optional.empty();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private Readback readback(Request request, long sourceCursor, long mediaSequence) {
        try {
            Readback result = source.readback(request, sourceCursor, mediaSequence);
            return result == null ? new Readback(Authorization.UNKNOWN, null, sourceCursor < 0 ? 0 : sourceCursor,
                    mediaSequence) : result;
        } catch (RuntimeException unavailable) {
            return new Readback(Authorization.UNKNOWN, null, sourceCursor < 0 ? 0 : sourceCursor, mediaSequence);
        }
    }

    private static boolean admitted(Readback readback, Request request, long sourceCursor, long mediaSequence) {
        return readback.authorization() == Authorization.AUTHORIZED
                && readback.matches(request)
                && (sourceCursor < 0 || readback.sourceCursor() == sourceCursor)
                && readback.mediaSequence() == mediaSequence;
    }

    private static boolean monotonic(VideoFrameTimebase.SourceTimestamp previous,
            VideoFrameTimebase.SourceTimestamp current) {
        if (current.status() == VideoFrameTimebase.Status.UNKNOWN || previous == null) return true;
        if (previous.status() != VideoFrameTimebase.Status.KNOWN
                || !previous.clockId().equals(current.clockId())
                || !previous.timebaseNumerator().equals(current.timebaseNumerator())
                || !previous.timebaseDenominator().equals(current.timebaseDenominator())) return false;
        return current.ticks() >= previous.ticks();
    }

    private static Result blocked(Readback readback) { return blocked(readback, 0, -1); }
    private static Result blocked(Readback readback, int accepted, long cursor) {
        Disposition disposition = switch (readback.authorization()) {
            case DENIED -> Disposition.DENIED;
            case REVOKED -> Disposition.REVOKED;
            case AUTHORIZED, UNKNOWN -> Disposition.UNKNOWN;
        };
        return new Result(disposition, accepted, cursor,
                "source authorization readback did not admit the exact version and cursor");
    }

    private static boolean sameGeneration(CanonicalVideoStreamFramePort.Binding left,
            CanonicalVideoStreamFramePort.Binding right) {
        return left.streamId().equals(right.streamId()) && left.tenantId().equals(right.tenantId())
                && left.principalId().equals(right.principalId()) && left.purposeRef().equals(right.purposeRef())
                && left.sessionRevision() == right.sessionRevision()
                && Objects.equals(left.sourceRef(), right.sourceRef())
                && left.sequenceStart() == right.sequenceStart()
                && Objects.equals(left.clockDomainRef(), right.clockDomainRef());
    }

    private static void validateSourceBinding(String sourceRef, long sequenceStart, String clockDomainRef) {
        if (sequenceStart < 0 || sequenceStart > 9_007_199_254_740_991L
                || (sourceRef == null && sequenceStart != 0)
                || (sourceRef != null && !validOpaqueVersionedReference(sourceRef))
                || (sourceRef != null && clockDomainRef == null)
                || (clockDomainRef != null && (clockDomainRef.length() > 128
                        || !clockDomainRef.matches("[A-Za-z0-9][A-Za-z0-9._:-]*")))) {
            throw new IllegalArgumentException("source identity, sequence start or clock binding is invalid");
        }
    }

    private static void validateSourceAuthorityTuple(
            String streamId, String sourceRef, long sequenceStart, String clockDomainRef) {
        if (streamId == null && sourceRef == null) {
            if (sequenceStart != 0 || clockDomainRef != null) {
                throw new IllegalArgumentException("unbound source identity cannot carry a sequence or clock");
            }
            return;
        }
        opaqueId(streamId, "streamId");
        validateSourceBinding(sourceRef, sequenceStart, clockDomainRef);
    }

    private static boolean validOpaqueVersionedReference(String value) {
        if (value == null || value.isEmpty() || value.codePointCount(0, value.length()) > 384) return false;
        int first = value.codePointAt(0);
        int last = value.codePointBefore(value.length());
        if (isSpace(first) || isSpace(last)) return false;
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isISOControl(current)) return false;
            if (Character.isHighSurrogate(current)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) return false;
                index++;
            } else if (Character.isLowSurrogate(current)) {
                return false;
            }
        }
        return true;
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank() || !value.equals(value.trim()) || hasEdgeSpace(value)) {
            throw new IllegalArgumentException(name + " must be present and canonical");
        }
        return value;
    }

    private static String opaqueId(String value, String name) {
        String canonical = required(value, name);
        if (canonical.length() > MAX_OPAQUE_ID_LENGTH || !isOpaqueId(canonical)) {
            throw new IllegalArgumentException(name + " must be an opaque ASCII identifier of at most 128 characters");
        }
        return canonical;
    }

    private static boolean isOpaqueId(String value) {
        if (value.isEmpty() || !isAsciiAlphaNumeric(value.charAt(0))) return false;
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!isAsciiAlphaNumeric(c) && c != '.' && c != '_' && c != ':' && c != '-') return false;
        }
        return true;
    }

    private static boolean isAsciiAlphaNumeric(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    private static String versionRef(String value, String name) {
        String canonical = required(value, name);
        int codePoints = canonical.codePointCount(0, canonical.length());
        boolean hasNonWhitespace = canonical.codePoints().anyMatch(codePoint ->
                !Character.isWhitespace(codePoint) && !Character.isSpaceChar(codePoint));
        if (codePoints > MAX_VERSION_REF_LENGTH || !hasNonWhitespace) {
            throw new IllegalArgumentException(name + " must not exceed 384 characters");
        }
        return canonical;
    }

    private static boolean hasEdgeSpace(String value) {
        int first = value.codePointAt(0);
        int last = value.codePointBefore(value.length());
        return isSpace(first) || isSpace(last);
    }

    private static boolean isSpace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint);
    }

    /** Result records canonical ACKs and observed source cursors; it does not qualify source identity or clock authority. */
    public record Result(Disposition disposition, int acknowledgedFrames, long lastSourceCursor, String reason) {
        public Result {
            Objects.requireNonNull(disposition, "disposition");
            if (acknowledgedFrames < 0 || acknowledgedFrames > MAX_BATCH_FRAMES || lastSourceCursor < -1
                    || (acknowledgedFrames == 0) != (lastSourceCursor == -1)) {
                throw new IllegalArgumentException("invalid capture result");
            }
            reason = reason == null ? "" : reason;
        }
    }
}
