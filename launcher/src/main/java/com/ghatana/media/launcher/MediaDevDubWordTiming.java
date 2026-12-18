package com.ghatana.media.launcher;

import com.ghatana.stt.local.WhisperWordAlignment;
import com.ghatana.stt.local.PcmWav;
import com.ghatana.stt.local.LocalSpeechException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
        return kokoro(placed, synthesized, translated, audioRef, transcriptRef,
                MediaDevDubTempoAlignment.forSegments(placed, synthesized));
    }

    static Map<String, Object> kokoro(List<MediaDevDubTiming.Placed> placed,
                                      List<MediaDevDubbingRuntime.Synthesized> synthesized,
                                      List<MediaDevTranslationRuntime.Segment> translated,
                                      Map<String, Object> audioRef, Map<String, Object> transcriptRef,
                                      List<Optional<MediaDevDubTempoAlignment.Mapping>> mappings) {
        if (placed.size() != synthesized.size() || placed.size() != translated.size()
                || placed.size() != mappings.size()) return unavailable("INPUT_BINDING_MISMATCH");
        boolean adjusted = false;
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
            boolean unchanged = p.tempoFactor() == 1.0 && Arrays.equals(p.samples(), s.samples());
            var mapping = mappings.get(i);
            if (!unchanged && (p.tempoFactor() == 1.0 || mapping.isEmpty())) {
                return unavailable("TEMPO_MAPPING_UNAVAILABLE");
            }
            adjusted |= !unchanged;
            List<String> expected = WhisperWordAlignment.normalizedWords(t.text());
            if (expected.size() != timing.words().size()) return unavailable("INPUT_BINDING_MISMATCH");
            List<Map<String, Object>> words = new ArrayList<>();
            long offset = p.placedStartMillis() * (MediaDevDubTiming.SAMPLE_RATE / 1000);
            int previousEnd = 0;
            long previousSampleEnd = 0;
            for (int j = 0; j < timing.words().size(); j++) {
                var word = timing.words().get(j);
                if (!List.of(expected.get(j)).equals(WhisperWordAlignment.normalizedWords(word.text()))
                        || word.firstSpan() < previousEnd || word.firstSpan() < 0
                        || word.endSpanExclusive() <= word.firstSpan() || word.endSpanExclusive() > timing.spans().size()) {
                    return unavailable("INPUT_BINDING_MISMATCH");
                }
                long from = timing.spans().get(word.firstSpan()).startSample();
                long to = timing.spans().get(word.endSpanExclusive() - 1).endSampleExclusive();
                if (from < previousSampleEnd || to <= from || to > s.samples().length) {
                    return unavailable("INPUT_BINDING_MISMATCH");
                }
                long cursor = from;
                for (int k = word.firstSpan(); k < word.endSpanExclusive(); k++) {
                    var span = timing.spans().get(k);
                    if (span.startSample() != cursor || span.endSampleExclusive() <= cursor
                            || span.endSampleExclusive() > s.samples().length) return unavailable("INPUT_BINDING_MISMATCH");
                    cursor = span.endSampleExclusive();
                }
                long startTick = unchanged ? from : mapping.orElseThrow().map(from);
                long endTick = unchanged ? to : mapping.orElseThrow().map(to);
                if (endTick <= startTick) return unavailable("TEMPO_MAPPING_UNAVAILABLE");
                words.add(Map.of("text", word.text(), "startTick", offset + startTick, "endTickExclusive", offset + endTick));
                previousEnd = word.endSpanExclusive();
                previousSampleEnd = to;
            }
            segments.add(Map.of("segmentId", p.segmentId(), "textSha256", textHash,
                    "synthesizedWavSha256", wavHash, "weightsSha256", s.weightsSha256(), "words", List.copyOf(words)));
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", adjusted ? "KOKORO_ACOUSTICALLY_ESTIMATED_TOKEN_WORD_BOUNDARIES"
                : "KOKORO_PREDICTED_TOKEN_WORD_BOUNDARIES");
        view.put("ticksPerSecond", MediaDevDubTiming.SAMPLE_RATE);
        view.put("audio", audioRef);
        view.put("translatedTranscript", transcriptRef);
        view.put("segments", List.copyOf(segments));
        view.put("note", "Boundaries use Kokoro G2P word spans and predicted phoneme durations. "
                + "Tempo-adjusted boundaries use estimated acoustic correspondence between actual PCM streams. "
                + "They are not independent forced alignment or observed lip sync.");
        return view;
    }

    static Map<String, Object> view(List<MediaDevDubTiming.Placed> placed,
                                    List<MediaDevTranslationRuntime.Segment> translated,
                                    Map<String, Object> audioRef, Map<String, Object> transcriptRef,
                                    byte[] registeredWav, byte[] asrInput, WhisperWordAlignment.Result result,
                                    String rightsEvidence) {
        if (result == null) return unavailable("NO_EXACT_CONFIDENT_MATCH");
        String expected = expectedText(translated);
        if (placed.size() != translated.size() || registeredWav == null || asrInput == null
                || !WhisperWordAlignment.sha256(registeredWav).equals(audioRef.get("sha256"))
                || !result.textSha256().equals(WhisperWordAlignment.sha256(expected.getBytes(StandardCharsets.UTF_8)))
                || !result.inputWavSha256().equals(WhisperWordAlignment.sha256(asrInput))) {
            return unavailable("INPUT_BINDING_MISMATCH");
        }
        // The recognizer runs on a deterministic 16 kHz conversion of the registered
        // 24 kHz track. Bind both clocks before projecting any word timestamps.
        try {
            var pcm = PcmWav.decode(registeredWav);
            if (pcm.sampleRate() != MediaDevDubTiming.SAMPLE_RATE
                    || !Arrays.equals(asrInput, PcmWav.encode(PcmWav.resample(pcm, 16_000)))) {
                return unavailable("INPUT_BINDING_MISMATCH");
            }
            for (var segment : placed) {
                long offset = segment.placedStartMillis() * (MediaDevDubTiming.SAMPLE_RATE / 1000);
                if (offset < 0 || offset + segment.samples().length > pcm.samples().length) {
                    return unavailable("INPUT_BINDING_MISMATCH");
                }
                for (int i = 0; i < segment.samples().length; i++) {
                    if (pcm.samples()[(int) offset + i] != segment.samples()[i]) {
                        return unavailable("INPUT_BINDING_MISMATCH");
                    }
                }
            }
        } catch (LocalSpeechException invalid) {
            return unavailable("INPUT_BINDING_MISMATCH");
        }
        int at = 0;
        long previousEnd = 0;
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
                if (!expectedWord.equals(word.text()) || from < start || from < previousEnd || to > end || to <= from
                        || !Double.isFinite(word.minimumTokenProbability()) || word.minimumTokenProbability() < .5
                        || word.minimumTokenProbability() > 1) {
                    return unavailable("OUTSIDE_PLACED_SEGMENT");
                }
                words.add(Map.of("text", word.text(), "startTick", from, "endTickExclusive", to,
                        "minimumTokenProbability", word.minimumTokenProbability()));
                previousEnd = to;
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
        view.put("timingBasis", result.timingBasis());
        view.put("rightsEvidence", rightsEvidence);
        view.put("segments", List.copyOf(segments));
        view.put("note", "Whisper timestamps and token probabilities are estimates. Exact normalized text matching "
                + "does not establish forced alignment or observed visual lip synchronization.");
        return view;
    }

    static Map<String, Object> unavailable(String status) {
        return Map.of("status", status, "note", "No word boundaries were established for the placed audio.");
    }
}
