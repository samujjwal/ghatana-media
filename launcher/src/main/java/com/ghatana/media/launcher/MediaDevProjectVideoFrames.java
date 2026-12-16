package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.tracking.VideoTimeline;
import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Time;
import tools.jackson.databind.json.JsonMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded local MP4 source adapter. The caller must authorize the exact source before supplying its bytes. */
final class MediaDevProjectVideoFrames {
    static final int MAX_SOURCE_BYTES = 64 * 1024 * 1024;
    private static final int MAX_FRAMES = 2400;
    private static final long MAX_FRAME_BYTES = FfmpegMultitrackRenderer.MAX_TOTAL_SOURCE_BYTES;

    record Frames(List<byte[]> pngs, List<Time> pts, String sha256, List<Long> sourcePts, Time sourceTimeBase) { }

    private MediaDevProjectVideoFrames() { }

    static Frames decode(FfmpegMultitrackRenderer.Config tools, byte[] source, Time in, Time out,
                         Time duration, int fps, int width, int height) {
        if (source.length > MAX_SOURCE_BYTES || source.length == 0) throw limit();
        if (out.minus(in).compareTo(duration) != 0) {
            throw unsupported("RENDER_UNSUPPORTED_VIDEO_LAYOUT", "video clips must not be retimed");
        }
        BigInteger[] count = BigInteger.valueOf(duration.numerator()).multiply(BigInteger.valueOf(fps))
                .divideAndRemainder(BigInteger.valueOf(duration.denominator()));
        if (count[1].signum() != 0 || count[0].signum() <= 0 || count[0].compareTo(BigInteger.valueOf(MAX_FRAMES)) > 0) {
            throw limit();
        }
        int n = count[0].intValueExact();
        // Bound the decoded raster allocation and staging before invoking a decoder.
        if ((long) width * height * 4 * n > MAX_FRAME_BYTES) throw limit();
        Path dir = null;
        try {
            dir = Files.createTempDirectory(tools.tempRoot(), "media-project-video-");
            Path input = dir.resolve("source.mp4");
            Files.write(input, source);
            var probe = BoundedProcessRunner.run(List.of(tools.ffprobe().toString(), "-v", "error",
                    "-protocol_whitelist", "file,pipe", "-f", "mov", "-select_streams", "v:0",
                    "-show_entries", "frame=pts,best_effort_timestamp:stream=width,height,time_base,start_pts,duration_ts:stream_side_data=rotation",
                    "-of", "json", input.toString()), dir, tools.environment(), tools.probeTimeout(),
                    24 * 1024 * 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER, null, 0);
            if (!probe.succeeded()) throw invalid();
            String probeJson = new String(probe.stdout(), StandardCharsets.UTF_8);
            VideoTimeline timeline = VideoTimeline.parse(probeJson);
            if (timeline.width() > 4096 || timeline.height() > 4096 || timeline.frames().isEmpty()) throw limit();
            var stream = JsonMapper.builder().build().readTree(probeJson).path("streams").get(0);
            if (!stream.path("start_pts").isIntegralNumber() || !stream.path("duration_ts").isIntegralNumber()
                    || !stream.path("start_pts").canConvertToLong() || !stream.path("duration_ts").canConvertToLong()) {
                throw invalid();
            }
            long first = timeline.frames().get(0).pts();
            long length = stream.path("duration_ts").longValue();
            if (stream.path("start_pts").longValue() != first || length <= 0) throw invalid();
            Time total = ticks(length, timeline);
            if (out.compareTo(total) > 0) throw unsupported("SOURCE_INTERVAL_UNAVAILABLE", "video source ends before the requested interval");
            List<Integer> indices = new ArrayList<>(n);
            List<Time> pts = new ArrayList<>(n);
            int cursor = 0;
            for (int i = 0; i < n; i++) {
                Time offset = new Time(i, fps);
                Time target = in.plus(offset);
                while (cursor + 1 < timeline.frames().size()
                        && ticks(Math.subtractExact(timeline.frames().get(cursor + 1).pts(), first), timeline)
                                .compareTo(target) <= 0) cursor++;
                indices.add(cursor);
                pts.add(offset);
            }
            List<Integer> unique = indices.stream().distinct().toList();
            StringBuilder filter = new StringBuilder("select='");
            for (int i = 0; i < unique.size(); i++) {
                if (i > 0) filter.append('+');
                filter.append("eq(n\\,").append(unique.get(i)).append(')');
            }
            filter.append("',settb=").append(timeline.timeBaseNum()).append('/').append(timeline.timeBaseDen())
                    .append(",metadata=mode=add:key=media.exact_pts:value=1")
                    .append(",metadata=mode=print:key=media.exact_pts:file='pipe\\:1'")
                    .append(",scale=").append(width).append(':').append(height).append(":flags=neighbor,format=rgb24");
            var extract = BoundedProcessRunner.run(List.of(tools.ffmpeg().toString(), "-nostdin", "-v", "error",
                    "-protocol_whitelist", "file,pipe", "-f", "mov", "-copyts", "-i", input.toString(),
                    "-map", "0:v:0", "-vf", filter.toString(), "-fps_mode", "passthrough", "-frames:v",
                    Integer.toString(unique.size()), "-f", "image2", "-c:v", "png", "-y", dir.resolve("f%05d.png").toString()),
                    dir, tools.environment(), tools.renderTimeout(), 1024 * 1024, 8192,
                    BoundedProcessRunner.CancellationToken.NEVER, null, 0);
            if (!extract.succeeded()) throw invalid();
            List<Long> expected = unique.stream().map(i -> timeline.frames().get(i).pts()).toList();
            MediaDevVisionTrackingRuntime.verifyExtractedPts(new String(extract.stdout(), StandardCharsets.UTF_8), expected);
            Map<Integer, byte[]> decoded = new LinkedHashMap<>();
            long bytes = 0;
            for (int i = 0; i < unique.size(); i++) {
                Path file = dir.resolve(String.format(java.util.Locale.ROOT, "f%05d.png", i + 1));
                long size = Files.size(file);
                bytes += size;
                if (size <= 0 || bytes > MAX_FRAME_BYTES) throw limit();
                var image = MediaDevProjectRenderRuntime.boundedDecode(Files.readAllBytes(file));
                if (image.getWidth() != width || image.getHeight() != height) throw invalid();
                // The renderer accepts only plain RGB PNGs without ancillary chunks.
                BufferedImage rgb = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
                var graphics = rgb.createGraphics();
                try { graphics.drawImage(image, 0, 0, null); } finally { graphics.dispose(); }
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                if (!ImageIO.write(rgb, "png", png)) throw invalid();
                decoded.put(unique.get(i), png.toByteArray());
            }
            List<byte[]> frames = indices.stream().map(decoded::get).toList();
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            for (byte[] frame : frames) digest.update(frame);
            return new Frames(frames, List.copyOf(pts), java.util.HexFormat.of().formatHex(digest.digest()),
                    indices.stream().map(i -> timeline.frames().get(i).pts()).toList(),
                    new Time(timeline.timeBaseNum(), timeline.timeBaseDen()));
        } catch (MediaDevProjectRenderRuntime.RenderNotSupportedException failure) {
            throw failure;
        } catch (IOException | RuntimeException | java.security.NoSuchAlgorithmException failure) {
            throw invalid();
        } finally {
            if (dir != null) {
                try (var paths = Files.walk(dir)) {
                    paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                        try { Files.deleteIfExists(path); } catch (IOException ignored) { }
                    });
                } catch (IOException ignored) { }
            }
        }
    }

    private static Time ticks(long ticks, VideoTimeline timeline) {
        return new Time(Math.multiplyExact(ticks, timeline.timeBaseNum()), timeline.timeBaseDen());
    }

    private static MediaDevProjectRenderRuntime.RenderNotSupportedException unsupported(String code, String message) {
        return new MediaDevProjectRenderRuntime.RenderNotSupportedException(code, message);
    }

    private static MediaDevProjectRenderRuntime.RenderNotSupportedException limit() {
        return unsupported("RENDER_LIMIT_EXCEEDED", "video source or decoded frames exceed the render limit");
    }

    private static MediaDevProjectRenderRuntime.RenderNotSupportedException invalid() {
        return unsupported("SOURCE_NOT_DECODABLE", "video source could not be decoded with an exact presentation timeline");
    }
}
