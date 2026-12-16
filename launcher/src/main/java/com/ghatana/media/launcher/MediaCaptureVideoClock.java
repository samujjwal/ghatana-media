package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Native presentation clock for a sealed MP4 source. Index timestamps alone cannot establish it. */
record MediaCaptureVideoClock(String clockId, String evidenceRef, long numerator, long denominator, long durationTicks) {
    private static final long MAX_BYTES = 128L * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static MediaCaptureVideoClock verify(CaptureGrpcProvider.Source source, String sha256, Path ffprobe) throws IOException {
        if (source.scope().getKind() != com.ghatana.media.capture.v1.Scope.Kind.VIDEO || !source.sealed()
                || source.frames().isEmpty() || ffprobe == null || !ffprobe.isAbsolute()
                || !Files.isRegularFile(ffprobe) || !Files.isExecutable(ffprobe)) {
            throw new IllegalArgumentException("A sealed video source and configured FFprobe are required");
        }
        // Probe a bounded snapshot of the exact bytes. The service separately verifies each offered
        // segment against its digest, even if the original file changes after this check.
        Path snapshot = Files.createTempFile("media-capture-clock-", ".mp4");
        try {
            try (var input = Files.newInputStream(source.file(), LinkOption.NOFOLLOW_LINKS);
                 var output = Files.newOutputStream(snapshot)) {
                var digest = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[64 * 1024];
                long size = 0;
                for (int n; (n = input.read(buffer)) != -1;) {
                    size = Math.addExact(size, n);
                    if (size > MAX_BYTES) throw new IllegalArgumentException("Video source exceeds the clock limit");
                    digest.update(buffer, 0, n);
                    output.write(buffer, 0, n);
                }
                if (!MessageDigest.isEqual(digest.digest(), HexFormat.of().parseHex(sha256))) {
                    throw new SecurityException("Video clock source digest differs");
                }
            }
            byte[] description = probe(ffprobe, snapshot, List.of("-show_entries",
                    "format=start_time,duration:stream=index,codec_type,start_time,start_pts,time_base,width,height,sample_rate"), 256 * 1024);
            var clock = MediaDevGroundedClock.parse(description, sha256);
            if (!clock.video().present() || clock.video().startPts() != 0
                    || clock.containerStartMicros() != 0 || !clock.clockId().equals(source.scope().getClockEpoch())) {
                throw new IllegalArgumentException("Video source clock differs from the native container clock");
            }
            byte[] index = probe(ffprobe, snapshot, List.of("-select_streams", "v:0", "-show_frames", "-show_entries",
                    "frame=pts,pkt_pos,pkt_size,key_frame:frame_side_data="), 4 * 1024 * 1024);
            JsonNode frames = JSON.readTree(index).path("frames");
            if (!frames.isArray() || frames.size() != source.frames().size()) {
                throw new IllegalArgumentException("Video index does not cover every decoded frame");
            }
            long num = clock.video().timebaseNum(), den = clock.video().timebaseDen();
            long prior = -1;
            var observations = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < frames.size(); i++) {
                JsonNode nativeFrame = frames.get(i);
                var segment = source.frames().get(i);
                var timing = segment.video();
                long pts = number(nativeFrame.path("pts"));
                long pos = number(nativeFrame.path("pkt_pos"));
                long size = number(nativeFrame.path("pkt_size"));
                long key = number(nativeFrame.path("key_frame"));
                long millis = BigInteger.valueOf(pts).multiply(BigInteger.valueOf(num)).multiply(BigInteger.valueOf(1000))
                        .divide(BigInteger.valueOf(den)).longValueExact();
                if (pts <= prior || pos != segment.offset() || size != segment.length() || key < 0 || key > 1
                        || timing == null || timing.getTicks() != pts || timing.getNumerator() != num
                        || timing.getDenominator() != den || timing.getKeyFrame() != (key == 1)
                        || segment.transportMillis() != millis) {
                    throw new IllegalArgumentException("Video frame does not match the native presentation clock");
                }
                prior = pts;
                observations.add(Map.of("pts", pts, "offset", pos, "size", size, "key", key == 1,
                        "sha256", segment.sha256()));
            }
            String evidence = "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(MediaDevSourceClockEvidence.canonicalJson(
                    Map.of("schema", "media.capture.video-clock.v1", "sourceSha256", sha256, "clockId", clock.clockId(),
                            "numerator", num, "denominator", den, "frames", observations)));
            long duration = MediaDevGroundedClock.microsToTicks(clock.containerDurationMicros(), num, den);
            return new MediaCaptureVideoClock(clock.clockId(), evidence, num, den, duration);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        } finally {
            Files.deleteIfExists(snapshot);
        }
    }

    private static byte[] probe(Path executable, Path source, List<String> options, int maxBytes) throws IOException {
        var command = new ArrayList<>(List.of(executable.toString(), "-v", "error", "-protocol_whitelist", "file",
                "-f", "mov", "-threads", "1", "-of", "json"));
        command.addAll(options);
        command.add(source.toString());
        var result = BoundedProcessRunner.run(command, source.getParent(), Map.of(), Duration.ofSeconds(120),
                maxBytes, 8192, BoundedProcessRunner.CancellationToken.NEVER, source, MAX_BYTES);
        if (!result.succeeded()) throw new IOException("Native video clock probe failed");
        return result.stdout();
    }

    private static long number(JsonNode value) {
        try { return Long.parseLong(value.asString()); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("Native frame timing is missing", invalid); }
    }
}
