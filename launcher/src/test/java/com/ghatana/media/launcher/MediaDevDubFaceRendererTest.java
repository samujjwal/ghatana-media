package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MediaDevDubFaceRendererTest {
    @TempDir Path work;
    private static final String SHA = "a".repeat(64);

    private static Map<String, Object> span(String symbol, long start, long end, Integer pose) {
        var value = new java.util.LinkedHashMap<String, Object>();
        value.put("symbol", symbol);
        value.put("startTick", start);
        value.put("endTickExclusive", end);
        if (pose != null) value.put("visemeId", pose);
        return value;
    }

    private static JsonNode timing(String dubSha, List<Map<String, Object>> spans, String status) {
        return MediaDevDubSupport.JSON.readTree(MediaDevDubSupport.json(Map.of(
                "targetLanguage", "es",
                "sourceClock", Map.of("sampleRate", 24000, "sampleFrames", 156000,
                        "source", Map.of("sha256", MediaDevDubFaceRenderer.SOURCE_PCM_SHA)),
                "phoneticTiming", Map.of("basis", "KOKORO_PREDICTED_TOKEN_DURATIONS",
                        "ticksPerSecond", 24000, "trackSha256", dubSha,
                        "segments", List.of(Map.of("status", status, "spans", spans))))));
    }

    @Test void bindsPredictedPosesToExactTrackAndSampleClock() throws Exception {
        JsonNode document = timing(SHA, List.of(span("a", 0, 1200, 2), span("m", 1200, 2400, 21),
                span(" ", 2400, 3600, null), span("o", 3600, 4800, 8)), "PARTIALLY_MAPPED");
        int[] frames = MediaDevDubFaceRenderer.poses(document, SHA);
        assertEquals(130, frames.length);
        assertArrayEquals(new int[] {2, 21, 0, 8, 0}, java.util.Arrays.copyOf(frames, 5));
        assertThrows(java.io.IOException.class, () -> MediaDevDubFaceRenderer.poses(document, "b".repeat(64)));
        assertThrows(java.io.IOException.class, () -> MediaDevDubFaceRenderer.poses(
                timing(SHA, List.of(span("x", 0, 1200, null)), "PARTIALLY_MAPPED"), SHA));
        assertThrows(java.io.IOException.class, () -> MediaDevDubFaceRenderer.poses(
                timing(SHA, List.of(span("a", 0, 1200, 2), span("m", 1000, 2400, 21)), "MAPPED"), SHA));
        assertThrows(java.io.IOException.class, () -> MediaDevDubFaceRenderer.poses(
                timing(SHA, List.of(span("a", 0, 1200, 2)), "TEMPO_MAPPING_UNAVAILABLE"), SHA));
    }

    @Test void rendersDistinctAuthoredMouthShapes() {
        var open = MediaDevDubFaceRenderer.patch(2);
        var closed = MediaDevDubFaceRenderer.patch(21);
        var rounded = MediaDevDubFaceRenderer.patch(8);
        assertNotEquals(open.getRGB(32, 12), closed.getRGB(32, 12));
        assertNotEquals(open.getRGB(15, 20), rounded.getRGB(15, 20));
        assertThrows(IllegalArgumentException.class, () -> MediaDevDubFaceRenderer.patch(99));
    }

    @Test void treatsIpaStressAsNeutralAndStillRejectsUnknownPhonemes() throws Exception {
        var document = timing(SHA, List.of(span("ˈ", 0, 1200, null), span("o", 1200, 2400, 8),
                span("ˌ", 2400, 3600, null)), "PARTIALLY_MAPPED");
        assertArrayEquals(new int[] {0, 8, 0}, java.util.Arrays.copyOf(MediaDevDubFaceRenderer.poses(document, SHA), 3));
        var failure = assertThrows(MediaDevDubFaceRenderer.PoseValidationException.class, () -> MediaDevDubFaceRenderer.poses(
                timing(SHA, List.of(span("ɬ", 0, 1200, null)), "PARTIALLY_MAPPED"), SHA));
        assertEquals("UNMAPPED_SYMBOL", failure.reason());
        var tempo = assertThrows(MediaDevDubFaceRenderer.PoseValidationException.class, () -> MediaDevDubFaceRenderer.poses(
                timing(SHA, List.of(), "TEMPO_MAPPING_UNAVAILABLE"), SHA));
        assertEquals("TEMPO_MAPPING_UNAVAILABLE", tempo.reason());
    }

    @Test void rejectsMissingOrWrongDecodedMouthFrames() throws Exception {
        int[] poses = new int[130];
        java.util.Arrays.fill(poses, 2);
        var patch = MediaDevDubFaceRenderer.patch(2);
        byte[] rgb = new byte[130 * 64 * 40 * 3];
        for (int frame = 0, offset = 0; frame < 130; frame++) {
            for (int y = 0; y < 40; y++) for (int x = 0; x < 64; x++) {
                int pixel = patch.getRGB(x, y);
                rgb[offset++] = (byte) (pixel >> 16);
                rgb[offset++] = (byte) (pixel >> 8);
                rgb[offset++] = (byte) pixel;
            }
        }
        MediaDevDubFaceRenderer.requireMouthReadback(rgb, poses);
        assertThrows(java.io.IOException.class, () -> MediaDevDubFaceRenderer.requireMouthReadback(
                java.util.Arrays.copyOf(rgb, rgb.length - 1), poses));
        poses[17] = 21;
        var failure = assertThrows(java.io.IOException.class, () -> MediaDevDubFaceRenderer.requireMouthReadback(rgb, poses));
        assertTrue(failure.getMessage().contains("frame 17"));
    }

    @Test void rendersPinnedFaceThroughRealFfmpegWithoutChangingAudioOrClock() throws Exception {
        Path ffmpeg = testTool("FFMPEG", "/usr/bin/ffmpeg"), ffprobe = testTool("FFPROBE", "/usr/bin/ffprobe");
        assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe));
        Path root = Path.of("").toAbsolutePath();
        Path relative = Path.of("examples/media-reference-pack");
        while (root != null && !Files.isDirectory(root.resolve(relative))) root = root.getParent();
        assertNotNull(root);
        Path pack = root.resolve(relative);
        Path face = pack.resolve("j16-animated-stock-v4/source.mp4");
        Path audio = pack.resolve("j16-animated-stock-v4/stock-speech.wav");
        Path captions = work.resolve("captions.vtt");
        Files.writeString(captions, "WEBVTT\n\n00:00:00.000 --> 00:00:06.000\nStock narration\n\n");
        Path baseline = work.resolve("baseline.mp4"), output = work.resolve("animated.mp4");
        MediaDevDubVideoMuxer.muxVerified(ffmpeg, ffprobe, face, audio, audio, captions, baseline, "0".repeat(64), () -> {});
        String sha = MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(audio));
        int[] poses = {2, 0, 4, 6, 7, 8, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21};
        var spans = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < poses.length; i++) {
            spans.add(span("a", i * 9750L, (i + 1) * 9750L, poses[i]));
        }
        var document = timing(sha, spans, "MAPPED");
        var measured = MediaDevDubFaceRenderer.renderVerified(ffmpeg, ffprobe, face, baseline, audio, document,
                output, () -> {}, "1".repeat(64));
        assertEquals("MATCHED", measured.get("audioReadback"));
        assertEquals("MATCHED", measured.get("captionReadback"));
        assertEquals("MATCHED", measured.get("videoTimelineReadback"));
        assertEquals("MATCHED", measured.get("authoredMouthPixelReadback"));
        assertEquals("NOT_ESTABLISHED", measured.get("visualSyncQualification"));
        byte[] frame = MediaDevDubVideoMuxer.run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-ss", "0.1", "-i",
                output.toString(), "-frames:v", "1", "-pix_fmt", "rgb24", "-f", "rawvideo", "-"),
                work, () -> {}, null, 0, 640 * 360 * 3);
        assertEquals(640 * 360 * 3, frame.length);
        // The authored open mouth occupies pixels outside the neutral closed pose.
        int offset = (211 * 640 + 320) * 3;
        assertTrue((frame[offset] & 255) < 120 && (frame[offset + 1] & 255) < 100);
    }

    /** Optional test-only binary selection, with an exact digest for each extracted recorder tool. */
    private static Path testTool(String name, String defaultPath) throws Exception {
        String path = System.getenv("MEDIA_DEV_TEST_RECORDER_" + name);
        String digest = System.getenv("MEDIA_DEV_TEST_RECORDER_" + name + "_SHA256");
        if (path == null && digest == null) return Path.of(defaultPath);
        assertNotNull(path);
        assertNotNull(digest);
        assertTrue(digest.matches("[0-9a-f]{64}"));
        Path selected = Path.of(path);
        assertTrue(selected.isAbsolute());
        assertEquals(digest, MediaDevProjectRenderRuntime.sha256Hex(Files.readAllBytes(selected)));
        return selected;
    }
}
