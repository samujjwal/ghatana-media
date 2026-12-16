package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrame;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamFrameModality;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTime;
import com.ghatana.media.runtime.MediaRuntimeContracts.SourcePresentationTimeStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import com.ghatana.video.streaming.CanonicalVideoStreamFramePort;
import com.ghatana.video.streaming.VideoFrameTimebase;
import com.ghatana.video.streaming.VideoStreamSession;
import java.time.Instant;
import java.util.Optional;

/** Bridges video frame helpers to MediaRuntime's canonical leased video session. */
final class MediaRuntimeCanonicalVideoStreamFramePort implements CanonicalVideoStreamFramePort {

    private static final String GOVERNANCE_PURPOSE = "governance.purpose";
    private static final int VIDEO_FRAME_HEADER_BYTES = Integer.BYTES + 1 + Long.BYTES + Integer.BYTES;

    private final MediaRuntime runtime;
    private final String tenantId;
    private final String principalId;
    private final String streamId;
    private final String connectionToken;
    private final VideoStreamSession videoCodec = new VideoStreamSession();

    MediaRuntimeCanonicalVideoStreamFramePort(
            MediaRuntime runtime,
            String tenantId,
            String principalId,
            String streamId,
            String connectionToken) {
        this.runtime = java.util.Objects.requireNonNull(runtime, "runtime");
        this.tenantId = required(tenantId, "tenantId");
        this.principalId = required(principalId, "principalId");
        this.streamId = required(streamId, "streamId");
        this.connectionToken = required(connectionToken, "connectionToken");
    }

    @Override
    public Optional<Binding> currentBinding(String tenantId, String streamId, String principalId) {
        if (!this.tenantId.equals(tenantId)
                || !this.streamId.equals(streamId)
                || !this.principalId.equals(principalId)
                || !runtime.streamConnectionTokenMatches(tenantId, streamId, connectionToken)) {
            return Optional.empty();
        }
        StreamSession session = runtime.stream(tenantId, principalId, streamId).orElse(null);
        if (session == null
                || (session.streamKind() != StreamKind.VIDEO
                        && session.streamKind() != StreamKind.MULTIMODAL)
                || session.streamKind() == StreamKind.MULTIMODAL
                        && !runtime.supportsPerFrameModalityCheckpoint()
                || !connected(session.state())
                || session.leaseExpiresAt() == null
                || !session.leaseExpiresAt().isAfter(runtime.currentTime())
                || session.reconnectCount() < 1
                || session.finality() == StreamFinality.UNKNOWN
                || session.inFlightSequence() != null
                || session.lastSequence() > VideoStreamSession.MAX_FRAME_SEQUENCE) {
            return Optional.empty();
        }
        Object purpose = session.metadata().get(GOVERNANCE_PURPOSE);
        if (!(purpose instanceof String purposeRef)
                || purposeRef.isBlank()
                || "unspecified".equalsIgnoreCase(purposeRef.trim())) {
            return Optional.empty();
        }
        return Optional.of(new Binding(
                session.sessionId(), session.tenantId(), session.principalId(), purposeRef,
                session.reconnectCount(), session.version(), session.lastSequence(), session.leaseExpiresAt(),
                session.sourceVersion(), session.sourceCursor(), toVideoTimestamp(session.sourcePresentationTime()),
                session.sourceRef(), session.sequenceStart(), session.clockDomainRef()));
    }

    @Override
    public boolean isLeaseCurrent(Binding binding) {
        return binding != null && binding.leaseExpiresAt().isAfter(runtime.currentTime());
    }

    @Override
    public Result offer(Binding expected, VideoStreamSession.DecodedFrame frame) {
        return offerWithFeedback(expected, frame).result();
    }

    @Override
    public OfferFeedback offerWithFeedback(Binding expected, VideoStreamSession.DecodedFrame frame) {
        return offerWithFeedback(expected, frame, () -> true);
    }

    @Override
    public OfferFeedback offerWithFeedback(Binding expected, VideoStreamSession.DecodedFrame frame,
            java.util.function.BooleanSupplier sourceCurrent) {
        if (expected == null || frame == null) {
            return OfferFeedback.unavailable(
                    Result.notAdmitted("canonical video stream binding and frame are required"));
        }
        Result rejection = bindingRejection(expected);
        if (rejection != null) return OfferFeedback.unavailable(rejection);

        byte[] payload = frame.payload();
        if (payload == null || payload.length == 0
                || (long) payload.length + VIDEO_FRAME_HEADER_BYTES > runtime.config().maximumChunkBytes()) {
            return OfferFeedback.unavailable(Result.notAdmitted(
                    "video frame wire payload is outside the admitted non-empty bound"));
        }
        if (frame.sequenceNumber() < 0
                || frame.sequenceNumber() > VideoStreamSession.MAX_FRAME_SEQUENCE
                || frame.sequenceNumber() != expected.lastAcknowledgedSequence() + 1) {
            return OfferFeedback.unavailable(
                    Result.notAdmitted("video frame sequence is not the exact canonical next sequence"));
        }
        if (expected.sessionRevision() > Integer.MAX_VALUE) {
            return OfferFeedback.unavailable(Result.notAdmitted(
                    "canonical video reconnect generation exceeds the supported range"));
        }

        final byte[] wireFrame;
        try {
            // The current runtime frame contract carries opaque bytes. Preserve the
            // video helper's legacy timestamp and keyframe flag in those bytes; the
            // timestamp is not promoted to source PTS or a qualified timebase.
            wireFrame = videoCodec.encodeFrame(
                    frame.sequenceNumber(), frame.keyFrame(), frame.timestampMillis(), payload);
        } catch (IllegalArgumentException invalidFrame) {
            return OfferFeedback.unavailable(
                    Result.notAdmitted("video frame does not satisfy the bounded wire contract"));
        }
        return dispatch(expected, sourceCurrent, frame.sequenceNumber(), wireFrame, false,
                frame.sourceVersion(), frame.sourceCursor(), frame.presentationPts(),
                frame.sourceVersion() == null ? null : CaptureGrpcProvider.fingerprint(
                        MediaDevProjectRenderRuntime.sha256Hex(payload), frame.timestampMillis(),
                        frame.keyFrame(), toRuntimeSourcePresentationTime(frame.presentationPts())));
    }

    @Override
    public OfferFeedback endOfStreamWithFeedback(Binding expected) {
        return endOfStreamWithFeedback(expected, () -> true);
    }

    @Override
    public OfferFeedback endOfStreamWithFeedback(Binding expected,
            java.util.function.BooleanSupplier sourceCurrent) {
        if (expected == null) {
            return OfferFeedback.unavailable(Result.notAdmitted("canonical video stream binding is required"));
        }
        Result rejection = bindingRejection(expected);
        if (rejection != null) return OfferFeedback.unavailable(rejection);
        if (expected.lastAcknowledgedSequence() >= VideoStreamSession.MAX_FRAME_SEQUENCE) {
            return OfferFeedback.unavailable(
                    Result.notAdmitted("video stream sequence is exhausted before end of stream"));
        }
        if (expected.sessionRevision() > Integer.MAX_VALUE) {
            return OfferFeedback.unavailable(Result.notAdmitted(
                    "canonical video reconnect generation exceeds the supported range"));
        }

        int nextSequence = Math.toIntExact(expected.lastAcknowledgedSequence() + 1);
        final byte[] eosWireFrame;
        try {
            // Zero is a required legacy wire field for an empty EOS marker, not a source timestamp.
            eosWireFrame = videoCodec.encodeFrame(nextSequence, false, 0L, new byte[0]);
        } catch (IllegalArgumentException invalidFrame) {
            return OfferFeedback.unavailable(
                    Result.notAdmitted("video end-of-stream marker violates the bounded wire contract"));
        }
        return dispatch(expected, sourceCurrent, nextSequence, eosWireFrame, true, null, null, null, null);
    }

    private OfferFeedback dispatch(
            Binding expected, java.util.function.BooleanSupplier sourceCurrent, long sequence, byte[] payload, boolean endOfStream,
            String sourceVersion, Long sourceCursor, VideoFrameTimebase.SourceTimestamp presentationPts, String fingerprint) {
        try {
            var acknowledgement = runtime.acceptFrameForBinding(
                    new StreamFrame(expected.tenantId(), expected.streamId(), connectionToken,
                            sequence, payload, endOfStream, runtime.currentTime(), sourceVersion, sourceCursor,
                            toRuntimeSourcePresentationTime(presentationPts), runtime.frameModalityForSession(
                                    expected.tenantId(), expected.principalId(), expected.streamId(),
                                    StreamFrameModality.VIDEO)),
                    Math.toIntExact(expected.sessionRevision()), expected.storeVersion(),
                    expected.lastAcknowledgedSequence(), expected.leaseExpiresAt(), sourceCurrent, fingerprint);
            if (acknowledgement.acceptedSequence() != sequence) {
                return OfferFeedback.unavailable(new Result(Disposition.OUTCOME_UNKNOWN, -1,
                        "canonical video stream provider acknowledgement did not match the offered sequence"));
            }
            StreamSession persisted = runtime.stream(expected.tenantId(), expected.principalId(), expected.streamId())
                    .orElse(null);
            String acknowledgedSourceVersion = sourceVersion == null ? expected.sourceVersion() : sourceVersion;
            Long acknowledgedSourceCursor = sourceCursor == null ? expected.sourceCursor() : sourceCursor;
            SourcePresentationTime acknowledgedPresentationTime = presentationPts == null
                    ? toRuntimeSourcePresentationTime(expected.sourcePresentationTime())
                    : toRuntimeSourcePresentationTime(presentationPts);
            if (!confirmsAcknowledgement(persisted, expected, sequence,
                    acknowledgement.bufferedBytes(), endOfStream,
                    acknowledgedSourceVersion, acknowledgedSourceCursor, acknowledgedPresentationTime)) {
                return OfferFeedback.unavailable(new Result(Disposition.OUTCOME_UNKNOWN, -1,
                        "canonical video stream acknowledgement was not confirmed by session-store readback"));
            }
            return new OfferFeedback(Result.acknowledged(acknowledgement.acceptedSequence()),
                    acknowledgement.bufferedBytes(), acknowledgement.backpressured(), true);
        } catch (MediaRuntime.StreamBindingConflictException staleGeneration) {
            return OfferFeedback.unavailable(Result.notAdmitted(staleGeneration.getMessage()));
        } catch (SecurityException | IllegalArgumentException rejected) {
            return OfferFeedback.unavailable(Result.notAdmitted(rejected.getMessage()));
        } catch (RuntimeException uncertain) {
            // A provider effect or durable cursor commit may already have happened.
            // Never convert an uncertain provider outcome into a retryable ACK.
            return OfferFeedback.unavailable(new Result(Disposition.OUTCOME_UNKNOWN, -1,
                    "canonical video stream frame outcome is unknown"));
        }
    }

    private static boolean confirmsAcknowledgement(
            StreamSession persisted,
            Binding expected,
            long sequence,
            long bufferedBytes,
            boolean endOfStream,
            String sourceVersion,
            Long sourceCursor,
            SourcePresentationTime sourcePresentationTime) {
        if (persisted == null) return false;
        return persisted.tenantId().equals(expected.tenantId())
                && persisted.sessionId().equals(expected.streamId())
                && persisted.principalId().equals(expected.principalId())
                && (persisted.streamKind() == StreamKind.VIDEO
                        || persisted.streamKind() == StreamKind.MULTIMODAL)
                && (persisted.streamKind() == StreamKind.MULTIMODAL
                        ? persisted.lastFrameModality() == StreamFrameModality.VIDEO
                        : persisted.lastFrameModality() == null)
                && persisted.reconnectCount() == expected.sessionRevision()
                && persisted.version() == expected.storeVersion() + 2
                && persisted.lastSequence() == sequence
                && persisted.bufferedBytes() == bufferedBytes
                && persisted.inFlightSequence() == null
                && persisted.inFlightAttemptId().isBlank()
                && java.util.Objects.equals(persisted.sourceVersion(), sourceVersion)
                && java.util.Objects.equals(persisted.sourceCursor(), sourceCursor)
                && java.util.Objects.equals(persisted.sourceRef(), expected.sourceRef())
                && persisted.sequenceStart() == expected.sequenceStart()
                && java.util.Objects.equals(persisted.clockDomainRef(), expected.clockDomainRef())
                && java.util.Objects.equals(persisted.sourcePresentationTime(), sourcePresentationTime)
                && persisted.finality() == StreamFinality.NONE
                && (endOfStream
                        ? persisted.state() == StreamState.DRAINING
                        : connected(persisted.state()));
    }

    private static SourcePresentationTime toRuntimeSourcePresentationTime(
            VideoFrameTimebase.SourceTimestamp timestamp) {
        if (timestamp == null) return null;
        if (timestamp.status() == VideoFrameTimebase.Status.KNOWN) {
            return SourcePresentationTime.known(timestamp.ticks(), timestamp.timebaseNumerator(),
                    timestamp.timebaseDenominator(), timestamp.clockId());
        }
        return SourcePresentationTime.unknown(timestamp.unknownReason());
    }

    private static VideoFrameTimebase.SourceTimestamp toVideoTimestamp(SourcePresentationTime timestamp) {
        if (timestamp == null) return null;
        if (timestamp.status() == SourcePresentationTimeStatus.KNOWN) {
            return VideoFrameTimebase.SourceTimestamp.known(timestamp.ticks(), timestamp.timebaseNumerator(),
                    timestamp.timebaseDenominator(), timestamp.clockId());
        }
        return VideoFrameTimebase.SourceTimestamp.unknown(timestamp.unknownReason());
    }

    private Result bindingRejection(Binding expected) {
        Binding current = currentBinding(expected.tenantId(), expected.streamId(), expected.principalId())
                .orElse(null);
        if (current == null) {
            StreamSession session = runtime.stream(expected.tenantId(), expected.principalId(), expected.streamId())
                    .orElse(null);
            if (session != null
                    && (session.finality() == StreamFinality.UNKNOWN || session.inFlightSequence() != null)) {
                return new Result(Disposition.OUTCOME_UNKNOWN, -1,
                        "canonical video stream has an unresolved frame outcome");
            }
            if (session != null && (session.leaseExpiresAt() == null
                    || !session.leaseExpiresAt().isAfter(runtime.currentTime()))) {
                return new Result(Disposition.LEASE_EXPIRED, -1, "canonical video stream lease expired");
            }
            return Result.notAdmitted("canonical video stream is not connected or its binding is unavailable");
        }
        return current.equals(expected) ? null
                : Result.notAdmitted("canonical video stream identity, generation, cursor or lease changed");
    }

    private static boolean connected(StreamState state) {
        return state == StreamState.CONNECTED || state == StreamState.DEGRADED;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }
}
