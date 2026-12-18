package com.ghatana.media.launcher;

import com.ghatana.media.capture.v1.Scope;
import com.ghatana.media.capture.v1.VideoTiming;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Test-only generated source, verified by the same native clock verifier used by capture. */
public record GeneratedCaptureVideo(Path file, String sha256, String clockId, String evidenceRef,
                                    Map<String, Object> metadata, List<Map<String, Object>> frames) {
    public static GeneratedCaptureVideo create(Path directory, Path ffmpeg, Path ffprobe) throws Exception {
        Path file = directory.resolve("generated-capture.mp4").toAbsolutePath();
        var process = new ProcessBuilder(ffmpeg.toString(), "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "testsrc2=size=64x64:rate=25", "-frames:v", "8", "-c:v", "mpeg4", "-bf", "0", "-g", "4",
                "-y", file.toString()).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Generated video encoding timed out");
        }
        if (process.exitValue() != 0) throw new IllegalStateException("Generated video encoding failed");
        byte[] bytes = Files.readAllBytes(file);
        String sha = hash(bytes);
        var clock = MediaDevGroundedClock.parse(MediaCaptureVideoClock.probe(ffprobe, file, List.of("-show_entries",
                "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate"),
                256 * 1024), sha);
        var nativeFrames = JsonMapper.builder().build().readTree(MediaCaptureVideoClock.probe(ffprobe, file,
                List.of("-select_streams", "v:0", "-show_frames", "-show_entries",
                        "frame=pts,pkt_pos,pkt_size,key_frame:frame_side_data="), 4 * 1024 * 1024)).path("frames");
        var segments = new ArrayList<CaptureGrpcProvider.Segment>();
        var frames = new ArrayList<Map<String, Object>>();
        for (var frame : nativeFrames) {
            long pts = frame.path("pts").asLong();
            int offset = Integer.parseInt(frame.path("pkt_pos").asString());
            int length = Integer.parseInt(frame.path("pkt_size").asString());
            boolean key = frame.path("key_frame").asInt() == 1;
            long num = clock.video().timebaseNum(), den = clock.video().timebaseDen();
            long millis = Math.multiplyExact(Math.multiplyExact(pts, num), 1000) / den;
            String digest = hash(Arrays.copyOfRange(bytes, offset, Math.addExact(offset, length)));
            var timing = VideoTiming.newBuilder().setTicks(pts).setNumerator(num).setDenominator(den)
                    .setKeyFrame(key).build();
            segments.add(new CaptureGrpcProvider.Segment(offset, length, digest, millis, timing));
            frames.add(Map.of("offset", offset, "length", length, "sha256", digest, "transportMillis", millis,
                    "video", Map.of("ticks", pts, "numerator", num, "denominator", den, "keyFrame", key)));
        }
        var scope = Scope.newBuilder().setKind(Scope.Kind.VIDEO).setClockEpoch(clock.clockId()).setSequenceStart(0).build();
        var verified = MediaCaptureVideoClock.verify(new CaptureGrpcProvider.Source(scope, 1000, file, segments, true),
                sha, ffprobe);
        if (frames.size() != 8) throw new IllegalStateException("Unexpected native frame count");
        var metadata = Map.<String, Object>of("scope", "DEV_ONLY", "sourceClockId", verified.clockId(),
                "sourceClockTimebaseNumerator", verified.numerator(), "sourceClockTimebaseDenominator", verified.denominator(),
                "sourceDurationTicks", verified.durationTicks(), "sourceClockEvidenceRef", verified.evidenceRef(),
                "sourceClockMappingEvidenceRef", verified.evidenceRef());
        return new GeneratedCaptureVideo(file, sha, verified.clockId(), verified.evidenceRef(), metadata, List.copyOf(frames));
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
