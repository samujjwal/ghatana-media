package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded, deterministic template video encoding and independent decoded-frame comparison. */
final class MediaDevReferenceVideoCodec {
    static final String PROFILE = "media.dev.reference-template.h264-320x180-12fps.v1";
    static final int WIDTH = 320, HEIGHT = 180, FPS = 12, MAX_BYTES = 4 * 1024 * 1024;
    private static final int FRAME_BYTES = WIDTH * HEIGHT * 3;
    private final Path ffmpeg, ffprobe;

    MediaDevReferenceVideoCodec(Path ffmpeg, Path ffprobe) {
        if (!ffmpeg.isAbsolute() || !ffprobe.isAbsolute()) throw new IllegalArgumentException("absolute video tools required");
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
    }

    static MediaDevReferenceVideoCodec compose(Map<String, String> environment) {
        String encoder = environment.get(MediaDevProjectRenderRuntime.FFMPEG_ENV);
        String probe = environment.get(MediaDevProjectRenderRuntime.FFPROBE_ENV);
        return encoder == null || encoder.isBlank() || probe == null || probe.isBlank() ? null
                : new MediaDevReferenceVideoCodec(Path.of(encoder), Path.of(probe));
    }

    byte[] encode(List<byte[]> scenes) {
        validateScenes(scenes);
        Path dir = directory();
        try {
            for (int i = 0; i < scenes.size(); i++) Files.write(dir.resolve("scene-" + i + ".png"), scenes.get(i));
            Path out = dir.resolve("candidate.mp4");
            run(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner", "-v", "error", "-xerror", "-framerate", "1",
                    "-start_number", "0", "-i", dir.resolve("scene-%d.png").toString(), "-frames:v",
                    Integer.toString(scenes.size() * FPS), "-r", Integer.toString(FPS), "-c:v", "libx264",
                    "-preset", "medium", "-crf", "18", "-pix_fmt", "yuv420p", "-threads", "2", "-fflags", "+bitexact",
                    "-flags:v", "+bitexact", "-map_metadata", "-1", "-movflags", "+faststart", "-y", out.toString()), dir, out, MAX_BYTES);
            byte[] bytes = Files.readAllBytes(out);
            probe(out, dir, scenes.size());
            return bytes;
        } catch (IOException failure) {
            throw unavailable();
        } finally { remove(dir); }
    }

    Map<String, Object> measure(byte[] video, List<byte[]> scenes) {
        validateScenes(scenes);
        if (video.length == 0 || video.length > MAX_BYTES) throw unavailable();
        Path dir = directory();
        try {
            Path in = dir.resolve("candidate.mp4"), raw = dir.resolve("decoded.rgb");
            Files.write(in, video);
            probe(in, dir, scenes.size());
            long expected = (long) FRAME_BYTES * FPS * scenes.size();
            run(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner", "-v", "error", "-xerror", "-i", in.toString(),
                    "-map", "0:v:0", "-pix_fmt", "rgb24", "-f", "rawvideo", "-fps_mode", "passthrough", "-y", raw.toString()),
                    dir, raw, expected);
            if (Files.size(raw) != expected) throw unavailable();
            List<MediaDevReferenceSceneImaging.Raster> references = scenes.stream().map(MediaDevReferenceSceneImaging::decode).toList();
            boolean[] mask = new boolean[WIDTH * HEIGHT];
            Arrays.fill(mask, true);
            List<Map<String, Object>> measurements = new ArrayList<>();
            double minSsim = 1, maxHistogram = 0, maxMeanAbsoluteError = 0;
            try (var input = Files.newInputStream(raw)) {
                for (int frame = 0; frame < scenes.size() * FPS; frame++) {
                    byte[] rgb = input.readNBytes(FRAME_BYTES);
                    if (rgb.length != FRAME_BYTES) throw unavailable();
                    int[] pixels = new int[WIDTH * HEIGHT];
                    for (int i = 0; i < pixels.length; i++) pixels[i] = 0xff000000 | (rgb[3*i] & 255) << 16
                            | (rgb[3*i+1] & 255) << 8 | (rgb[3*i+2] & 255);
                    var decoded = new MediaDevReferenceSceneImaging.Raster(WIDTH, HEIGHT, pixels);
                    var reference = references.get(frame / FPS);
                    double ssim = MediaDevReferenceSceneImaging.ssim(decoded, reference, mask);
                    double histogram = MediaDevReferenceSceneImaging.histogramDistance(decoded, reference, mask);
                    long absoluteError = 0;
                    for (int i = 0; i < pixels.length; i++) {
                        int a = pixels[i], b = reference.argb()[i];
                        absoluteError += Math.abs((a >> 16 & 255) - (b >> 16 & 255))
                                + Math.abs((a >> 8 & 255) - (b >> 8 & 255)) + Math.abs((a & 255) - (b & 255));
                    }
                    double meanAbsoluteError = absoluteError / (double) (pixels.length * 3);
                    minSsim = Math.min(minSsim, ssim);
                    maxHistogram = Math.max(maxHistogram, histogram);
                    maxMeanAbsoluteError = Math.max(maxMeanAbsoluteError, meanAbsoluteError);
                    measurements.add(Map.of("frame", frame, "sceneIndex", frame / FPS, "ssim", ssim,
                            "histogramDistance", histogram, "meanAbsoluteError", meanAbsoluteError, "hashDistance", Long.bitCount(
                                    MediaDevReferenceSceneImaging.dHash(decoded) ^ MediaDevReferenceSceneImaging.dHash(reference))));
                }
            }
            return Map.of("method", "INDEPENDENT_DECODED_FRAME_COMPARISON", "frameCount", measurements.size(),
                    "minSsim", minSsim, "maxHistogramDistance", maxHistogram, "minSsimRequired", 0.90,
                    "maxMeanAbsoluteError", maxMeanAbsoluteError, "maxMeanAbsoluteErrorAllowed", 12.0,
                    "passed", minSsim >= 0.90 && maxMeanAbsoluteError <= 12.0,
                    "frames", measurements);
        } catch (IOException failure) {
            throw unavailable();
        } finally { remove(dir); }
    }

    private void probe(Path video, Path dir, int scenes) throws IOException {
        var result = run(List.of(ffprobe.toString(), "-v", "error", "-select_streams", "v:0", "-show_entries",
                "stream=codec_name,width,height,avg_frame_rate,nb_frames", "-of", "json", video.toString()), dir, null, 0);
        try {
            var json = MediaDevDubSupport.JSON.readTree(result.stdout());
            var stream = json.path("streams").path(0);
            if (!"h264".equals(stream.path("codec_name").asString()) || stream.path("width").asInt() != WIDTH
                    || stream.path("height").asInt() != HEIGHT || !"12/1".equals(stream.path("avg_frame_rate").asString())
                    || stream.path("nb_frames").asInt() != scenes * FPS) throw unavailable();
        } catch (RuntimeException malformed) { throw unavailable(); }
    }

    private static void validateScenes(List<byte[]> scenes) {
        if (scenes.size() < 2 || scenes.size() > 8) throw new IllegalArgumentException("two to eight scenes required");
        for (byte[] scene : scenes) {
            var raster = MediaDevReferenceSceneImaging.decode(scene);
            if (raster.width() != WIDTH || raster.height() != HEIGHT) throw new IllegalArgumentException("320x180 scenes required");
        }
    }

    private static BoundedProcessRunner.Result run(List<String> command, Path dir, Path watched, long limit) throws IOException {
        var result = BoundedProcessRunner.run(command, dir, Map.of(), Duration.ofSeconds(60), 16384, 8192,
                BoundedProcessRunner.CancellationToken.NEVER, watched, limit);
        if (result.end() != BoundedProcessRunner.End.EXITED || result.exitCode() != 0) throw unavailable();
        return result;
    }

    private static Path directory() {
        try { return Files.createTempDirectory("media-reference-video-"); }
        catch (IOException failure) { throw unavailable(); }
    }

    private static void remove(Path dir) {
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }

    private static MediaDevReferenceSceneRuntime.RefSceneRefusedException unavailable() {
        return new MediaDevReferenceSceneRuntime.RefSceneRefusedException(503, "REFERENCE_VIDEO_TOOLS_UNAVAILABLE",
                "The bounded video encode or independent decode could not be verified", new LinkedHashMap<>());
    }
}
