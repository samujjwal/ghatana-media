package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptionContracts.CaptionVersionSnapshot;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Private recorder WebVTT preparation. Registration and current owner authorization remain separate. */
final class MediaRecorderCaptionSource {
    private MediaRecorderCaptionSource() { }

    record Candidate(CaptionVersionSnapshot caption, CaptureFinalizationReceipt capture,
                     MediaCanonicalJobSubmitRequest.ProjectRevisionRef target, byte[] bytes, String sha256) {
        Candidate { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }

        Map<String, Object> registrationLineage() {
            return Map.of("captionVersionId", caption.captionVersionId(),
                    "captionRegistrationReceiptRef", caption.registrationReceiptId(),
                    "captureFinalizationReceiptRef", capture.receiptRef(),
                    "sourceArtifactVersionRef", capture.exactArtifactVersionRef().canonicalRef(),
                    "sourceSha256", capture.attempt().encodedOutput().contentSha256(),
                    "encodedClock", Map.of("clockId", caption.sourceClockId(),
                            "ticksPerSecond", caption.ticksPerSecond(), "durationTicks", caption.sourceDurationTicks()),
                    "bindingVersion", 1, "projectId", target.projectId(), "revisionId", target.revisionId());
        }

        boolean matchesRegisteredArtifact(MediaArtifact artifact, MediaArtifactVersionReference expectedVersion) {
            return target.tenantId().equals(artifact.tenantId())
                    && capture.attempt().principalId().equals(artifact.principalId())
                    && expectedVersion.equals(MediaArtifactVersionReference.from(artifact))
                    && "text/vtt".equals(artifact.contentType()) && bytes.length == artifact.sizeBytes()
                    && sha256.equals(artifact.sha256())
                    && MediaJobRequestFingerprint.canonicalJson(registrationLineage()).equals(
                            MediaJobRequestFingerprint.canonicalJson(artifact.metadata().get("recorderCaption")));
        }
    }

    @FunctionalInterface
    interface CurrentPreparationAuthority {
        boolean permits(CaptionVersionSnapshot caption, CaptureFinalizationReceipt capture, MediaArtifact source,
                        MediaCanonicalJobSubmitRequest.ProjectRevisionRef target);
    }

    /** The caller supplies a current capture-owner attestation and an independently approved exact preparation. */
    static Candidate prepare(CaptionVersionSnapshot caption, CaptureFinalizationReceipt capture,
                             MediaArtifact exactSource, MediaCanonicalJobSubmitRequest.ProjectRevisionRef target,
                             CurrentPreparationAuthority authority) {
        Objects.requireNonNull(caption, "caption");
        var attempt = capture.attempt();
        var encoded = attempt.encodedOutput();
        var clock = encoded.clockMapping();
        var rate = clock.encodedTimebaseOrSampleRate();
        var version = new MediaArtifactVersionReference(caption.sourceArtifactId(), caption.sourceArtifactVersionId());
        if (authority == null || !authority.permits(caption, capture, exactSource, target)
                || !target.tenantId().equals(attempt.attemptIdentity().tenantId())
                || !target.tenantId().equals(exactSource.tenantId())
                || !attempt.principalId().equals(exactSource.principalId())
                || !version.equals(capture.exactArtifactVersionRef())
                || !version.equals(MediaArtifactVersionReference.from(exactSource))
                || !encoded.contentSha256().equals(exactSource.sha256())
                || encoded.byteLength() != exactSource.sizeBytes()
                || clock.encodedOrigin() != 0 || clock.encodedInterval().startInclusive() != 0
                || !clock.discontinuities().isEmpty() || rate.denominator() != 1
                || !caption.sourceClockId().equals(clock.clockDomainRef())
                || caption.ticksPerSecond() != rate.numerator()
                || caption.sourceDurationTicks() != clock.encodedInterval().endExclusive()) {
            throw new SecurityException("Exact currently authorized caption capture clock is required");
        }
        byte[] bytes = encodeCaption(caption);
        return new Candidate(caption, capture, target, bytes, MediaDevProjectRenderRuntime.sha256Hex(bytes));
    }

    /** Encodes only captions whose complete cue content can be represented by the plain-text recorder. */
    static byte[] encodeCaption(CaptionVersionSnapshot caption) {
        var cues = new ArrayList<MediaDevWebVtt.Cue>(caption.captionSegments().size());
        StringBuilder document = new StringBuilder("WEBVTT\n\n");
        long previousEnd = 0;
        for (var segment : caption.captionSegments()) {
            long start = exactMillis(segment.startTick(), caption.ticksPerSecond());
            long end = exactMillis(segment.endTick(), caption.ticksPerSecond());
            String text = segment.text();
            if (segment.speakerLabel().isPresent()) {
                throw new IllegalArgumentException("Speaker labels cannot be represented by the plain-text recorder");
            }
            if (start < previousEnd || end <= start || text.length() > MediaDevWebVtt.MAX_CUE_TEXT_CHARS
                    || text.lines().anyMatch(String::isBlank) || text.endsWith("\n")
                    || text.codePoints().anyMatch(c -> c != '\n' && c != '\t' && Character.isISOControl(c))) {
                throw new IllegalArgumentException("Caption cues cannot be represented as exact ordered plain WebVTT");
            }
            var cue = new MediaDevWebVtt.Cue(start, end, text);
            cues.add(cue);
            document.append(MediaDevWebVtt.timingLine(cue)).append('\n').append(text).append("\n\n");
            if (document.length() > MediaDevWebVtt.MAX_BYTES) {
                throw new IllegalArgumentException("Recorder caption exceeds the encoded WebVTT bound");
            }
            previousEnd = end;
        }
        byte[] bytes = document.toString().getBytes(StandardCharsets.UTF_8);
        if (!List.copyOf(cues).equals(MediaDevWebVtt.parse(bytes))) {
            throw new IllegalArgumentException("Recorder WebVTT readback differs from the exact prepared cues");
        }
        return bytes;
    }

    private static long exactMillis(long tick, long rate) {
        var millis = BigInteger.valueOf(tick).multiply(BigInteger.valueOf(1000))
                .divideAndRemainder(BigInteger.valueOf(rate));
        if (millis[1].signum() != 0) throw new IllegalArgumentException("Caption timing is not exact in milliseconds");
        return millis[0].longValueExact();
    }
}
