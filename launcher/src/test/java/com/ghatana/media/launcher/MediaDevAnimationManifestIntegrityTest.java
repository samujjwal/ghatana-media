package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevAnimationManifestIntegrityTest {
    @Test
    void storedFrameRowsMustMatchTheCommittedDigestAndExactEncodedClock() {
        Map<String, Object> profile = Map.of("frameCount", 2, "fpsNumerator", 30_000, "fpsDenominator", 1_001);
        String png = "a".repeat(64);
        String pixel = "b".repeat(64);
        Map<String, Object> first = frame(0, 0, png, pixel);
        Map<String, Object> second = frame(1, 1_001, png, pixel);
        String setDigest = MediaDevProjectRenderRuntime.sha256Hex("0:" + png + ":" + pixel + "\n1:" + png + ":" + pixel + "\n");
        var document = new LinkedHashMap<String, Object>();
        document.put("frameSetSha256", setDigest);
        document.put("frames", List.of(first, second));
        assertThat(MediaDevAnimationRuntime.matchesFrameManifest(document, profile)).isTrue();

        for (List<Map<String, Object>> changed : List.of(
                List.of(second, first),
                List.of(first, frame(1, 1_002, png, pixel)),
                List.of(first, frame(1, 1_001, "c".repeat(64), pixel)),
                List.of(first))) {
            document.put("frames", changed);
            assertThat(MediaDevAnimationRuntime.matchesFrameManifest(document, profile)).isFalse();
        }
    }

    private static Map<String, Object> frame(int index, long ticks, String png, String pixel) {
        return Map.of("index", index, "ptsTicks", ticks, "pngSha256", png, "pixelSha256", pixel);
    }
}
