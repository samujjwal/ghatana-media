package com.ghatana.audio.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GrpcAudioSourceCaptureTest {
    private static final String SOURCE_REF = "capture://camera-7/stream@v4";
    private static final long SEQUENCE_START = 0;
    private static final String CLOCK_DOMAIN_REF = "camera-clock-v3";
    private static final GrpcAudioSourceCapture.Request REQUEST = new GrpcAudioSourceCapture.Request(
            "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7",
            SOURCE_REF, SEQUENCE_START, CLOCK_DOMAIN_REF);

    @Test
    void requestRejectsUnicodeEdgeSpaceAroundExactSourceVersion() {
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "\u00a0source@v7"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceVersion must be present and canonical");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7\u00a0"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceVersion must be present and canonical");
    }

    @Test
    void requestRejectsNonOpaqueOrOverlengthIdsAndOverlengthVersionRefs() {
        String overlengthId = "a".repeat(129);
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                overlengthId, "stream-1", "principal-1", "purpose-1", "source@v7"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tenantId");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "bad/id", "principal-1", "purpose-1", "source@v7"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("streamId");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "bad id", "purpose-1", "source@v7"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("principalId");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "v".repeat(385)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sourceVersion");
    }

    @Test
    void requestRejectsInvalidSourceIdentitySequenceAndClockBindings() {
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7",
                " capture://camera-7/stream@v4", 0, CLOCK_DOMAIN_REF))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("source identity");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7", null, 1, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sequence start");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7", SOURCE_REF, 0, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("clock binding");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7",
                SOURCE_REF, 0, "bad clock"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("clock binding");
    }

    @Test
    void exactSourceTupleIsPassedToReadbackAndSupportsPersistedNonzeroSequenceStart() {
        FakePort port = new FakePort();
        port.sequenceStart = 7;
        port.lastAck = 6;
        GrpcAudioSourceCapture.Request request = new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7",
                SOURCE_REF, 7, CLOCK_DOMAIN_REF);
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(request, 10, 7, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(request);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
        assertThat(port.offeredSequences).containsExactly(7);
        assertThat(source.lastRequest).isSameAs(request);
        assertThat(source.lastRequest.sourceVersion()).isEqualTo("source@v7");
        assertThat(source.lastRequest.sourceRef()).isEqualTo(SOURCE_REF);
        assertThat(source.lastRequest.sequenceStart()).isEqualTo(7);
        assertThat(source.lastRequest.clockDomainRef()).isEqualTo(CLOCK_DOMAIN_REF);
    }

    @Test
    void mismatchedSourceTupleIsRejectedBeforeReadbackBatchOrFrameOffer() {
        List<GrpcAudioSourceCapture.Request> mismatches = List.of(
                new GrpcAudioSourceCapture.Request("tenant-1", "stream-1", "principal-1", "purpose-1",
                        "source@v7", "capture://other-camera/stream@v4", SEQUENCE_START, CLOCK_DOMAIN_REF),
                new GrpcAudioSourceCapture.Request("tenant-1", "stream-1", "principal-1", "purpose-1",
                        "source@v7", SOURCE_REF, 1, CLOCK_DOMAIN_REF),
                new GrpcAudioSourceCapture.Request("tenant-1", "stream-1", "principal-1", "purpose-1",
                        "source@v7", SOURCE_REF, SEQUENCE_START, "other-camera-clock"));

        for (GrpcAudioSourceCapture.Request request : mismatches) {
            FakePort port = new FakePort();
            FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                    List.of(frame(10, 0, "source@v7")), false));
            var result = new GrpcAudioSourceCapture(port, source).capture(request);
            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.NOT_ADMITTED);
            assertThat(source.readbackCalls).isZero();
            assertThat(source.batchReads).isZero();
            assertThat(port.offeredSequences).isEmpty();
        }
    }

    @Test
    void authorizedReadbackMustEchoExactSessionSourceAndClockBeforeBatchRead() {
        FakePort port = new FakePort();
        AtomicInteger batchReads = new AtomicInteger();
        GrpcAudioSourceCapture.AuthenticatedGrpcSource source = new GrpcAudioSourceCapture.AuthenticatedGrpcSource() {
            @Override public GrpcAudioSourceCapture.Readback readback(
                    GrpcAudioSourceCapture.Request request, long cursor, long mediaSequence) {
                return new GrpcAudioSourceCapture.Readback(
                        GrpcAudioSourceCapture.Authorization.AUTHORIZED, request.sourceVersion(),
                        cursor < 0 ? 10 : cursor, mediaSequence, request.streamId(), request.sourceRef(),
                        request.sequenceStart(), "another-camera-clock");
            }
            @Override public GrpcAudioSourceCapture.Batch readBatch(
                    GrpcAudioSourceCapture.Request request, GrpcAudioSourceCapture.Readback readback,
                    int maxFrames, long maxBytes) {
                batchReads.incrementAndGet();
                return new GrpcAudioSourceCapture.Batch(List.of(frame(10, 0, "source@v7")), false);
            }
        };

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(batchReads).hasValue(0);
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void sourceFrameMustEchoExactCaptureSessionSourceAndClockBeforeOffer() {
        FakePort port = new FakePort();
        GrpcAudioSourceCapture.SourceFrame mismatched = new GrpcAudioSourceCapture.SourceFrame(
                "source@v7", 10, 0, 1234L, new byte[] {1}, "stream-1", SOURCE_REF,
                SEQUENCE_START, "another-camera-clock");
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(mismatched), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void legacyUnboundCaptureRemainsUnboundAndDoesNotInventSourceClock() {
        GrpcAudioSourceCapture.Request request = new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", "purpose-1", "source@v7");
        FakePort port = new FakePort();
        port.sourceRef = null;
        port.clockDomainRef = null;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(request, 10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(request);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
        assertThat(source.lastRequest.clockDomainRef()).isNull();
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void trustedReadbackAndSourceFrameRejectOverlengthSourceVersion() {
        String overlengthVersion = "v".repeat(385);
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Readback(
                GrpcAudioSourceCapture.Authorization.AUTHORIZED, overlengthVersion, 0, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sourceVersion");
        assertThatThrownBy(() -> frame(0, 0, overlengthVersion))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("sourceVersion");
    }

    @Test
    void versionReferenceLengthUsesUnicodeCodePoints() {
        String maxCodePoints = "\uD83D\uDE00".repeat(384);
        assertThat(new GrpcAudioSourceCapture.Request(
                "tenant-1", "stream-1", "principal-1", maxCodePoints, maxCodePoints))
                .isNotNull();
    }

    @Test
    void resultRejectsAcknowledgementCountsOutsideOneBatchAndCursorMismatch() {
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Result(
                GrpcAudioSourceCapture.Disposition.ACCEPTED,
                GrpcAudioSourceCapture.MAX_BATCH_FRAMES + 1, 0, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid capture result");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Result(
                GrpcAudioSourceCapture.Disposition.UNKNOWN, 0, 10, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid capture result");
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Result(
                GrpcAudioSourceCapture.Disposition.UNKNOWN, 1, -1, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid capture result");
    }

    @Test
    void readbackRejectsMediaSequenceOutsideCanonicalFrameRange() {
        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Readback(
                GrpcAudioSourceCapture.Authorization.AUTHORIZED, "source@v7", 10,
                (long) AudioStreamSession.MAX_FRAME_SEQUENCE_NUMBER + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("source cursor or Media sequence is outside the supported range");
    }

    @Test
    void batchRejectsUnderreportedFrameListBeforeTraversingPastItsBound() {
        GrpcAudioSourceCapture.SourceFrame sourceFrame = frame(10, 0, "source@v7");
        List<GrpcAudioSourceCapture.SourceFrame> actualFrames = new ArrayList<>(
                java.util.Collections.nCopies(GrpcAudioSourceCapture.MAX_BATCH_FRAMES + 1, sourceFrame));
        AtomicInteger consumed = new AtomicInteger();
        List<GrpcAudioSourceCapture.SourceFrame> underreported = new AbstractList<>() {
            @Override public GrpcAudioSourceCapture.SourceFrame get(int index) { return actualFrames.get(index); }
            @Override public int size() { return 1; }
            @Override public Iterator<GrpcAudioSourceCapture.SourceFrame> iterator() {
                Iterator<GrpcAudioSourceCapture.SourceFrame> delegate = actualFrames.iterator();
                return new Iterator<>() {
                    @Override public boolean hasNext() { return delegate.hasNext(); }
                    @Override public GrpcAudioSourceCapture.SourceFrame next() {
                        consumed.incrementAndGet();
                        return delegate.next();
                    }
                };
            }
        };

        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Batch(underreported, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("audio source batch exceeds the frame bound");
        assertThat(consumed).hasValue(GrpcAudioSourceCapture.MAX_BATCH_FRAMES);
    }

    @Test
    void batchRejectsAggregateByteOverflowBeforeReadingLaterFrames() {
        GrpcAudioSourceCapture.SourceFrame first = new GrpcAudioSourceCapture.SourceFrame(
                "source@v7", 10, 0, 1234L, new byte[Math.toIntExact(GrpcAudioSourceCapture.MAX_BATCH_BYTES - 1)]);
        GrpcAudioSourceCapture.SourceFrame overBudget = new GrpcAudioSourceCapture.SourceFrame(
                "source@v7", 11, 1, 1235L, new byte[] {1, 2});
        GrpcAudioSourceCapture.SourceFrame sentinel = frame(12, 2, "source@v7");
        List<GrpcAudioSourceCapture.SourceFrame> actualFrames = List.of(first, overBudget, sentinel);
        AtomicInteger consumed = new AtomicInteger();
        List<GrpcAudioSourceCapture.SourceFrame> underreported = new AbstractList<>() {
            @Override public GrpcAudioSourceCapture.SourceFrame get(int index) { return actualFrames.get(index); }
            @Override public int size() { return 1; }
            @Override public Iterator<GrpcAudioSourceCapture.SourceFrame> iterator() {
                Iterator<GrpcAudioSourceCapture.SourceFrame> delegate = actualFrames.iterator();
                return new Iterator<>() {
                    @Override public boolean hasNext() { return delegate.hasNext(); }
                    @Override public GrpcAudioSourceCapture.SourceFrame next() {
                        consumed.incrementAndGet();
                        return delegate.next();
                    }
                };
            }
        };

        assertThatThrownBy(() -> new GrpcAudioSourceCapture.Batch(underreported, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("audio source batch exceeds the byte bound");
        assertThat(consumed).hasValue(2);
    }

    @Test
    void reordersWithinBoundAndUsesCanonicalPortAsOnlyWriter() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(
                frame(11, 1, "source@v7"), frame(10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
        assertThat(port.offeredSequences).containsExactly(0, 1);
        assertThat(port.offeredFrames).extracting(AudioStreamSession.DecodedFrame::sourceVersion)
                .containsExactly("source@v7", "source@v7");
        assertThat(port.offeredFrames).extracting(AudioStreamSession.DecodedFrame::sourceCursor)
                .containsExactly(10L, 11L);
        assertThat(result.acknowledgedFrames()).isEqualTo(2);
    }

    @Test
    void sourceFramePayloadCannotBeMutatedThroughInputOrAccessorArrays() {
        byte[] transportBytes = new byte[] {0, (byte) 0xff, 0x23, (byte) 0x80, 0x7f};
        byte[] expectedBytes = transportBytes.clone();
        var sourceFrame = new GrpcAudioSourceCapture.SourceFrame(
                "source@v7", 10, 0, 1234L, transportBytes, REQUEST.streamId(), SOURCE_REF,
                SEQUENCE_START, CLOCK_DOMAIN_REF);
        java.util.Arrays.fill(transportBytes, (byte) 0);
        byte[] exposedSourcePayload = sourceFrame.payload();
        java.util.Arrays.fill(exposedSourcePayload, (byte) 1);
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(sourceFrame), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
        assertThat(port.offeredFrames).singleElement()
                .satisfies(delivered -> assertThat(delivered.payload()).containsExactly(expectedBytes));
    }

    @Test
    void reconnectStartsAtDurableNextSourceCursorAndRejectsUnboundLegacyAck() {
        FakePort bound = new FakePort();
        bound.lastAck = 4;
        bound.sourceVersion = "source@v7";
        bound.sourceCursor = 19L;
        FakeSource next = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(20, 5, "source@v7")), false));

        var resumed = new GrpcAudioSourceCapture(bound, next).capture(REQUEST);

        assertThat(resumed.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.ACCEPTED);
        assertThat(next.requestedSourceCursors).containsExactly(20L, 20L);
        assertThat(bound.offeredFrames).singleElement().satisfies(frame -> {
            assertThat(frame.sourceVersion()).isEqualTo("source@v7");
            assertThat(frame.sourceCursor()).isEqualTo(20L);
        });

        FakePort unbound = new FakePort();
        unbound.lastAck = 4;
        FakeSource unavailable = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(20, 5, "source@v7")), false));
        var blocked = new GrpcAudioSourceCapture(unbound, unavailable).capture(REQUEST);
        assertThat(blocked.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(unavailable.batchReads).isZero();
        assertThat(unbound.offeredSequences).isEmpty();
    }

    @Test
    void sourceVersionMismatchAndCursorExhaustionDoNotReadOrOfferFrames() {
        FakePort changedVersion = new FakePort();
        changedVersion.lastAck = 3;
        changedVersion.sourceVersion = "source@v6";
        changedVersion.sourceCursor = 8L;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(9, 4, "source@v7")), false));

        var mismatch = new GrpcAudioSourceCapture(changedVersion, source).capture(REQUEST);

        assertThat(mismatch.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(source.readbackCalls).isZero();
        assertThat(source.batchReads).isZero();

        FakePort exhausted = new FakePort();
        exhausted.lastAck = 2;
        exhausted.sourceVersion = "source@v7";
        exhausted.sourceCursor = Long.MAX_VALUE - 1;
        FakeSource noRead = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(3, 3, "source@v7")), false));
        var exhaustedResult = new GrpcAudioSourceCapture(exhausted, noRead).capture(REQUEST);
        assertThat(exhaustedResult.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(noRead.readbackCalls).isZero();
        assertThat(exhausted.offeredSequences).isEmpty();
    }

    @Test
    void gapDoesNotWriteFramesPastTheMissingCursor() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(11, 1, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.GAP);
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void staleSequenceWithCursorAtOrAfterAdmissionIsRejectedBeforeOffer() {
        FakePort port = new FakePort();
        port.lastAck = 0;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(
                frame(11, 0, "source@v7"), frame(10, 1, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void unknownAndDeniedInitialReadbackReturnNoFramesAndDoNotFetchSourceBatch() {
        for (var decision : List.of(GrpcAudioSourceCapture.Authorization.UNKNOWN,
                GrpcAudioSourceCapture.Authorization.DENIED, GrpcAudioSourceCapture.Authorization.REVOKED)) {
            FakePort port = new FakePort();
            FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(10, 0, "source@v7")), false));
            source.authorization = decision;

            var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

            var expected = switch (decision) {
                case UNKNOWN -> GrpcAudioSourceCapture.Disposition.UNKNOWN;
                case DENIED -> GrpcAudioSourceCapture.Disposition.DENIED;
                case REVOKED -> GrpcAudioSourceCapture.Disposition.REVOKED;
                case AUTHORIZED -> throw new AssertionError("test case must not be authorized");
            };
            assertThat(result.disposition()).isEqualTo(expected);
            assertThat(source.batchReads).isZero();
            assertThat(port.offeredSequences).isEmpty();
        }
    }

    @Test
    void revocationBetweenFramesStopsBeforeTheNextCanonicalOffer() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(
                frame(10, 0, "source@v7"), frame(11, 1, "source@v7")), false));
        source.denyReadbackCall = 3; // initial readback, frame 0, then before frame 1

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.REVOKED);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void lostCanonicalAckIsUnknownAndNeverBlindlyReplayed() {
        FakePort port = new FakePort();
        port.offerResult = new CanonicalStreamFramePort.Result(
                CanonicalStreamFramePort.Disposition.OUTCOME_UNKNOWN, -1, "transport lost");
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN);
        assertThat(port.offerCalls).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void expiredCanonicalLeaseStopsBeforeAcknowledgingOrRetryingFrame() {
        FakePort port = new FakePort();
        port.offerResult = new CanonicalStreamFramePort.Result(
                CanonicalStreamFramePort.Disposition.LEASE_EXPIRED, -1, "lease expired");
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(result.lastSourceCursor()).isEqualTo(-1);
        assertThat(port.offerCalls).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
        assertThat(port.lastAck).isEqualTo(-1);
    }

    @Test
    void expiredCanonicalLeaseDuringEosKeepsLeaseExpiryDistinctFromUnknown() {
        FakePort port = new FakePort();
        port.eosResult = new CanonicalStreamFramePort.Result(
                CanonicalStreamFramePort.Disposition.LEASE_EXPIRED, -1, "lease expired");
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(), true));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(result.lastSourceCursor()).isEqualTo(-1);
        assertThat(port.offerCalls).isZero();
        assertThat(port.eosCalls).isEqualTo(1);
    }

    @Test
    void initialReadbackOutageReturnsUnknownWithoutThrowingOrFetchingFrames() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(10, 0, "source@v7")), false));
        source.throwReadbackCall = 1;

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void unavailableSourceBatchReturnsUnknownWithoutOfferingFrames() {
        for (boolean throwOnBatchRead : List.of(false, true)) {
            FakePort port = new FakePort();
            FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                    List.of(frame(10, 0, "source@v7")), false));
            source.nullBatch = !throwOnBatchRead;
            source.throwBatchRead = throwOnBatchRead;

            var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

            assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
            assertThat(result.acknowledgedFrames()).isZero();
            assertThat(source.batchReads).isEqualTo(1);
            assertThat(port.offerCalls).isZero();
            assertThat(port.offeredSequences).isEmpty();
        }
    }

    @Test
    void changedCanonicalGenerationBeforeSourceReadDoesNotFetchSourceFrames() {
        FakePort port = new FakePort();
        port.changeGenerationOnBindingCall = 2;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void expiredCanonicalLeaseBeforeSourceReadDoesNotFetchSourceFrames() {
        FakePort port = new FakePort();
        port.expireLeaseOnBindingCall = 2;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void preReadAndEosLeaseChecksUseCanonicalClock() {
        FakePort port = new FakePort();
        port.canonicalNow = Instant.parse("2000-01-01T00:00:00Z");
        port.canonicalLeaseExpiry = port.canonicalNow.plusSeconds(30);
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(10, 0, "source@v7")), true));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.EOS);
        assertThat(source.batchReads).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
        assertThat(port.eosCalls).isEqualTo(1);
    }

    @Test
    void changedCanonicalCursorBeforeSourceReadDoesNotFetchSourceFrames() {
        FakePort port = new FakePort();
        port.changeAckOnBindingCall = 2;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(
                List.of(frame(10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void nullCanonicalOfferFeedbackIsOutcomeUnknownAndNotRetried() {
        FakePort port = new FakePort();
        port.nullOfferFeedback = true;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(10, 0, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.OUTCOME_UNKNOWN);
        assertThat(port.offerCalls).isEqualTo(1);
    }

    @Test
    void eosUsesCanonicalEosMarkerAfterFreshAuthorizationReadback() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(), true));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.EOS);
        assertThat(source.readbackCalls).isEqualTo(2);
        assertThat(port.eosCalls).isEqualTo(1);
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void eosRequiresAcknowledgementOfTheExactNextMediaSequence() {
        FakePort port = new FakePort();
        port.eosResult = CanonicalStreamFramePort.Result.acknowledged(1);
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(), true));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(port.eosCalls).isEqualTo(1);
    }

    @Test
    void expiredCanonicalLeaseAfterEosReadbackDoesNotDispatchEos() {
        FakePort port = new FakePort();
        port.expireLeaseOnBindingCall = 3;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(), true));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.LEASE_EXPIRED);
        assertThat(source.readbackCalls).isEqualTo(2);
        assertThat(port.eosCalls).isZero();
    }

    @Test
    void sourceCaptureCannotResumeUnboundSessionAtHighestMediaSequence() {
        FakePort port = new FakePort();
        port.lastAck = AudioStreamSession.MAX_FRAME_SEQUENCE_NUMBER - 1L;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(
                frame(10, AudioStreamSession.MAX_FRAME_SEQUENCE_NUMBER, "source@v7")), true));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isZero();
        assertThat(source.batchReads).isZero();
        assertThat(port.offeredSequences).isEmpty();
        assertThat(port.eosCalls).isZero();
    }

    @Test
    void exactSourceVersionIsRequiredForEveryFrame() {
        FakePort port = new FakePort();
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(frame(10, 0, "source@v8")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(port.offeredSequences).isEmpty();
    }

    @Test
    void boundedBackpressureStopsTheBatchAfterAcknowledgedFrame() {
        FakePort port = new FakePort();
        port.backpressured = true;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(
                frame(10, 0, "source@v7"), frame(11, 1, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.BACKPRESSURED);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    @Test
    void unavailableBackpressureFeedbackStopsFurtherFrameOffers() {
        FakePort port = new FakePort();
        port.feedbackUnavailable = true;
        FakeSource source = new FakeSource(new GrpcAudioSourceCapture.Batch(List.of(
                frame(10, 0, "source@v7"), frame(11, 1, "source@v7")), false));

        var result = new GrpcAudioSourceCapture(port, source).capture(REQUEST);

        assertThat(result.disposition()).isEqualTo(GrpcAudioSourceCapture.Disposition.UNKNOWN);
        assertThat(result.acknowledgedFrames()).isEqualTo(1);
        assertThat(port.offeredSequences).containsExactly(0);
    }

    private static GrpcAudioSourceCapture.SourceFrame frame(long cursor, int sequence, String version) {
        return new GrpcAudioSourceCapture.SourceFrame(version, cursor, sequence, 1234L,
                new byte[] {(byte) sequence}, REQUEST.streamId(), SOURCE_REF, SEQUENCE_START, CLOCK_DOMAIN_REF);
    }

    private static GrpcAudioSourceCapture.SourceFrame frame(
            GrpcAudioSourceCapture.Request request, long cursor, int sequence, String version) {
        return new GrpcAudioSourceCapture.SourceFrame(version, cursor, sequence, 1234L,
                new byte[] {(byte) sequence}, request.sourceRef() == null ? null : request.streamId(),
                request.sourceRef(), request.sequenceStart(), request.clockDomainRef());
    }

    private static final class FakeSource implements GrpcAudioSourceCapture.AuthenticatedGrpcSource {
        private final GrpcAudioSourceCapture.Batch batch;
        private GrpcAudioSourceCapture.Authorization authorization = GrpcAudioSourceCapture.Authorization.AUTHORIZED;
        private int denyReadbackCall = -1;
        private int throwReadbackCall = -1;
        private boolean nullBatch;
        private boolean throwBatchRead;
        private int readbackCalls;
        private int batchReads;
        private GrpcAudioSourceCapture.Request lastRequest;
        private final List<Long> requestedSourceCursors = new ArrayList<>();

        private FakeSource(GrpcAudioSourceCapture.Batch batch) { this.batch = batch; }

        @Override public GrpcAudioSourceCapture.Readback readback(
                GrpcAudioSourceCapture.Request request, long cursor, long mediaSequence) {
            readbackCalls++;
            lastRequest = request;
            requestedSourceCursors.add(cursor);
            if (readbackCalls == throwReadbackCall) throw new IllegalStateException("readback unavailable");
            var status = readbackCalls == denyReadbackCall ? GrpcAudioSourceCapture.Authorization.REVOKED : authorization;
            return new GrpcAudioSourceCapture.Readback(status,
                    status == GrpcAudioSourceCapture.Authorization.AUTHORIZED ? request.sourceVersion() : null,
                    cursor < 0 ? 10 : cursor, mediaSequence,
                    status == GrpcAudioSourceCapture.Authorization.AUTHORIZED && request.sourceRef() != null
                            ? request.streamId() : null,
                    status == GrpcAudioSourceCapture.Authorization.AUTHORIZED ? request.sourceRef() : null,
                    status == GrpcAudioSourceCapture.Authorization.AUTHORIZED ? request.sequenceStart() : 0,
                    status == GrpcAudioSourceCapture.Authorization.AUTHORIZED ? request.clockDomainRef() : null);
        }

        @Override public GrpcAudioSourceCapture.Batch readBatch(
                GrpcAudioSourceCapture.Request request, GrpcAudioSourceCapture.Readback readback,
                int maxFrames, long maxBytes) {
            batchReads++;
            assertThat(maxFrames).isEqualTo(GrpcAudioSourceCapture.MAX_BATCH_FRAMES);
            assertThat(maxBytes).isEqualTo(GrpcAudioSourceCapture.MAX_BATCH_BYTES);
            if (throwBatchRead) throw new IllegalStateException("source batch unavailable");
            if (nullBatch) return null;
            return batch;
        }
    }

    private static final class FakePort implements CanonicalStreamFramePort {
        private final List<Integer> offeredSequences = new java.util.ArrayList<>();
        private final List<AudioStreamSession.DecodedFrame> offeredFrames = new java.util.ArrayList<>();
        private long lastAck = -1;
        private String sourceVersion;
        private Long sourceCursor;
        private long sequenceStart = SEQUENCE_START;
        private String sourceRef = SOURCE_REF;
        private String clockDomainRef = CLOCK_DOMAIN_REF;
        private Instant canonicalNow = Instant.now();
        private Instant canonicalLeaseExpiry = Instant.now().plusSeconds(30);
        private int offerCalls;
        private int eosCalls;
        private int bindingCalls;
        private int changeGenerationOnBindingCall = -1;
        private int changeAckOnBindingCall = -1;
        private int expireLeaseOnBindingCall = -1;
        private boolean backpressured;
        private boolean feedbackUnavailable;
        private boolean nullOfferFeedback;
        private Result offerResult;
        private Result eosResult;

        @Override public Optional<Binding> currentBinding(String tenantId, String streamId, String principalId) {
            bindingCalls++;
            long generation = bindingCalls == changeGenerationOnBindingCall ? 2 : 1;
            long acknowledgedSequence = bindingCalls == changeAckOnBindingCall ? 0 : lastAck;
            Instant leaseExpiry = bindingCalls == expireLeaseOnBindingCall
                    ? Instant.EPOCH : canonicalLeaseExpiry;
            return Optional.of(new Binding(streamId, tenantId, principalId, "purpose-1", generation, 1,
                    acknowledgedSequence, leaseExpiry, sourceVersion, sourceCursor,
                    sourceRef, sequenceStart, clockDomainRef));
        }

        @Override public boolean isLeaseCurrent(Binding binding) {
            return binding != null && binding.leaseExpiresAt().isAfter(canonicalNow);
        }

        @Override public Result offer(Binding expected, AudioStreamSession.DecodedFrame frame) {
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

        @Override public OfferFeedback offerWithFeedback(Binding expected, AudioStreamSession.DecodedFrame frame) {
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
