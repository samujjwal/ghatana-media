package com.ghatana.media.launcher;

import com.ghatana.tts.local.KokoroPhonemeTiming;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevDubTempoAlignmentTest {
    @TempDir Path temp;

    // A deterministic, changing harmonic signal, unrelated to any qualification recording.
    private static short[] signal(long seed) {
        Random random = new Random(seed);
        short[] samples = new short[4 * 24000];
        double phase = 0;
        for (int i = 0; i < samples.length; i++) {
            double t = i / 24000.0;
            double frequency = 170 + 65 * Math.sin(2 * Math.PI * .83 * t)
                    + 30 * Math.sin(2 * Math.PI * 1.73 * t + seed);
            phase += 2 * Math.PI * frequency / 24000;
            double envelope = Math.max(0, .6 + Math.sin(2 * Math.PI * 2.7 * t)
                    + .5 * Math.sin(2 * Math.PI * 5.3 * t));
            double value = 0;
            for (int k = 1; k <= 11; k++) {
                value += Math.sin(k * phase + .4 * k * seed)
                        * (.6 + .4 * Math.sin(2 * Math.PI * (.7 + k * .23) * t + k * seed)) / k;
            }
            samples[i] = (short) Math.max(-32768, Math.min(32767, 6000 * envelope * (value + .04 * random.nextGaussian())));
        }
        return samples;
    }

    private static byte[] bytes(short[] samples) {
        ByteBuffer b = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.asShortBuffer().put(samples);
        return b.array();
    }

    private short[] tempo(short[] source) throws Exception {
        Path input = temp.resolve("input.raw"), output = temp.resolve("output.raw");
        Files.write(input, bytes(source));
        Process process;
        try {
            process = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "s16le",
                    "-ar", "24000", "-ac", "1", "-i", input.toString(), "-af", "atempo=1.2",
                    "-f", "s16le", output.toString()).redirectErrorStream(true).start();
        } catch (java.io.IOException unavailable) {
            Assumptions.abort("FFmpeg is not installed");
            return null;
        }
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        byte[] raw = Files.readAllBytes(output);
        short[] result = new short[raw.length / 2];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(result);
        return result;
    }

    @Test void mapsActualTempoOutputAndRejectsUnrelatedOrUnsupportedAudio() throws Exception {
        short[] source = signal(1), target = tempo(source);
        var mapping = MediaDevDubTempoAlignment.align(source, target, 1.2).orElseThrow();
        assertThat(mapping.map(0)).isZero();
        assertThat(mapping.map(source.length)).isEqualTo(target.length);
        long last = 0;
        for (int i = 240; i < source.length; i += 240) {
            long mapped = mapping.map(i);
            assertThat(mapped).isGreaterThanOrEqualTo(last);
            assertThat(Math.abs(mapped - i / 1.2)).isLessThan(2400);
            last = mapped;
        }
        assertThatThrownBy(() -> mapping.map(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(MediaDevDubTempoAlignment.align(source, tempo(signal(3)), 1.2)).isEmpty();
        assertThat(MediaDevDubTempoAlignment.align(new short[96000], new short[80000], 1.2)).isEmpty();
        assertThat(MediaDevDubTempoAlignment.align(source, target, 1.3)).isEmpty();
        assertThat(MediaDevDubTempoAlignment.align(source, new short[1000], 1.2)).isEmpty();
    }

    @Test void projectsTokenAndWordEstimatesOnlyForMatchedAdjustedPcm() throws Exception {
        short[] source = signal(1), target = tempo(source);
        String text = "hola mundo";
        var timing = new KokoroPhonemeTiming(
                MediaDevProjectRenderRuntime.sha256Hex(text.getBytes(StandardCharsets.UTF_8)),
                MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubTiming.encodeWav(source)),
                List.of(new KokoroPhonemeTiming.Span("a", 0, 48000),
                        new KokoroPhonemeTiming.Span("u", 48000, 96000)),
                List.of(new KokoroPhonemeTiming.Word("hola", 0, 1), new KokoroPhonemeTiming.Word("mundo", 1, 2)));
        var synthesis = new MediaDevDubbingRuntime.Synthesized(source, "weights", timing);
        var placed = new MediaDevDubTiming.Placed("s", 100, 3500, 3400, 4000, 1.2,
                MediaDevDubTiming.millis(target.length), 100, 100 + MediaDevDubTiming.millis(target.length),
                MediaDevDubTiming.Fit.TEMPO_ADJUSTED, 0, target);
        var translated = new MediaDevTranslationRuntime.Segment("s", 100, 3500, "", text);
        var mappings = MediaDevDubTempoAlignment.forSegments(List.of(placed), List.of(synthesis));
        var words = MediaDevDubWordTiming.kokoro(List.of(placed), List.of(synthesis), List.of(translated),
                Map.of(), Map.of(), mappings);
        assertThat(words.get("status")).isEqualTo("KOKORO_ACOUSTICALLY_ESTIMATED_TOKEN_WORD_BOUNDARIES");
        var phonetic = MediaDevDubPhoneticTiming.view(List.of(placed), List.of(synthesis), List.of(translated),
                Map.of(), "track", "es", mappings);
        var segment = (Map<?, ?>) ((List<?>) phonetic.get("segments")).getFirst();
        assertThat(segment.get("status")).isEqualTo("MAPPED");
        assertThat(segment.get("timingBasis")).isEqualTo("ACOUSTICALLY_ESTIMATED_TEMPO_MAPPING");
        var spans = (List<?>) segment.get("spans");
        assertThat(((Map<?, ?>) spans.getLast()).get("endTickExclusive")).isEqualTo(2400L + target.length);
    }
}
