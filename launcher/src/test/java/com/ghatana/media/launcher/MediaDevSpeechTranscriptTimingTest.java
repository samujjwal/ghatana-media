package com.ghatana.media.launcher;

import com.ghatana.stt.local.LocalWhisperCppRunner.Segment;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevSpeechTranscriptTimingTest {
    @Test
    void wordEstimatesRequireExactTextAudioModelAndSourceClock() {
        var pcm = new com.ghatana.stt.local.PcmWav.Pcm(new short[24_000], 24_000);
        byte[] wav = com.ghatana.stt.local.PcmWav.encode(com.ghatana.stt.local.PcmWav.resample(pcm, 16_000));
        String textHash = com.ghatana.stt.local.WhisperWordAlignment.sha256("Hello world".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String audioHash = com.ghatana.stt.local.WhisperWordAlignment.sha256(wav);
        var transcript = new com.ghatana.stt.local.LocalWhisperCppRunner.Transcription("Hello world", List.of(), "en", "a".repeat(64), 1);
        var words = List.of(new com.ghatana.stt.local.WhisperWordAlignment.Word("hello", 0, 400, .9),
                new com.ghatana.stt.local.WhisperWordAlignment.Word("world", 400, 900, .9));
        var valid = new com.ghatana.stt.local.WhisperWordAlignment.Result(textHash, audioHash, "a".repeat(64),
                "b".repeat(64), words);
        var timed = new com.ghatana.stt.local.LocalWhisperCppRunner.TimedTranscription(transcript, java.util.Optional.of(valid));
        assertThat(MediaDevSpeechRuntime.wordTimingDocument(timed, wav, pcm)).containsEntry("status", "ESTIMATED");
        assertThat(MediaDevSpeechRuntime.wordTimingDocument(timed, new byte[44], pcm)).containsEntry("status", "UNAVAILABLE");
        var shortSource = new com.ghatana.stt.local.PcmWav.Pcm(new short[12_000], 24_000);
        assertThat(MediaDevSpeechRuntime.wordTimingDocument(timed, wav, shortSource)).containsEntry("status", "UNAVAILABLE");
        var changed = new com.ghatana.stt.local.WhisperWordAlignment.Result(textHash, audioHash, "c".repeat(64),
                "b".repeat(64), words);
        var wrongModel = new com.ghatana.stt.local.LocalWhisperCppRunner.TimedTranscription(transcript, java.util.Optional.of(changed));
        assertThat(MediaDevSpeechRuntime.wordTimingDocument(wrongModel, wav, pcm)).containsEntry("status", "UNAVAILABLE");
    }

    @Test
    void boundsOnlyTheFinalEndAndPreservesTheRawEstimate() {
        var result = MediaDevSpeechRuntime.boundTranscriptTiming(List.of(
                new Segment(0, 2000, "first"), new Segment(2000, 6980, "last")), 24000, 156000);
        assertThat(result.segments()).containsExactly(new Segment(0, 2000, "first"), new Segment(2000, 6500, "last"));
        assertThat(result.adjustment()).containsEntry("status", "FINAL_END_BOUNDED_TO_SOURCE_PCM")
                .containsEntry("rawEndMillis", 6980L).containsEntry("boundedEndMillis", 6500L)
                .containsEntry("sourceSampleFrames", 156000).containsEntry("segmentIndex", 1);
    }

    @Test
    void keepsValidOffsetsAndUsesTheExactSampleClockCeiling() {
        var valid = MediaDevSpeechRuntime.boundTranscriptTiming(List.of(new Segment(0, 6500, "text")), 24000, 156000);
        assertThat(valid.segments()).containsExactly(new Segment(0, 6500, "text"));
        assertThat(valid.adjustment()).isEmpty();
        var fractional = MediaDevSpeechRuntime.boundTranscriptTiming(List.of(new Segment(0, 1002, "text")), 24000, 24001);
        assertThat(fractional.segments()).containsExactly(new Segment(0, 1001, "text"));
    }

    @Test
    void rejectsUnboundedOverlappingEmptyAndEarlierOverruns() {
        for (List<Segment> raw : List.of(
                List.of(new Segment(0, 7501, "too long")),
                List.of(new Segment(6500, 6600, "outside")),
                List.of(new Segment(0, 0, "empty")),
                List.of(new Segment(0, 2000, "first"), new Segment(1999, 3000, "overlap")),
                List.of(new Segment(0, 6600, "earlier"), new Segment(6600, 6700, "last")),
                List.<Segment>of())) {
            assertThatThrownBy(() -> MediaDevSpeechRuntime.boundTranscriptTiming(raw, 24000, 156000))
                    .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
        }
        var limit = MediaDevSpeechRuntime.boundTranscriptTiming(List.of(new Segment(0, 7500, "limit")), 24000, 156000);
        assertThat(limit.segments()).containsExactly(new Segment(0, 6500, "limit"));
    }
}
