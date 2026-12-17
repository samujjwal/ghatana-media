package com.ghatana.media.launcher;

import com.ghatana.stt.local.WhisperWordAlignment;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Projects exact-match ASR estimates onto the placed dub clock. No word boundaries are inferred from text length. */
final class MediaDevDubWordTiming {
    private MediaDevDubWordTiming() { }

    static String expectedText(List<MediaDevTranslationRuntime.Segment> segments) {
        return String.join(" ", segments.stream().map(MediaDevTranslationRuntime.Segment::text).toList());
    }

    static Map<String, Object> kokoro(List<MediaDevDubTiming.Placed> placed,
                                      List<MediaDevDubbingRuntime.Synthesized> synthesized,
                                      List<MediaDevTranslationRuntime.Segment> translated,
                                      Map<String, Object> audioRef, Map<String, Object> transcriptRef) {
        if (placed.size() != synthesized.size() || placed.size() != translated.size()) {
            return unavailable("INPUT_BINDING_MISMATCH");
        }
        List<Map<String, Object>> segments = new ArrayList<>();
        for (int i = 0; i < placed.size(); i++) {
            var p = placed.get(i);
            var s = synthesized.get(i);
            var t = translated.get(i);
            var timing = s.timing();
            if (!p.segmentId().equals(t.segmentId())) return unavailable("INPUT_BINDING_MISMATCH");
            if (timing == null || timing.words().isEmpty()) return unavailable("NO_ENGINE_WORD_ALIGNMENT");
            String textHash = MediaDevProjectRenderRuntime.sha256Hex(t.text().getBytes(StandardCharsets.UTF_8));
            String wavHash = MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubTiming.encodeWav(s.samples()));
            if (!textHash.equals(timing.textSha256()) || !wavHash.equals(timing.wavSha256())) {
                return unavailable("INPUT_BINDING_MISMATCH");
            }
            if (p.tempoFactor() != 1.0 || !Arrays.equals(p.samples(), s.samples())) {
                return unavailable("TEMPO_MAPPING_UNAVAILABLE");
            }
            List<String> expected = WhisperWordAlignment.normalizedWords(t.text());
            if (expected.size() != timing.words().size()) return unavailable("INPUT_BINDING_MISMATCH");
            List<Map<String, Object>> words = new ArrayList<>();
            long offset = p.placedStartMillis() * (MediaDevDubTiming.SAMPLE_RATE / 1000);
            int previousEnd = 0;
            for (int j = 0; j < timing.words().size(); j++) {
                var word = timing.words().get(j);
                if (!expected.get(j).equals(WhisperWordAlignment.normalizedWords(word.text()).stream()
                        .findFirst().orElse("")) || word.firstSpan() < previousEnd
                        || word.endSpanExclusive() <= word.firstSpan() || word.endSpanExclusive() > timing.spans().size()) {
                    return unavailable("INPUT_BINDING_MISMATCH");
                }
                long from = timing.spans().get(word.firstSpan()).startSample();
                long to = timing.spans().get(word.endSpanExclusive() - 1).endSampleExclusive();
                if (from < 0 || to <= from || to > s.samples().length) return unavailable("INPUT_BINDING_MISMATCH");
                words.add(Map.of("text", word.text(), "startTick", offset + from, "endTickExclusive", offset + to));
                previousEnd = word.endSpanExclusive();
            }
            segments.add(Map.of("segmentId", p.segmentId(), "textSha256", textHash,
                    "synthesizedWavSha256", wavHash, "weightsSha256", s.weightsSha256(), "words", List.copyOf(words)));
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", "KOKORO_PREDICTED_TOKEN_WORD_BOUNDARIES");
        view.put("ticksPerSecond", MediaDevDubTiming.SAMPLE_RATE);
        view.put("audio", audioRef);
        view.put("translatedTranscript", transcriptRef);
        view.put("segments", List.copyOf(segments));
        view.put("note", "Boundaries use Kokoro English G2P tokens and predicted phoneme durations on the exact "
                + "synthesized PCM clock. They are model estimates, not acoustic forced alignment or observed lip sync.");
        return view;
    }

    static Map<String, Object> view(List<MediaDevDubTiming.Placed> placed,
                                    List<MediaDevTranslationRuntime.Segment> translated,
                                    Map<String, Object> audioRef, Map<String, Object> transcriptRef,
                                    byte[] asrInput, WhisperWordAlignment.Result result, String rightsEvidence) {
        if (result == null) return unavailable("NO_EXACT_CONFIDENT_MATCH");
        String expected = expectedText(translated);
        if (placed.size() != translated.size()
                || !result.textSha256().equals(WhisperWordAlignment.sha256(expected.getBytes(StandardCharsets.UTF_8)))
                || !result.inputWavSha256().equals(WhisperWordAlignment.sha256(asrInput))) {
            return unavailable("INPUT_BINDING_MISMATCH");
        }
        int at = 0;
        List<Map<String, Object>> segments = new ArrayList<>();
        for (int i = 0; i < placed.size(); i++) {
            var p = placed.get(i);
            var t = translated.get(i);
            if (!p.segmentId().equals(t.segmentId())) return unavailable("INPUT_BINDING_MISMATCH");
            List<String> expectedWords = WhisperWordAlignment.normalizedWords(t.text());
            if (expectedWords.isEmpty()) return unavailable("NO_EXACT_CONFIDENT_MATCH");
            List<Map<String, Object>> words = new ArrayList<>();
            long start = p.placedStartMillis() * 24;
            long end = start + p.samples().length;
            for (String expectedWord : expectedWords) {
                if (at >= result.words().size()) return unavailable("INPUT_BINDING_MISMATCH");
                var word = result.words().get(at++);
                long from = word.startMillis() * 24, to = word.endMillis() * 24;
                if (!expectedWord.equals(word.text()) || from < start || to > end || to <= from) {
                    return unavailable("OUTSIDE_PLACED_SEGMENT");
                }
                words.add(Map.of("text", word.text(), "startTick", from, "endTickExclusive", to,
                        "minimumTokenProbability", word.minimumTokenProbability()));
            }
            segments.add(Map.of("segmentId", p.segmentId(), "words", List.copyOf(words)));
        }
        if (at != result.words().size()) return unavailable("INPUT_BINDING_MISMATCH");
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", "ASR_ESTIMATED_EXACT_TEXT_MATCH");
        view.put("ticksPerSecond", MediaDevDubTiming.SAMPLE_RATE);
        view.put("audio", audioRef);
        view.put("translatedTranscript", transcriptRef);
        view.put("asrInputWavSha256", result.inputWavSha256());
        view.put("textSha256", result.textSha256());
        view.put("modelSha256", result.modelSha256());
        view.put("runtimeSha256", result.runtimeSha256());
        view.put("rightsEvidence", rightsEvidence);
        view.put("segments", List.copyOf(segments));
        view.put("note", "Whisper token timestamps and probabilities are estimates. Exact normalized text matching "
                + "does not establish forced alignment or observed visual lip synchronization.");
        return view;
    }

    static Map<String, Object> unavailable(String status) {
        return Map.of("status", status, "note", "No word boundaries were established for the placed audio.");
    }
}
