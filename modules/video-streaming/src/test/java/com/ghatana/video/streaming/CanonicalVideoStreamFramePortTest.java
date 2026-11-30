package com.ghatana.video.streaming;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CanonicalVideoStreamFramePortTest {

    @Test
    void missingCanonicalAdapterFailsClosedWithoutAnAcknowledgement() {
        CanonicalVideoStreamFramePort port = CanonicalVideoStreamFramePort.notAdmitted(
                "purpose-bound canonical stream session is unavailable");
        VideoStreamSession helper = new VideoStreamSession();
        VideoStreamSession.DecodedFrame decodedHelperFrame = helper.decodeFrame(
                helper.encodeFrame(0, true, 10L, new byte[] {1}));

        // A local decode is not a canonical session binding or durable ACK.
        assertThat(port.currentBinding("tenant-1", "stream-1", "principal-1")).isEmpty();
        assertThat(port.offer(binding(), decodedHelperFrame))
                .isEqualTo(CanonicalVideoStreamFramePort.Result.notAdmitted(
                        "purpose-bound canonical stream session is unavailable"));
        assertThat(port.offerWithFeedback(binding(), decodedHelperFrame))
                .satisfies(feedback -> {
                    assertThat(feedback.result()).isEqualTo(CanonicalVideoStreamFramePort.Result.notAdmitted(
                            "purpose-bound canonical stream session is unavailable"));
                    assertThat(feedback.feedbackAvailable()).isFalse();
                });
        assertThat(port.endOfStreamWithFeedback(binding()).result().disposition())
                .isEqualTo(CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED);
    }

    @Test
    void legacyAdapterCannotAcknowledgeFrameWhileIgnoringItsSourcePosition() {
        AtomicInteger legacyOffers = new AtomicInteger();
        CanonicalVideoStreamFramePort legacy = new CanonicalVideoStreamFramePort() {
            @Override public Optional<Binding> currentBinding(String tenantId, String streamId, String principalId) {
                return Optional.of(binding());
            }
            @Override public Result offer(Binding expected, VideoStreamSession.DecodedFrame frame) {
                legacyOffers.incrementAndGet();
                return Result.acknowledged(frame.sequenceNumber());
            }
        };

        CanonicalVideoStreamFramePort.OfferFeedback result = legacy.offerWithFeedback(binding(),
                new VideoStreamSession.DecodedFrame(0, true, 1L, new byte[] {1}, "video@v3", 10L));

        assertThat(result.result().disposition()).isEqualTo(CanonicalVideoStreamFramePort.Disposition.NOT_ADMITTED);
        assertThat(legacyOffers).hasValue(0);
    }

    @Test
    void bindingRequiresTrustedIdentityDurableCursorAndLease() {
        Instant expiry = Instant.parse("2026-11-05T20:00:00Z");
        CanonicalVideoStreamFramePort.Binding binding = new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", "purpose-1", 2, 7, 4, expiry);
        assertThat(binding.lastAcknowledgedSequence()).isEqualTo(4);
        assertThat(binding.sessionRevision()).isEqualTo(2);
        assertThat(binding.storeVersion()).isEqualTo(7);
        assertThat(binding.leaseExpiresAt()).isEqualTo(expiry);

        assertThatThrownBy(() -> new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", " ", 1, 1, -1, expiry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", "purpose-1", 0, 1, -1, expiry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("revision or ACK cursor");
        assertThatThrownBy(() -> new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", "purpose-1", 1, 1,
                (long) VideoStreamSession.MAX_FRAME_SEQUENCE + 1, expiry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("revision or ACK cursor");

        CanonicalVideoStreamFramePort.Binding sourceBound = new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", "purpose-1", 1, 1, 6, expiry,
                null, null, null, "capture://camera-7/stream@v4", 7, "camera-clock-v3");
        assertThat(sourceBound.sourceRef()).isEqualTo("capture://camera-7/stream@v4");
        assertThat(sourceBound.sequenceStart()).isEqualTo(7);
        assertThat(sourceBound.clockDomainRef()).isEqualTo("camera-clock-v3");
        assertThatThrownBy(() -> new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", "purpose-1", 1, 1, 5, expiry,
                null, null, null, "capture://camera-7/stream@v4", 7, "camera-clock-v3"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("precedes sequenceStart");
        assertThatThrownBy(() -> new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", "purpose-1", 1, 1, 6, expiry,
                null, null, null, "capture://camera-7/stream@v4", 7, "bad clock"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clock binding");
    }

    @Test
    void bindingRejectsUnicodeEdgeSpacesInEveryIdentityField() {
        String nbsp = "\u00a0";
        for (int paddedField = 0; paddedField < 4; paddedField++) {
            for (String padding : new String[]{nbsp, nbsp + "value", "value" + nbsp}) {
                String streamId = paddedField == 0 ? padding : "stream-1";
                String tenantId = paddedField == 1 ? padding : "tenant-1";
                String principalId = paddedField == 2 ? padding : "principal-1";
                String purposeRef = paddedField == 3 ? padding : "purpose-1";

                assertThatThrownBy(() -> new CanonicalVideoStreamFramePort.Binding(
                        streamId, tenantId, principalId, purposeRef, 1, 1, -1,
                        Instant.parse("2026-11-05T20:00:00Z")))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("surrounding whitespace");
            }
        }
    }

    @Test
    void acknowledgementsCannotExceedSupportedFrameSequenceRange() {
        assertThat(CanonicalVideoStreamFramePort.Result.acknowledged(
                VideoStreamSession.MAX_FRAME_SEQUENCE).acknowledgedSequence())
                .isEqualTo(VideoStreamSession.MAX_FRAME_SEQUENCE);
        assertThatThrownBy(() -> CanonicalVideoStreamFramePort.Result.acknowledged(
                (long) VideoStreamSession.MAX_FRAME_SEQUENCE + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("supported range");
        assertThatThrownBy(() -> new CanonicalVideoStreamFramePort.Result(
                CanonicalVideoStreamFramePort.Disposition.LEASE_EXPIRED, 0, "expired"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-ACK");
    }

    private static CanonicalVideoStreamFramePort.Binding binding() {
        return new CanonicalVideoStreamFramePort.Binding(
                "stream-1", "tenant-1", "principal-1", "purpose-1", 1, 1, -1,
                Instant.parse("2026-11-05T20:00:00Z"));
    }
}
