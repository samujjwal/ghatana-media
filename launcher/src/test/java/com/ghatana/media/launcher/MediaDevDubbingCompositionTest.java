package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MediaDevDubbingCompositionTest {
    private static final String ENCODER_PIN = MediaDevCompositeRenderRuntime.RECORDER_FFMPEG_PIN_ENV;
    private static final String PROBE_PIN = MediaDevCompositeRenderRuntime.RECORDER_FFPROBE_PIN_ENV;
    private static final String RENDER_ENCODER = MediaDevProjectRenderRuntime.FFMPEG_ENV;
    private static final String RENDER_PROBE = MediaDevProjectRenderRuntime.FFPROBE_ENV;
    private static final String RECORDER_ENCODER = MediaDevDubbingComposition.RECORDER_FFMPEG;
    private static final String RECORDER_PROBE = MediaDevDubbingComposition.RECORDER_FFPROBE;

    @Test void usesExistingRenderToolsUnlessDedicatedProtectedToolsAreConfigured() {
        var legacy = MediaDevDubbingComposition.recorderTools(Map.of(RENDER_ENCODER, "/render/ffmpeg", RENDER_PROBE, "/render/ffprobe"));
        assertEquals(Path.of("/render/ffmpeg"), legacy.ffmpeg());
        var separate = MediaDevDubbingComposition.recorderTools(Map.of(RENDER_ENCODER, "/render/ffmpeg",
                RENDER_PROBE, "/render/ffprobe", RECORDER_ENCODER, "/protected/ffmpeg", RECORDER_PROBE, "/protected/ffprobe",
                ENCODER_PIN, "a".repeat(64), PROBE_PIN, "b".repeat(64)));
        assertEquals(Path.of("/protected/ffmpeg"), separate.ffmpeg());
        assertEquals(Path.of("/protected/ffprobe"), separate.ffprobe());
    }

    @Test void rejectsPartialOrUnpinnedDedicatedTools() {
        assertThrows(IllegalArgumentException.class, () -> MediaDevDubbingComposition.recorderTools(
                Map.of(RECORDER_ENCODER, "/protected/ffmpeg")));
        assertThrows(IllegalArgumentException.class, () -> MediaDevDubbingComposition.recorderTools(
                Map.of(RECORDER_ENCODER, "/protected/ffmpeg", RECORDER_PROBE, "/protected/ffprobe")));
        assertThrows(IllegalArgumentException.class, () -> MediaDevDubbingComposition.recorderTools(
                Map.of(RECORDER_ENCODER, "/protected/../ffmpeg", RECORDER_PROBE, "/protected/ffprobe",
                        ENCODER_PIN, "a".repeat(64), PROBE_PIN, "b".repeat(64))));
        assertThrows(IllegalArgumentException.class, () -> MediaDevDubbingComposition.recorderTools(
                Map.of(RENDER_ENCODER, "/render/ffmpeg", RENDER_PROBE, "/render/ffprobe", ENCODER_PIN, "a".repeat(64))));
    }
}
