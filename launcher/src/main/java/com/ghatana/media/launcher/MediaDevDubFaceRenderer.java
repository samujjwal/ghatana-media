package com.ghatana.media.launcher;

import tools.jackson.databind.JsonNode;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Explicit DEV derivative of the pinned, original vector face. Pose times are model predictions. */
final class MediaDevDubFaceRenderer {
    static final String SOURCE_SHA = "5c0dea9cb2ab1217d6714175bfaa3946933ec06ac32871da53df66a918d896a6";
    static final String SOURCE_PCM_SHA = "ba21aa680fa6aec37873c49f4a0c9ac58285e1128f321bc65bbfab124ac01fc5";
    private static final int RATE = 24_000, FPS = 20, SAMPLES = 156_000, FRAMES = 130;
    private static final Set<Integer> POSES = Set.of(0, 2, 4, 6, 7, 8, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21);

    private MediaDevDubFaceRenderer() { }

    /** Fixed categories only. Never include transcript text or phoneme content in errors. */
    static final class PoseValidationException extends IOException {
        private final String reason;
        PoseValidationException(String reason) {
            super("predicted pose validation failed: " + reason);
            this.reason = reason;
        }
        String reason() { return reason; }
    }

    private static PoseValidationException poseInvalid(String reason) { return new PoseValidationException(reason); }

    /** No guessed timings for tempo-adjusted segments or unknown phonemes. */
    static int[] poses(JsonNode timing, String dubSha) throws IOException {
        JsonNode clock = timing.path("sourceClock"), phonetic = timing.path("phoneticTiming");
        if (!"es".equals(timing.path("targetLanguage").asString())) throw poseInvalid("TARGET_LANGUAGE");
        if (clock.path("sampleRate").asInt() != RATE || clock.path("sampleFrames").asInt() != SAMPLES
                || !SOURCE_PCM_SHA.equals(clock.path("source").path("sha256").asString())) throw poseInvalid("SOURCE_CLOCK");
        if (!"KOKORO_PREDICTED_TOKEN_DURATIONS".equals(phonetic.path("basis").asString())
                || phonetic.path("ticksPerSecond").asInt() != RATE) throw poseInvalid("TIMING_BASIS");
        if (!dubSha.equals(phonetic.path("trackSha256").asString())) throw poseInvalid("TRACK_BINDING");
        JsonNode segments = phonetic.path("segments");
        if (!segments.isArray() || segments.isEmpty() || segments.size() > 64) throw poseInvalid("SEGMENTS");
        int[] result = new int[FRAMES];
        long last = 0;
        for (JsonNode segment : segments) {
            String status = segment.path("status").asString();
            if (!"MAPPED".equals(status) && !"PARTIALLY_MAPPED".equals(status)) {
                throw poseInvalid(switch (status == null ? "" : status) {
                    case "TIMING_UNAVAILABLE" -> "TIMING_UNAVAILABLE";
                    case "TEMPO_MAPPING_UNAVAILABLE" -> "TEMPO_MAPPING_UNAVAILABLE";
                    case "UNMAPPED" -> "UNMAPPED_SEGMENT";
                    default -> "SEGMENT_STATUS";
                });
            }
            JsonNode spans = segment.path("spans");
            if (!spans.isArray() || spans.isEmpty() || spans.size() > 256) throw poseInvalid("SPANS");
            for (JsonNode span : spans) {
                if (!span.path("startTick").isIntegralNumber() || !span.path("endTickExclusive").isIntegralNumber()) throw poseInvalid("SPAN_CLOCK");
                long start = span.path("startTick").asLong(), end = span.path("endTickExclusive").asLong();
                if (start < last || end <= start || end > SAMPLES) throw poseInvalid("SPAN_CLOCK");
                int pose;
                if (span.path("visemeId").isIntegralNumber()) {
                    pose = span.path("visemeId").asInt();
                    if (!POSES.contains(pose)) throw poseInvalid("UNSUPPORTED_VISEME");
                } else {
                    String symbol = span.path("symbol").asString("");
                    // IPA stress marks are suprasegmental annotations, with no independent mouth pose.
                    if (symbol.isEmpty() || !symbol.codePoints().allMatch(c -> Character.isWhitespace(c)
                            || ".,!?:;¡¿…'\\\"-ˈˌ".indexOf(c) >= 0)) throw poseInvalid("UNMAPPED_SYMBOL");
                    pose = 0;
                }
                for (int frame = 0; frame < FRAMES; frame++) {
                    long sample = (long) frame * (RATE / FPS) + RATE / FPS / 2;
                    if (sample >= start && sample < end) result[frame] = pose;
                }
                last = end;
            }
        }
        return result;
    }

    /** Draw a small authored mouth patch on the original vector face. Shapes are illustrative. */
    static BufferedImage patch(int pose) {
        if (!POSES.contains(pose)) throw new IllegalArgumentException("unsupported viseme");
        BufferedImage image = new BufferedImage(64, 40, BufferedImage.TYPE_INT_ARGB);
        var g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(241, 187, 143));
            g.fillRect(0, 0, 64, 40);
            int width = switch (pose) {
                case 7, 8 -> 22;
                case 2 -> 42;
                case 6, 15, 18 -> 40;
                default -> 34;
            };
            int height = switch (pose) {
                case 0, 21 -> 2;
                case 2 -> 21;
                case 7, 8 -> 16;
                case 4 -> 12;
                case 12, 20 -> 8;
                default -> 6;
            };
            double x = (64 - width) / 2.0, y = (40 - height) / 2.0;
            var mouth = new Ellipse2D.Double(x, y, width, height);
            g.setColor(new Color(42, 21, 26));
            g.fill(mouth);
            g.setColor(new Color(133, 62, 54));
            g.setStroke(new BasicStroke(1));
            g.draw(mouth);
            if (pose == 18 || pose == 15 || pose == 19 || pose == 14 || pose == 17) {
                g.setClip(mouth);
                g.setColor(new Color(243, 219, 187));
                g.fillRect((int) x + 2, (int) y, width - 4, Math.max(1, height / 3));
            }
        } finally { g.dispose(); }
        return image;
    }

    static Map<String, Object> renderVerified(Path ffmpeg, Path ffprobe, Path sourceVideo, Path baseline,
            Path dub, JsonNode timing, Path output, Runnable authorize, String provenance) throws IOException {
        authorize.run();
        if (!SOURCE_SHA.equals(MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(sourceVideo)))
                || provenance == null || !provenance.matches("[0-9a-f]{64}")) throw invalid();
        String dubSha = MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(dub));
        int[] poses = poses(timing, dubSha);
        Path work = output.getParent();
        var timeline = MediaDevDubVideoMuxer.timeline(ffprobe, baseline, work, authorize);
        if (timeline.width() != 640 || timeline.height() != 360 || timeline.frames().size() != FRAMES) throw invalid();
        Path images = work.resolve("face-poses.yuva");
        Map<Integer, byte[]> patches = new java.util.HashMap<>();
        // Supply planar YUVA directly. The protected toolchain's RGB conversion
        // can corrupt chroma on this static build, and it has no PNG decoder.
        try (var frames = new java.io.BufferedOutputStream(Files.newOutputStream(images))) {
            for (int pose : poses) {
                frames.write(patches.computeIfAbsent(pose, value -> planarOverlay(patch(value))));
            }
        }
        authorize.run();
        List<String> command = new ArrayList<>(List.of(ffmpeg.toString(), "-nostdin", "-v", "error",
                "-protocol_whitelist", "file,pipe", "-f", "mov", "-i", baseline.toString(),
                "-f", "rawvideo", "-pixel_format", "yuva420p", "-video_size", "64x40", "-framerate",
                Integer.toString(FPS), "-i", images.toString(),
                "-filter_complex_threads", "1", "-filter_complex", "[0:v:0][1:v:0]overlay=288:198:shortest=1[v]",
                "-map", "[v]", "-map", "0:a:0", "-map", "0:s:0", "-map_metadata", "-1", "-map_chapters", "-1",
                "-c:v", "mpeg4", "-threads:v", "1", "-q:v", "2", "-pix_fmt", "yuv420p", "-fps_mode", "passthrough",
                "-c:a", "copy", "-c:s", "copy", "-metadata", "comment=media.dev.dub.animate:" + provenance,
                "-movflags", "+faststart", "-f", "mp4", "-y", output.toString()));
        MediaDevDubVideoMuxer.run(command, work, authorize, output, MediaDevDubVideoMuxer.MAX_OUTPUT_BYTES, 1024);
        MediaDevDubVideoMuxer.requireSameTimeline(timeline, MediaDevDubVideoMuxer.timeline(ffprobe, output, work, authorize));
        // Decode the actual output. A successful overlay command alone does not prove that
        // the intended mouth shapes reached the corresponding presentation frames.
        byte[] mouthPixels = MediaDevDubVideoMuxer.run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error",
                "-protocol_whitelist", "file,pipe", "-f", "mov", "-i", output.toString(), "-map", "0:v:0",
                "-vf", "format=rgb24,crop=64:40:288:198", "-fps_mode", "passthrough", "-frames:v",
                Integer.toString(FRAMES + 1), "-f", "rawvideo", "-"), work, authorize, null, 0,
                (FRAMES + 1) * 64 * 40 * 3);
        requireMouthReadback(mouthPixels, poses);
        Path originalAudio = work.resolve("face-original.pcm"), outputAudio = work.resolve("face-output.pcm");
        MediaDevDubVideoMuxer.decodeAudio(ffmpeg, baseline, "mov", originalAudio, work, authorize);
        MediaDevDubVideoMuxer.decodeAudio(ffmpeg, output, "mov", outputAudio, work, authorize);
        if (Files.mismatch(originalAudio, outputAudio) != -1) throw invalid();
        Path originalCaptions = work.resolve("face-original.vtt"), outputCaptions = work.resolve("face-output.vtt");
        captions(ffmpeg, baseline, originalCaptions, work, authorize);
        captions(ffmpeg, output, outputCaptions, work, authorize);
        if (!MediaDevWebVtt.parse(Files.readAllBytes(originalCaptions))
                .equals(MediaDevWebVtt.parse(Files.readAllBytes(outputCaptions)))) throw invalid();
        return Map.of("videoTimelineReadback", "MATCHED", "audioReadback", "MATCHED", "captionReadback", "MATCHED",
                "authoredMouthPixelReadback", "MATCHED",
                "frameCount", FRAMES, "framesPerSecond", FPS, "poseBasis", "KOKORO_PREDICTED_TOKEN_DURATIONS",
                "visualSyncQualification", "NOT_ESTABLISHED");
    }

    /** Convert the opaque authored patch to limited-range planar YUVA420. */
    private static byte[] planarOverlay(BufferedImage image) {
        final int width = 64, height = 40, pixels = width * height, chroma = pixels / 4;
        byte[] frame = new byte[pixels + 2 * chroma + pixels];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int color = image.getRGB(x, y);
            int r = (color >> 16) & 255, g = (color >> 8) & 255, b = color & 255;
            frame[y * width + x] = (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
        }
        for (int y = 0; y < height; y += 2) for (int x = 0; x < width; x += 2) {
            int r = 0, g = 0, b = 0;
            for (int dy = 0; dy < 2; dy++) for (int dx = 0; dx < 2; dx++) {
                int color = image.getRGB(x + dx, y + dy);
                r += (color >> 16) & 255; g += (color >> 8) & 255; b += color & 255;
            }
            r /= 4; g /= 4; b /= 4;
            int at = (y / 2) * (width / 2) + x / 2;
            frame[pixels + at] = (byte) (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
            frame[pixels + chroma + at] = (byte) (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
        }
        java.util.Arrays.fill(frame, pixels + 2 * chroma, frame.length, (byte) 255);
        return frame;
    }

    /** Check decoded mouth masks with a one-pixel allowance for video compression. */
    static void requireMouthReadback(byte[] rgb, int[] poses) throws IOException {
        final int width = 64, height = 40, frameBytes = width * height * 3;
        if (poses.length != FRAMES || rgb.length != FRAMES * frameBytes) throw invalid();
        Map<Integer, boolean[]> masks = new java.util.HashMap<>();
        for (int frame = 0; frame < FRAMES; frame++) {
            boolean[] expected = masks.computeIfAbsent(poses[frame], pose -> {
                BufferedImage patch = patch(pose);
                boolean[] mask = new boolean[width * height];
                for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                    int pixel = patch.getRGB(x, y);
                    mask[y * width + x] = dark((pixel >> 16) & 255, (pixel >> 8) & 255, pixel & 255);
                }
                return mask;
            });
            boolean[] actual = new boolean[width * height];
            for (int i = 0; i < actual.length; i++) {
                int offset = frame * frameBytes + i * 3;
                actual[i] = dark(rgb[offset] & 255, rgb[offset + 1] & 255, rgb[offset + 2] & 255);
            }
            if (!coversMouth(expected, actual, width, height) || !coversMouth(actual, expected, width, height)) {
                throw new IOException("decoded authored mouth differs at frame " + frame);
            }
        }
    }

    private static boolean dark(int r, int g, int b) { return r < 120 && g < 100 && b < 100; }

    private static boolean coversMouth(boolean[] from, boolean[] to, int width, int height) {
        int total = 0, matched = 0;
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            if (!from[y * width + x]) continue;
            total++;
            boolean found = false;
            for (int dy = -1; dy <= 1 && !found; dy++) for (int dx = -1; dx <= 1; dx++) {
                int nx = x + dx, ny = y + dy;
                if (nx >= 0 && nx < width && ny >= 0 && ny < height && to[ny * width + nx]) {
                    found = true;
                    break;
                }
            }
            if (found) matched++;
        }
        return total > 0 && matched * 100 >= total * 70;
    }

    private static void captions(Path ffmpeg, Path input, Path output, Path work, Runnable authorize) throws IOException {
        MediaDevDubVideoMuxer.run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-protocol_whitelist",
                "file,pipe", "-f", "mov", "-i", input.toString(), "-map", "0:s:0", "-c:s", "webvtt",
                "-f", "webvtt", "-y", output.toString()), work, authorize, output, MediaDevWebVtt.MAX_BYTES, 1024);
    }

    private static IOException invalid() { return new IOException("the exact authored face, clock or predicted poses are unavailable"); }
}
