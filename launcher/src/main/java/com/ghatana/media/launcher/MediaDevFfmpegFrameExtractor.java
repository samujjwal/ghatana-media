package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.local.LocalOpenModelVisionProvider;
import com.ghatana.media.production.rendering.BoundedProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Resolves one still frame from exact video bytes with the operator-configured absolute FFmpeg path, run
 * through {@link BoundedProcessRunner} (argument array, cleared environment, no stdin, wall-clock and output
 * ceilings). The video is staged in a private temporary directory that is always removed. The time position is
 * formatted from integer milliseconds, so no caller text reaches the command line.
 */
final class MediaDevFfmpegFrameExtractor implements LocalOpenModelVisionProvider.TimedFrameExtractor {
    private static final long MAX_FRAME_BYTES = 64L * 1024 * 1024;
    private final Path ffmpeg;
    private final Duration timeout;

    MediaDevFfmpegFrameExtractor(Path ffmpeg, Duration timeout) {
        if (!ffmpeg.isAbsolute()) throw new IllegalArgumentException("ffmpeg path must be absolute");
        this.ffmpeg = ffmpeg;
        this.timeout = timeout;
    }

    /** Null when no absolute FFmpeg path is configured; the tool is never resolved through PATH. */
    static MediaDevFfmpegFrameExtractor from(Map<String, String> environment) {
        String ffmpeg = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        if (ffmpeg == null || ffmpeg.isBlank()) return null;
        return new MediaDevFfmpegFrameExtractor(Path.of(ffmpeg), Duration.ofSeconds(60));
    }

    @Override
    public byte[] extractPng(byte[] video, long timeMillis) throws IOException {
        if (timeMillis < 0) throw new IllegalArgumentException("timeMillis must not be negative");
        Path dir = Files.createTempDirectory("media-dev-frame-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            Path in = dir.resolve("in.bin");
            Path out = dir.resolve("frame.png");
            Files.write(in, video);
            String position = (timeMillis / 1000) + "." + String.format("%03d", timeMillis % 1000);
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(
                    List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-ss", position, "-i", in.toString(),
                            "-frames:v", "1", "-f", "image2", "-c:v", "png", "-y", out.toString()),
                    dir, Map.of(), timeout, 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER,
                    out, MAX_FRAME_BYTES);
            if (!result.succeeded() || !Files.isRegularFile(out) || Files.size(out) == 0) {
                throw new IOException("frame extraction did not produce a frame");
            }
            return Files.readAllBytes(out);
        } finally {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    /** Extract a PNG and the presentation span reported by the same decoder invocation. */
    @Override
    public LocalOpenModelVisionProvider.DecodedFrame extractTimedPng(byte[] video, long timeMillis) throws IOException {
        if (timeMillis < 0) throw new IllegalArgumentException("timeMillis must not be negative");
        Path dir = Files.createTempDirectory("media-dev-timed-frame-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            Path in = dir.resolve("in.bin"), out = dir.resolve("frame.png");
            Files.write(in, video);
            String position = String.format(java.util.Locale.ROOT, "%d.%03d", timeMillis / 1000, timeMillis % 1000);
            // The bounded runner captures the decoder's showinfo diagnostics as stdout.
            var result = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner", "-nostats",
                    "-v", "info", "-copyts", "-ss", position, "-i", in.toString(), "-map", "0:v:0",
                    "-filter_threads", "1", "-vf", "showinfo", "-frames:v", "1", "-fps_mode", "passthrough",
                    "-threads", "1", "-f", "image2", "-c:v", "png", "-y", out.toString()),
                    dir, Map.of(), timeout, 128 * 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER,
                    out, MAX_FRAME_BYTES, builder -> builder.redirectErrorStream(true).start());
            if (!result.succeeded() || !Files.isRegularFile(out) || Files.size(out) == 0) {
                throw new IOException("timed frame extraction did not produce a frame");
            }
            long[] span = parseDecodedSpan(new String(result.stdout(), java.nio.charset.StandardCharsets.UTF_8));
            return new LocalOpenModelVisionProvider.DecodedFrame(Files.readAllBytes(out), span[0], span[1], span[2], span[3]);
        } finally {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    private static final java.util.regex.Pattern TIME_BASE = java.util.regex.Pattern.compile(
            "config in time_base: ([0-9]+)/([0-9]+),");
    private static final java.util.regex.Pattern FIRST_FRAME = java.util.regex.Pattern.compile(
            "\\bn:\\s*0\\s+pts:\\s*(-?[0-9]+)\\s+pts_time:\\S+\\s+duration:\\s*([0-9]+)\\s+duration_time:");

    /** Refuse absent, ambiguous, or nonpositive decoder timing. */
    static long[] parseDecodedSpan(String diagnostics) throws IOException {
        var base = TIME_BASE.matcher(diagnostics);
        var frame = FIRST_FRAME.matcher(diagnostics);
        if (!base.find() || !frame.find()) throw new IOException("decoder did not report an exact frame span");
        try {
            long num = Long.parseLong(base.group(1)), den = Long.parseLong(base.group(2));
            long pts = Long.parseLong(frame.group(1)), duration = Long.parseLong(frame.group(2));
            if (num <= 0 || den <= 0 || duration <= 0 || base.find() || frame.find()) {
                throw new IOException("decoder reported an ambiguous frame span");
            }
            return new long[] {pts, duration, num, den};
        } catch (NumberFormatException invalid) {
            throw new IOException("decoder frame span is outside the supported range", invalid);
        }
    }
}
