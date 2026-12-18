// Test-only bridge to the actual Media native clock verifier. Compile against the built launcher classpath.
package com.ghatana.media.launcher;

import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

public final class CaptureVideoClockCheck {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        var json = JsonMapper.builder().build();
        var index = json.readTree(Files.readAllBytes(root.resolve("staged/index.json"))).path("sources").get(0);
        var meta = json.readTree(Files.readAllBytes(root.resolve("generated/manifest.json"))).path("metadata");
        var scope = Scope.newBuilder().setKind(Scope.Kind.VIDEO).setSequenceStart(0)
                .setClockEpoch(index.path("clockEpoch").asString()).build();
        var segments = new ArrayList<CaptureGrpcProvider.Segment>();
        for (var frame : index.path("frames")) {
            var video = frame.path("video");
            var timing = VideoTiming.newBuilder().setTicks(video.path("ticks").asLong())
                    .setNumerator(video.path("numerator").asLong()).setDenominator(video.path("denominator").asLong())
                    .setKeyFrame(video.path("keyFrame").asBoolean()).build();
            segments.add(new CaptureGrpcProvider.Segment(frame.path("offset").asLong(), frame.path("length").asInt(),
                    frame.path("sha256").asString(), frame.path("transportMillis").asLong(), timing));
        }
        var source = new CaptureGrpcProvider.Source(scope, 0, root.resolve("generated/generated.mp4"), segments, true);
        var actual = MediaCaptureVideoClock.verify(source, index.path("fileSha256").asString(), Path.of(args[1]));
        if (!actual.clockId().equals(meta.path("sourceClockId").asString())
                || !actual.evidenceRef().equals(meta.path("sourceClockEvidenceRef").asString())
                || actual.durationTicks() != meta.path("sourceDurationTicks").asLong()
                || actual.numerator() != meta.path("sourceClockTimebaseNumerator").asLong()
                || actual.denominator() != meta.path("sourceClockTimebaseDenominator").asLong()) {
            throw new AssertionError("Deployment clock differs from the canonical verifier: " + actual);
        }
    }
}
