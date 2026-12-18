package com.ghatana.video.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GrpcVideoSourceCaptureTest {
    private static final String SOURCE_REF = "capture://camera-7/stream@v4";
    private static final long SEQUENCE_START = 0;
    private static final String CLOCK_DOMAIN_REF = "camera-clock-v3";
    private static final GrpcVideoSourceCapture.Request REQUEST = new GrpcVideoSourceCapture.Request(
            "tenant-1", "stream-1", "principal-1", "purpose-1", "video@v3",
            SOURCE_REF, SEQUENCE_START, CLOCK_DOMAIN_REF);

    @Test
    void requestRejectsUnicodeEdgeSpaceAroundExactSourceVersion() {
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "\u00a0video@v3"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceVersion must be present and canonical");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "video@v3\u00a0"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceVersion must be present and canonical");
    }

    @Test
    void requestRejectsOpaqueIdsOutsideAsciiGrammarAndLength() {
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant/1", "stream-1", "principal-1", "purpose-1", "video@v3"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tenantId must be an opaque ASCII identifier");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-" + "1".repeat(128), "purpose-1", "video@v3"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("principalId must be an opaque ASCII identifier");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "v".repeat(385)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceVersion must not exceed 384 characters");
    }

    @Test
    void requestRejectsInvalidSourceIdentitySequenceAndClockBindings() {
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "video@v3",
                " capture://camera-7/stream@v4", 0, CLOCK_DOMAIN_REF))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("source identity");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "video@v3", null, 1, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sequence start");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "video@v3", SOURCE_REF, 0, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("clock binding");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "video@v3",
                SOURCE_REF, 0, "bad clock"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("clock binding");
    }

    @Test
    void exactSourceTupleIsPassedToReadbackAndSupportsPersistedNonzeroSequenceStart() {
        FakePort port = new FakePort();
        port.sequenceStart = 7;
        port.lastAck = 6;
        GrpcVideoSourceCapture.Request request = new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "video@v3",
                SOURCE_REF, 7, CLOCK_DOMAIN_REF);
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(10, 7, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(request);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.ACCEPTED);
        assertThat(port.offeredSequences).containsExactly(7);
        assertThat(source.lastRequest).isSameAs(request);
        assertThat(source.lastRequest.sourceVersion()).isEqualTo("video@v3");
        assertThat(source.lastRequest.sourceRef()).isEqualTo(SOURCE_REF);
        assertThat(source.lastRequest.sequenceStart()).isEqualTo(7);
        assertThat(source.lastRequest.clockDomainRef()).isEqualTo(CLOCK_DOMAIN_REF);
    }

    @Test
    void mismatchedSourceTupleIsRejectedBeforeReadbackBatchOrFrameOffer() {
        List<GrpcVideoSourceCapture.Request> mismatches = List.of(
                new GrpcVideoSourceCapture.Request("tenant-1", "stream-1", "principal-1", "purpose-1",
                        "video@v3", "capture://other-camera/stream@v4", SEQUENCE_START, CLOCK_DOMAIN_REF),
                new GrpcVideoSourceCapture.Request("tenant-1", "stream-1", "principal-1", "purpose-1",
                        "video@v3", SOURCE_REF, 1, CLOCK_DOMAIN_REF),
                new GrpcVideoSourceCapture.Request("tenant-1", "stream-1", "principal-1", "purpose-1",
                        "video@v3", SOURCE_REF, SEQUENCE_START, "other-camera-clock"));

        for (GrpcVideoSourceCapture.Request request : mismatches) {
            FakePort port = new FakePort();
            FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                    List.of(frame(10, 0, "video@v3", 20)), false));
            var result = new GrpcVideoSourceCapture(port, source).capture(request);
            assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.NOT_ADMITTED);
            assertThat(source.readbackCalls).isZero();
            assertThat(source.batchReads).isZero();
            assertThat(port.offeredSequences).isEmpty();
        }
    }

    @Test
    void authorizedReadbackAndFramesMustEchoTheExactSessionSourceSequenceAndClock() {
        var authorized = GrpcVideoSourceCapture.Authorization.AUTHORIZED;
        var readbacks = List.of(
                new GrpcVideoSourceCapture.Readback(authorized, "video@v3", 10, 0),
                new GrpcVideoSourceCapture.Readback(authorized, "video@v3", 10, 0,
                        "other-stream", SOURCE_REF, 0, CLOCK_DOMAIN_REF),
                new GrpcVideoSourceCapture.Readback(authorized, "video@v3", 10, 0,
                        "stream-1", "other-source", 0, CLOCK_DOMAIN_REF),
                new GrpcVideoSourceCapture.Readback(authorized, "video@v3", 10, 0,
                        "stream-1", SOURCE_REF, 1, CLOCK_DOMAIN_REF),
                new GrpcVideoSourceCapture.Readback(authorized, "video@v3", 10, 0,
                        "stream-1", SOURCE_REF, 0, "other-clock"));
        var base = frame(10, 0, "video@v3", 20);
        for (var readback : readbacks) {
            var port = new FakePort();
            var source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(base), false));
            source.readbackOverride = readback;
            assertThat(new GrpcVideoSourceCapture(port, source).capture(REQUEST).disposition())
                    .isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
            assertThat(source.batchReads).isZero();
            assertThat(port.offeredSequences).isEmpty();
        }
        var frames = List.of(
                base,
                boundFrame(base, "other-stream", SOURCE_REF, 0, CLOCK_DOMAIN_REF),
                boundFrame(base, "stream-1", "other-source", 0, CLOCK_DOMAIN_REF),
                boundFrame(base, "stream-1", SOURCE_REF, 1, CLOCK_DOMAIN_REF),
                boundFrame(base, "stream-1", SOURCE_REF, 0, "other-clock"));
        for (var frame : frames) {
            var port = new FakePort();
            var source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(base), false));
            source.batchOverride = new GrpcVideoSourceCapture.Batch(List.of(frame), false);
            assertThat(new GrpcVideoSourceCapture(port, source).capture(REQUEST).disposition())
                    .isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
            assertThat(port.offeredSequences).isEmpty();
        }
    }

    private static GrpcVideoSourceCapture.SourceFrame boundFrame(GrpcVideoSourceCapture.SourceFrame frame,
            String stream, String source, long start, String clock) {
        return new GrpcVideoSourceCapture.SourceFrame(frame.sourceVersion(), frame.sourceCursor(),
                frame.mediaSequence(), frame.keyFrame(), frame.transportTimestampMillis(), frame.presentationPts(),
                frame.payload(), stream, source, start, clock);
    }

    @Test
    void sourceTimestampRejectsUnknownReasonsPostgreSqlCannotRoundTripExactly() {
        assertThatThrownBy(() -> VideoFrameTimebase.SourceTimestamp.unknown("x".repeat(257)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VideoFrameTimebase.SourceTimestamp.unknown("bad\u0000reason"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VideoFrameTimebase.SourceTimestamp.unknown("bad\uD800reason"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void trustedSourceVersionsRespectVersionReferenceLength() {
        String overlength = "v".repeat(385);
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Readback(
                GrpcVideoSourceCapture.Authorization.AUTHORIZED, overlength, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceVersion must not exceed 384 characters");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.SourceFrame(
                overlength, 0, 0, true, 0,
                VideoFrameTimebase.SourceTimestamp.unknown("capture"), new byte[] {1}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceVersion must not exceed 384 characters");
    }

    @Test
    void resultRejectsAcknowledgementCountsOutsideOneBatchAndCursorMismatch() {
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Result(
                GrpcVideoSourceCapture.Disposition.ACCEPTED,
                GrpcVideoSourceCapture.MAX_BATCH_FRAMES + 1, 0, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid capture result");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Result(
                GrpcVideoSourceCapture.Disposition.UNKNOWN, 0, 10, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid capture result");
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Result(
                GrpcVideoSourceCapture.Disposition.UNKNOWN, 1, -1, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid capture result");
    }

    @Test
    void readbackRejectsMediaSequenceOutsideCanonicalFrameRange() {
        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Readback(
                GrpcVideoSourceCapture.Authorization.AUTHORIZED, "video@v3", 10,
                (long) VideoStreamSession.MAX_FRAME_SEQUENCE + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("source cursor or Media sequence is outside the supported range");
    }

    @Test
    void versionReferenceLengthUsesUnicodeCodePoints() {
        String maxCodePoints = "\uD83D\uDE00".repeat(384);
        assertThat(new GrpcVideoSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", maxCodePoints, maxCodePoints))
                .isNotNull();
    }

    @Test
    void batchFrameCapUsesActualIteratorEntriesBeforeCopying() {
        GrpcVideoSourceCapture.SourceFrame repeated = frame(10, 0, "video@v3", 20);
        List<GrpcVideoSourceCapture.SourceFrame> actualFrames = new ArrayList<>(
                Collections.nCopies(GrpcVideoSourceCapture.MAX_BATCH_FRAMES + 1, repeated));
        AtomicInteger consumed = new AtomicInteger();
        List<GrpcVideoSourceCapture.SourceFrame> underreported = new AbstractList<>() {
            @Override public GrpcVideoSourceCapture.SourceFrame get(int index) { return actualFrames.get(index); }
            @Override public int size() { return 1; }
            @Override public Iterator<GrpcVideoSourceCapture.SourceFrame> iterator() {
                Iterator<GrpcVideoSourceCapture.SourceFrame> delegate = actualFrames.iterator();
                return new Iterator<>() {
                    @Override public boolean hasNext() { return delegate.hasNext(); }
                    @Override public GrpcVideoSourceCapture.SourceFrame next() {
                        consumed.incrementAndGet();
                        return delegate.next();
                    }
                };
            }
        };

        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Batch(underreported, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("video source batch exceeds the frame bound");
        assertThat(consumed).hasValue(GrpcVideoSourceCapture.MAX_BATCH_FRAMES);
    }

    @Test
    void batchByteCapStopsAtFirstOverBudgetFrameBeforeReadingLaterEntries() {
        int maximumBytes = Math.toIntExact(GrpcVideoSourceCapture.MAX_BATCH_BYTES);
        List<GrpcVideoSourceCapture.SourceFrame> actualFrames = List.of(
                frameWithPayload(0, new byte[maximumBytes]),
                frameWithPayload(1, new byte[] {1}),
                frameWithPayload(2, new byte[] {2}));
        AtomicInteger consumed = new AtomicInteger();
        List<GrpcVideoSourceCapture.SourceFrame> underreported = new AbstractList<>() {
            @Override public GrpcVideoSourceCapture.SourceFrame get(int index) { return actualFrames.get(index); }
            @Override public int size() { return 1; }
            @Override public Iterator<GrpcVideoSourceCapture.SourceFrame> iterator() {
                Iterator<GrpcVideoSourceCapture.SourceFrame> delegate = actualFrames.iterator();
                return new Iterator<>() {
                    @Override public boolean hasNext() { return delegate.hasNext(); }
                    @Override public GrpcVideoSourceCapture.SourceFrame next() {
                        consumed.incrementAndGet();
                        return delegate.next();
                    }
                };
            }
        };

        assertThatThrownBy(() -> new GrpcVideoSourceCapture.Batch(underreported, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("video source batch exceeds the byte bound");
        assertThat(consumed).hasValue(2);
    }

    @Test
    void nullSourceBatchReturnsUnknownWithoutAcknowledgingOrOfferingFrames() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(null);

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(result.lastSourceCursor()).isEqualTo(-1);
        assertThat(source.batchReads).isEqualTo(1);
        assertThat(port.offerCalls).isZero();
        assertThat(port.offeredSequences).isEmpty();
        assertThat(port.lastAck).isEqualTo(-1);
        assertThat(port.eosCalls).isZero();
    }

    @Test
    void throwingSourceBatchReturnsUnknownWithoutAcknowledgingOrOfferingFrames() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(10, 0, "video@v3", 20)), false));
        source.batchFailure = new IllegalStateException("source unavailable");

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(result.lastSourceCursor()).isEqualTo(-1);
        assertThat(source.batchReads).isEqualTo(1);
        assertThat(port.offerCalls).isZero();
        assertThat(port.offeredSequences).isEmpty();
        assertThat(port.lastAck).isEqualTo(-1);
        assertThat(port.eosCalls).isZero();
    }

    @Test
    void reordersFramesAndUsesCanonicalPortAsOnlyWriter() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(
                frame(11, 1, "video@v3", 30), frame(10, 0, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.ACCEPTED);
        assertThat(port.offeredSequences).containsExactly(0, 1);
        assertThat(port.offeredFrames).extracting(VideoStreamSession.DecodedFrame::sourceVersion)
                .containsExactly("video@v3", "video@v3");
        assertThat(port.offeredFrames).extracting(VideoStreamSession.DecodedFrame::sourceCursor)
                .containsExactly(10L, 11L);
        assertThat(port.offeredFrames).extracting(VideoStreamSession.DecodedFrame::presentationPts)
                .containsExactly(
                        VideoFrameTimebase.SourceTimestamp.known(20, 1, 90_000, "source-clock"),
                        VideoFrameTimebase.SourceTimestamp.known(30, 1, 90_000, "source-clock"));
    }

    @Test
    void sourcePayloadBytesAndPresentationTimeReachCanonicalPortExactly() {
        byte[] transportBytes = new byte[] {0, (byte) 0xff, 0x23, (byte) 0x80, 0x7f};
        byte[] expectedBytes = transportBytes.clone();
        var presentationPts = VideoFrameTimebase.SourceTimestamp.known(91_827, 1, 90_000, "source-clock");
        var sourceFrame = new GrpcVideoSourceCapture.SourceFrame(
                "video@v3", 10, 0, true, 987654L, presentationPts, transportBytes);
        // The capture adapter must keep the received transport bytes stable while it
        // validates and sends the frame to the canonical writer.
        java.util.Arrays.fill(transportBytes, (byte) 0);
        byte[] exposedSourcePayload = sourceFrame.payload();
        java.util.Arrays.fill(exposedSourcePayload, (byte) 1);
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(sourceFrame), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.ACCEPTED);
        assertThat(port.offeredFrames).singleElement().satisfies(delivered -> {
            assertThat(delivered.payload()).containsExactly(expectedBytes);
            assertThat(delivered.presentationPts()).isEqualTo(presentationPts);
            assertThat(delivered.timestampMillis()).isEqualTo(987654L);
            byte[] exposed = delivered.payload();
            java.util.Arrays.fill(exposed, (byte) 1);
            assertThat(delivered.payload()).containsExactly(expectedBytes);
        });
    }

    @Test
    void reconnectStartsAtDurableNextSourceCursorAndRejectsUnboundLegacyAck() {
        FakePort bound = new FakePort();
        bound.lastAck = 4;
        bound.sourceVersion = "video@v3";
        bound.sourceCursor = 19L;
        FakeSource next = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(20, 5, "video@v3", 40)), false));

        var resumed = new GrpcVideoSourceCapture(bound, next).capture(REQUEST);

        assertThat(resumed.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.ACCEPTED);
        assertThat(next.requestedSourceCursors).containsExactly(20L, 20L);
        assertThat(bound.offeredFrames).singleElement().satisfies(frame -> {
            assertThat(frame.sourceVersion()).isEqualTo("video@v3");
            assertThat(frame.sourceCursor()).isEqualTo(20L);
        });

        FakePort unbound = new FakePort();
        unbound.lastAck = 4;
        FakeSource unavailable = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(20, 5, "video@v3", 40)), false));
        var blocked = new GrpcVideoSourceCapture(unbound, unavailable).capture(REQUEST);
        assertThat(blocked.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(unavailable.batchReads).isZero();
        assertThat(unbound.offeredSequences).isEmpty();
    }

    @Test
    void sourceVersionMismatchAndCursorExhaustionDoNotReadOrOfferFrames() {
        FakePort changedVersion = new FakePort();
        changedVersion.lastAck = 3;
        changedVersion.sourceVersion = "video@v2";
        changedVersion.sourceCursor = 8L;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(9, 4, "video@v3", 40)), false));

        var mismatch = new GrpcVideoSourceCapture(changedVersion, source).capture(REQUEST);

        assertThat(mismatch.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(source.readbackCalls).isZero();
        assertThat(source.batchReads).isZero();

        FakePort exhausted = new FakePort();
        exhausted.lastAck = 2;
        exhausted.sourceVersion = "video@v3";
        exhausted.sourceCursor = Long.MAX_VALUE - 1;
        FakeSource noRead = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(Long.MAX_VALUE, 3, "video@v3", 40)), false));
        var exhaustedResult = new GrpcVideoSourceCapture(exhausted, noRead).capture(REQUEST);
        assertThat(exhaustedResult.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(noRead.readbackCalls).isZero();
        assertThat(exhausted.offeredSequences).isEmpty();
    }

    @Test
    void sourceGapDoesNotOfferLaterFrames() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(11, 1, "video@v3", 30)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.GAP);
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void staleSequenceWithCursorAtOrAfterAdmissionIsRejectedBeforeOffer() {
        FakePort port = new FakePort();
        port.lastAck = 0;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(
                frame(11, 0, "video@v3", 20), frame(10, 1, "video@v3", 30)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void deniedReadbackDoesNotFetchOrOfferFrames() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(10, 0, "video@v3", 20)), false));
        source.authorization = GrpcVideoSourceCapture.Authorization.DENIED;

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.DENIED);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void unknownReadbackDoesNotFetchOrOfferFrames() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(10, 0, "video@v3", 20)), false));
        source.authorization = GrpcVideoSourceCapture.Authorization.UNKNOWN;

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void initialReadbackFailureReturnsUnknownWithoutFetchingOrOfferingFrames() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(10, 0, "video@v3", 20)), false));
        source.throwReadbackCall = 1;

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(source.readbackCalls).isEqualTo(1);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void explicitRevocationHasADistinctDisposition() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(10, 0, "video@v3", 20)), false));
        source.authorization = GrpcVideoSourceCapture.Authorization.REVOKED;

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.REVOKED);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void revokeBetweenFramesStopsBeforeTheNextOffer() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(
                frame(10, 0, "video@v3", 20), frame(11, 1, "video@v3", 30)), false));
        source.denyReadbackCall = 3;

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.REVOKED);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void lostAckIsUnknownAndNotRetried() {
        FakePort port = new FakePort();
        port.offerResult = new CanonicalVideoStreamFramePort.Result(
                CanonicalVideoStreamFramePort.Disposition.OUTCOME_UNKNOWN, -1, "lost acknowledgement");
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(10, 0, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.OUTCOME_UNKNOWN);
        assertThat(port.offerCalls).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void expiredCanonicalLeaseStopsBeforeAcknowledgingOrRetryingFrame() {
        FakePort port = new FakePort();
        port.offerResult = new CanonicalVideoStreamFramePort.Result(
                CanonicalVideoStreamFramePort.Disposition.LEASE_EXPIRED, -1, "lease expired");
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(10, 0, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(result.lastSourceCursor()).isEqualTo(-1);
        assertThat(port.offerCalls).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
        assertThat(port.lastAck).isEqualTo(-1);
    }

    @Test
    void expiredCanonicalLeaseDuringEosKeepsLeaseExpiryDistinctFromUnknown() {
        FakePort port = new FakePort();
        port.eosResult = new CanonicalVideoStreamFramePort.Result(
                CanonicalVideoStreamFramePort.Disposition.LEASE_EXPIRED, -1, "lease expired");
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(), true));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(result.lastSourceCursor()).isEqualTo(-1);
        assertThat(port.offerCalls).isZero();
        assertThat(port.eosCalls).isEqualTo(1);
    }

    @Test
    void nullCanonicalOfferFeedbackIsUnknownAndNotRetried() {
        FakePort port = new FakePort();
        port.nullOfferFeedback = true;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(10, 0, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.OUTCOME_UNKNOWN);
        assertThat(port.offerCalls).isEqualTo(1);
    }

    @Test
    void eosUsesFreshReadbackAndCanonicalMarker() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(), true));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.EOS);
        assertThat(source.readbackCalls).isEqualTo(2);
        assertThat(port.eosCalls).isEqualTo(1);
    }

    @Test
    void changedCanonicalGenerationBeforeSourceReadDoesNotFetchSourceFrames() {
        FakePort port = new FakePort();
        port.changeGenerationOnBindingCall = 2;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(10, 0, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void changedCanonicalAckCursorBeforeSourceReadDoesNotFetchSourceFrames() {
        FakePort port = new FakePort();
        port.changeAckCursorOnBindingCall = 2;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(10, 0, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void expiredCanonicalLeaseBeforeSourceReadDoesNotFetchSourceFrames() {
        FakePort port = new FakePort();
        port.expireLeaseOnBindingCall = 2;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(10, 0, "video@v3", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void preReadAndEosLeaseChecksUseCanonicalClock() {
        FakePort port = new FakePort();
        port.canonicalNow = Instant.parse("2000-01-01T00:00:00Z");
        port.canonicalLeaseExpiry = port.canonicalNow.plusSeconds(30);
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(frame(10, 0, "video@v3", 20)), true));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.EOS);
        assertThat(source.batchReads).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
        assertThat(port.eosCalls).isEqualTo(1);
    }

    @Test
    void eosRequiresAcknowledgementOfTheExactNextMediaSequence() {
        FakePort port = new FakePort();
        port.eosResult = CanonicalVideoStreamFramePort.Result.acknowledged(1);
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(), true));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(port.eosCalls).isEqualTo(1);
    }

    @Test
    void expiredCanonicalLeaseAfterEosReadbackDoesNotDispatchEos() {
        FakePort port = new FakePort();
        port.expireLeaseOnBindingCall = 3;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(), true));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(source.readbackCalls).isEqualTo(2);
        assertThat(port.eosCalls).isZero();
    }

    @Test
    void sourceCaptureCannotResumeUnboundSessionAtHighestMediaSequence() {
        FakePort port = new FakePort();
        port.lastAck = VideoStreamSession.MAX_FRAME_SEQUENCE - 1L;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(
                frame(10, VideoStreamSession.MAX_FRAME_SEQUENCE, "video@v3", 20)), true));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
        assertThat(port.eosCalls).isZero();
    }

    @Test
    void exactSourceVersionMustMatchEveryFrame() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame(10, 0, "video@v4", 20)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void unknownSourcePtsRemainsUnknownEvenWhenLegacyTimestampMillisIsPresent() {
        FakePort port = new FakePort();
        var frame = new GrpcVideoSourceCapture.SourceFrame("video@v3", 10, 0, true, 987654L,
                VideoFrameTimebase.SourceTimestamp.unknown("SOURCE_PTS_NOT_SUPPLIED"), new byte[] {1});
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(frame), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.ACCEPTED);
        assertThat(port.offeredFrames.get(0).timestampMillis()).isEqualTo(987654L);
        assertThat(port.offeredFrames.get(0).presentationPts())
                .isEqualTo(VideoFrameTimebase.SourceTimestamp.unknown("SOURCE_PTS_NOT_SUPPLIED"));
    }

    @Test
    void knownPtsMustUseOneClockAndNondecreasingTicks() {
        FakePort port = new FakePort();
        var one = knownFrame(10, 0, 20);
        var two = knownFrame(11, 1, 19);
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(one, two), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void knownPtsClockChangeStopsBeforeOfferingTheChangedFrame() {
        FakePort port = new FakePort();
        var first = knownFrame(10, 0, 20);
        var changedClock = new GrpcVideoSourceCapture.SourceFrame("video@v3", 11, 1,
                false, 701L,
                VideoFrameTimebase.SourceTimestamp.known(21, 1, 90_000, "other-source-clock"),
                new byte[] {1});
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(first, changedClock), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isEqualTo(1);
        assertThat(result.lastSourceCursor()).isEqualTo(10);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void knownPtsTimebaseChangeStopsBeforeOfferingTheChangedFrame() {
        FakePort port = new FakePort();
        var first = knownFrame(10, 0, 20);
        var changedTimebase = new GrpcVideoSourceCapture.SourceFrame("video@v3", 11, 1,
                false, 701L,
                VideoFrameTimebase.SourceTimestamp.known(21, 1, 1_000, "source-clock"),
                new byte[] {1});
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(
                List.of(first, changedTimebase), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isEqualTo(1);
        assertThat(result.lastSourceCursor()).isEqualTo(10);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void backpressureStopsFurtherFrameOffers() {
        FakePort port = new FakePort();
        port.backpressured = true;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(
                frame(10, 0, "video@v3", 20), frame(11, 1, "video@v3", 30)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.BACKPRESSURED);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void unavailableBackpressureFeedbackStopsFurtherFrameOffers() {
        FakePort port = new FakePort();
        port.feedbackUnavailable = true;
        FakeSource source = new FakeSource(new GrpcVideoSourceCapture.Batch(List.of(
                frame(10, 0, "video@v3", 20), frame(11, 1, "video@v3", 30)), false));

        var result = new GrpcVideoSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcVideoSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    private static GrpcVideoSourceCapture.SourceFrame frame(long cursor, int sequence, String version, long pts) {
        return new GrpcVideoSourceCapture.SourceFrame(version, cursor, sequence, sequence == 0, 700L + sequence,
                VideoFrameTimebase.SourceTimestamp.known(pts, 1, 90_000, "source-clock"),
                new byte[] {(byte) sequence});
    }

    private static GrpcVideoSourceCapture.SourceFrame frameWithPayload(int sequence, byte[] payload) {
        return new GrpcVideoSourceCapture.SourceFrame("video@v3", 10 + sequence, sequence, sequence == 0,
                700L + sequence,
                VideoFrameTimebase.SourceTimestamp.known(20 + sequence, 1, 90_000, "source-clock"), payload);
    }

    private static GrpcVideoSourceCapture.SourceFrame knownFrame(long cursor, int sequence, long pts) {
        return frame(cursor, sequence, "video@v3", pts);
    }

    private static final class FakeSource implements GrpcVideoSourceCapture.AuthenticatedGrpcSource {
        private final GrpcVideoSourceCapture.Batch batch;
        private GrpcVideoSourceCapture.Authorization authorization = GrpcVideoSourceCapture.Authorization.AUTHORIZED;
        private int denyReadbackCall = -1;
        private int throwReadbackCall = -1;
        private int readbackCalls;
        private int batchReads;
        private GrpcVideoSourceCapture.Request lastRequest;
        private final List<Long> requestedSourceCursors = new ArrayList<>();
        private RuntimeException batchFailure;
        private GrpcVideoSourceCapture.Readback readbackOverride;
        private GrpcVideoSourceCapture.Batch batchOverride;

        private FakeSource(GrpcVideoSourceCapture.Batch batch) { this.batch = batch; }

        @Override public GrpcVideoSourceCapture.Readback readback(
                GrpcVideoSourceCapture.Request request, long cursor, long mediaSequence) {
            readbackCalls++;
            lastRequest = request;
            requestedSourceCursors.add(cursor);
            if (readbackCalls == throwReadbackCall) throw new IllegalStateException("readback unavailable");
            if (readbackOverride != null) return readbackOverride;
            var status = readbackCalls == denyReadbackCall ? GrpcVideoSourceCapture.Authorization.REVOKED : authorization;
            return new GrpcVideoSourceCapture.Readback(status,
                    status == GrpcVideoSourceCapture.Authorization.AUTHORIZED ? request.sourceVersion() : null,
                    cursor < 0 ? 10 : cursor, mediaSequence,
                    status == GrpcVideoSourceCapture.Authorization.AUTHORIZED && request.sourceRef() != null
                            ? request.streamId() : null,
                    status == GrpcVideoSourceCapture.Authorization.AUTHORIZED ? request.sourceRef() : null,
                    status == GrpcVideoSourceCapture.Authorization.AUTHORIZED ? request.sequenceStart() : 0,
                    status == GrpcVideoSourceCapture.Authorization.AUTHORIZED ? request.clockDomainRef() : null);
        }

        @Override public GrpcVideoSourceCapture.Batch readBatch(
                GrpcVideoSourceCapture.Request request, GrpcVideoSourceCapture.Readback readback,
                int maxFrames, long maxBytes) {
            batchReads++;
            assertThat(maxFrames).isEqualTo(GrpcVideoSourceCapture.MAX_BATCH_FRAMES);
            assertThat(maxBytes).isEqualTo(GrpcVideoSourceCapture.MAX_BATCH_BYTES);
            if (batchFailure != null) throw batchFailure;
            if (batchOverride != null) return batchOverride;
            return new GrpcVideoSourceCapture.Batch(batch.frames().stream().map(frame ->
                    boundFrame(frame, request.sourceRef() == null ? null : request.streamId(),
                            request.sourceRef(), request.sequenceStart(), request.clockDomainRef())).toList(),
                    batch.endOfStream());
        }
    }

    private static final class FakePort implements CanonicalVideoStreamFramePort {
        private final List<Integer> offeredSequences = new ArrayList<>();
        private final List<VideoStreamSession.DecodedFrame> offeredFrames = new ArrayList<>();
        private long lastAck = -1;
        private String sourceVersion;
        private Long sourceCursor;
        private long sequenceStart = SEQUENCE_START;
        private Instant canonicalNow = Instant.now();
        private Instant canonicalLeaseExpiry = Instant.now().plusSeconds(30);
        private int offerCalls;
        private int eosCalls;
        private int bindingCalls;
        private int changeGenerationOnBindingCall = -1;
        private int changeAckCursorOnBindingCall = -1;
        private int expireLeaseOnBindingCall = -1;
        private boolean backpressured;
        private boolean feedbackUnavailable;
        private boolean nullOfferFeedback;
        private Result offerResult;
        private Result eosResult;

        @Override public Optional<Binding> currentBinding(String tenantId, String streamId, String principalId) {
            bindingCalls++;
            long generation = bindingCalls == changeGenerationOnBindingCall ? 2 : 1;
            long acknowledged = bindingCalls == changeAckCursorOnBindingCall ? lastAck + 1 : lastAck;
            Instant leaseExpiry = bindingCalls == expireLeaseOnBindingCall
                    ? Instant.EPOCH : canonicalLeaseExpiry;
            return Optional.of(new Binding(streamId, tenantId, principalId, "purpose-1", generation, 1, acknowledged,
                    leaseExpiry, sourceVersion, sourceCursor, null,
                    SOURCE_REF, sequenceStart, CLOCK_DOMAIN_REF));
        }

        @Override public boolean isLeaseCurrent(Binding binding) {
            return binding != null && binding.leaseExpiresAt().isAfter(canonicalNow);
        }

        @Override public Result offer(Binding expected, VideoStreamSession.DecodedFrame frame) {
            offerCalls++;
            offeredSequences.add(frame.sequenceNumber());
            offeredFrames.add(frame);
            if (offerResult != null) return offerResult;
            lastAck = frame.sequenceNumber();
            if (frame.sourceVersion() != null) {
                sourceVersion = frame.sourceVersion();
                sourceCursor = frame.sourceCursor();
            }
            return Result.acknowledged(lastAck);
        }

        @Override public OfferFeedback offerWithFeedback(Binding expected, VideoStreamSession.DecodedFrame frame) {
            Result result = offer(expected, frame);
            if (nullOfferFeedback) return null;
            if (feedbackUnavailable) return OfferFeedback.unavailable(result);
            return new OfferFeedback(result, 0, backpressured, true);
        }

        @Override public OfferFeedback endOfStreamWithFeedback(Binding expected) {
            eosCalls++;
            Result result = eosResult == null
                    ? Result.acknowledged(expected.lastAcknowledgedSequence() + 1) : eosResult;
            return OfferFeedback.unavailable(result);
        }
    }
}
