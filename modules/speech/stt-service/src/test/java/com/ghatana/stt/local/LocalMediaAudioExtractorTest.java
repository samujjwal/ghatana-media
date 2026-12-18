package com.ghatana.stt.local;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalMediaAudioExtractorTest {
    private static final String REPORT = """
            {"streams":[{"index":1,"sample_rate":"24000","time_base":"1/24000","start_pts":100,"duration_ts":1500}],
             "frames":[{"stream_index":1,"pts":100,"duration":1024,"nb_samples":1024},
                       {"stream_index":1,"pts":1124,"duration":476,"nb_samples":1024}]}
            """;

    @Test void permitsOnlyFinalPaddingAndRetainsStreamOrigin() {
        assertThat(LocalMediaAudioExtractor.measuredSpan(REPORT.getBytes(StandardCharsets.UTF_8)))
                .contains(new LocalMediaAudioExtractor.AudioSpan(100, 1500, 24_000));
    }

    @Test void noClockForUnprovenSamplesOrAmbiguousTimestamps() {
        for (String invalid : new String[] {
                "{}", "broken", REPORT.replace("1/24000", "1/1000"),
                REPORT.replace("1124", "1123"), REPORT.replace("1124", "1125"),
                REPORT.replace("1124", "1124.5"), REPORT.replace("1124", "null"),
                REPORT.replace("1500", "1501"), REPORT.replace("1500", "1499"),
                REPORT.replace("1500", "9223372036854775807"), REPORT.replace("1500", "9223372036854775808"),
                REPORT.replace("\"index\":1", "\"index\":2"), REPORT.replace("\"start_pts\":100", "\"start_pts\":99"),
                REPORT.replace("\"nb_samples\":1024", "\"nb_samples\":1025"),
                REPORT.replace("476", "1025"), REPORT.replace("476", "0") }) {
            assertThat(LocalMediaAudioExtractor.measuredSpan(invalid.getBytes(StandardCharsets.UTF_8)))
                    .as(invalid).isEmpty();
        }
    }

    @Test void expiredBudgetRefusesBeforeStartingAProcess() {
        var extractor = LocalMediaAudioExtractor.forExecutable(
                java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java"), Duration.ofSeconds(2));
        assertThatThrownBy(() -> extractor.extract(new byte[32], Duration.ZERO, () -> false, null))
                .isInstanceOfSatisfying(LocalSpeechException.class,
                        error -> assertThat(error.code()).isEqualTo(LocalSpeechException.Code.TIMEOUT));
    }
}
