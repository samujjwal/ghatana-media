package com.ghatana.media.launcher;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/** Native sample-clock mapping for a sealed stereo PCM WAV. */
record MediaCapturePcmClock(String clockId, long durationTicks, String evidenceRef) {
    static MediaCapturePcmClock verify(CaptureGrpcProvider.Source source, String sha256) throws IOException {
        if (source.scope().getKind() != com.ghatana.media.capture.v1.Scope.Kind.AUDIO || !source.sealed()) {
            throw new IllegalArgumentException("A sealed PCM source is required");
        }
        try (var file = Files.newInputStream(source.file(), LinkOption.NOFOLLOW_LINKS)) {
            byte[] wav = file.readNBytes(Math.toIntExact(MediaDevSourceClockEvidence.MAX_WAV_BYTES + 1));
            if (wav.length < 44 || wav.length > MediaDevSourceClockEvidence.MAX_WAV_BYTES
                    || !sha256.equals(MediaDevProjectRenderRuntime.sha256Hex(wav))) {
                throw new IllegalArgumentException("PCM source does not match the pinned artifact");
            }
            ByteBuffer header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
            long size = wav.length;
            int dataBytes = header.getInt(40);
            int rate = MediaDevSourceClockEvidence.PCM_RATE_HZ;
            if (size > MediaDevSourceClockEvidence.MAX_WAV_BYTES || header.getInt(0) != 0x46464952
                    || Integer.toUnsignedLong(header.getInt(4)) != size - 8 || header.getInt(8) != 0x45564157
                    || header.getInt(12) != 0x20746d66 || header.getInt(16) != 16
                    || header.getShort(20) != 1 || header.getShort(22) != 2 || header.getInt(24) != rate
                    || header.getInt(28) != rate * 4 || header.getShort(32) != 4 || header.getShort(34) != 16
                    || header.getInt(36) != 0x61746164 || dataBytes <= 0 || dataBytes % 4 != 0
                    || 44L + dataBytes > size) {
                throw new IllegalArgumentException("Source is not a canonical stereo PCM WAV");
            }
            long offset = 44;
            for (var frame : source.frames()) {
                long sampleOffset = (offset - 44) / 4;
                if (frame.offset() != offset || frame.length() % 4 != 0
                        || frame.length() > 44L + dataBytes - offset
                        || frame.transportMillis() != sampleOffset * 1000 / rate) {
                    throw new IllegalArgumentException("Capture frames do not follow the native PCM clock");
                }
                offset += frame.length();
            }
            if (offset != 44L + dataBytes) throw new IllegalArgumentException("Capture omits PCM source samples");
            long duration = dataBytes / 4L;
            String clock = MediaDevSourceClockEvidence.clockId(sha256, duration);
            if (!clock.equals(source.scope().getClockEpoch())) {
                throw new IllegalArgumentException("Capture clock does not match the exact PCM source");
            }
            var observations = source.frames().stream().map(frame -> java.util.Map.of(
                    "offset", frame.offset(), "length", frame.length(), "sha256", frame.sha256(),
                    "transportMillis", frame.transportMillis())).toList();
            String evidence = "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(
                    MediaDevSourceClockEvidence.canonicalJson(java.util.Map.of(
                            "schema", "media.capture.pcm-clock.v1", "sourceSha256", sha256, "clockId", clock,
                            "ticksPerSecond", rate, "durationTicks", duration, "frames", observations)));
            return new MediaCapturePcmClock(clock, duration, evidence);
        }
    }
}
