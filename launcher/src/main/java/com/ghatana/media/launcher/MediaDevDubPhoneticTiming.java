package com.ghatana.media.launcher;

import com.ghatana.tts.local.KokoroPhonemeTiming;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Model-predicted phonetic timing. Composite token approximations are explicitly marked. */
final class MediaDevDubPhoneticTiming {
    private static final String MAPPING_SOURCE =
            "https://learn.microsoft.com/en-us/azure/ai-services/speech-service/how-to-speech-synthesis-viseme";
    private static final String LOCALE_MAPPING_SOURCE =
            "https://learn.microsoft.com/en-us/azure/ai-services/speech-service/speech-ssml-phonetic-sets";
    private static final Map<String, Integer> VISEMES = Map.ofEntries(
            Map.entry("æ", 1), Map.entry("ə", 1), Map.entry("ʌ", 1), Map.entry("ɑ", 2), Map.entry("ɔ", 3),
            Map.entry("ɛ", 4), Map.entry("ʊ", 4), Map.entry("ɝ", 5), Map.entry("j", 6), Map.entry("i", 6),
            Map.entry("ɪ", 6), Map.entry("w", 7), Map.entry("u", 7), Map.entry("o", 8), Map.entry("aʊ", 9),
            Map.entry("ɔɪ", 10), Map.entry("aɪ", 11), Map.entry("h", 12), Map.entry("ɹ", 13), Map.entry("l", 14),
            Map.entry("s", 15), Map.entry("z", 15), Map.entry("ʃ", 16), Map.entry("tʃ", 16), Map.entry("dʒ", 16),
            Map.entry("ʒ", 16), Map.entry("ð", 17), Map.entry("f", 18), Map.entry("v", 18), Map.entry("d", 19),
            Map.entry("t", 19), Map.entry("n", 19), Map.entry("θ", 19), Map.entry("k", 20), Map.entry("g", 20),
            Map.entry("ŋ", 20), Map.entry("p", 21), Map.entry("b", 21), Map.entry("m", 21));

    // Spanish es-ES IPA entries from the locale table. Affricates retain their
    // individual model-token intervals to represent the published 19,16 sequence.
    private static final Map<String, Integer> SPANISH_VISEMES = Map.ofEntries(
            Map.entry("a", 2), Map.entry("i", 6), Map.entry("e", 4), Map.entry("o", 8), Map.entry("u", 7),
            Map.entry("b", 21), Map.entry("β", 21), Map.entry("t", 19), Map.entry("ʃ", 16),
            Map.entry("d", 19), Map.entry("ð", 17), Map.entry("f", 18), Map.entry("g", 20), Map.entry("ɡ", 20),
            Map.entry("ɣ", 20), Map.entry("j", 6), Map.entry("k", 20), Map.entry("l", 14), Map.entry("ʎ", 14),
            Map.entry("m", 21), Map.entry("n", 19), Map.entry("ɲ", 19), Map.entry("p", 21), Map.entry("ɾ", 19),
            Map.entry("r", 13), Map.entry("s", 15), Map.entry("θ", 19), Map.entry("w", 7), Map.entry("x", 12));

    // Misaki's Spanish eSpeak adapter encodes e^ɪ as Kokoro's single token A.
    // Its duration cannot be divided into independently predicted phonemes.
    // Use the published Spanish /e/ onset pose for the whole token and mark it as an approximation.
    private static final Map<String, Integer> SPANISH_COMPOSITE_ONSETS = Map.of("A", 4);
    // Misaki's Spanish eSpeak output can retain /ɛ/ in foreign proper names (e.g. Kenny).
    // The published general viseme table assigns /ɛ/ to 4. Mark the cross-locale lookup.
    private static final Map<String, Integer> SPANISH_GENERAL_IPA_VISEMES = Map.of("ɛ", 4);

    private MediaDevDubPhoneticTiming() { }

    static Map<String, Object> view(List<MediaDevDubTiming.Placed> placed,
                                    List<MediaDevDubbingRuntime.Synthesized> synthesized,
                                    List<MediaDevTranslationRuntime.Segment> translated,
                                    Map<String, Object> transcriptRef, String trackSha256, String targetLanguage) {
        return view(placed, synthesized, translated, transcriptRef, trackSha256, targetLanguage,
                MediaDevDubTempoAlignment.forSegments(placed, synthesized));
    }

    static Map<String, Object> view(List<MediaDevDubTiming.Placed> placed,
                                    List<MediaDevDubbingRuntime.Synthesized> synthesized,
                                    List<MediaDevTranslationRuntime.Segment> translated,
                                    Map<String, Object> transcriptRef, String trackSha256, String targetLanguage,
                                    List<Optional<MediaDevDubTempoAlignment.Mapping>> mappings) {
        if (placed.size() != synthesized.size() || placed.size() != translated.size()) throw mismatch();
        if (mappings.size() != placed.size()) throw mismatch();
        boolean spanish = "es".equals(targetLanguage);
        boolean english = "en".equals(targetLanguage);
        Map<String, Integer> visemes = spanish ? SPANISH_VISEMES : english ? VISEMES : Map.of();
        List<Map<String, Object>> segments = new ArrayList<>();
        for (int i = 0; i < placed.size(); i++) {
            var p = placed.get(i);
            var s = synthesized.get(i);
            var t = translated.get(i);
            if (!p.segmentId().equals(t.segmentId())) throw mismatch();
            Map<String, Object> segment = new LinkedHashMap<>();
            segment.put("segmentId", p.segmentId());
            KokoroPhonemeTiming timing = s.timing();
            if (timing == null) {
                segment.put("status", "TIMING_UNAVAILABLE");
            } else {
                String textHash = MediaDevProjectRenderRuntime.sha256Hex(t.text().getBytes(StandardCharsets.UTF_8));
                String wavHash = MediaDevProjectRenderRuntime.sha256Hex(MediaDevDubTiming.encodeWav(s.samples()));
                if (!textHash.equals(timing.textSha256()) || !wavHash.equals(timing.wavSha256())) throw mismatch();
                segment.put("textSha256", textHash);
                segment.put("synthesizedWavSha256", wavHash);
                var mapping = mappings.get(i);
                boolean unchanged = p.tempoFactor() == 1.0 && Arrays.equals(p.samples(), s.samples());
                // A tempo estimate is accepted only when derived from both actual PCM streams.
                if (!unchanged && (p.tempoFactor() == 1.0 || mapping.isEmpty())) {
                    segment.put("status", "TEMPO_MAPPING_UNAVAILABLE");
                } else {
                    if (!unchanged) segment.put("timingBasis", "ACOUSTICALLY_ESTIMATED_TEMPO_MAPPING");
                    long offset = p.placedStartMillis() * (MediaDevDubTiming.SAMPLE_RATE / 1000);
                    List<Map<String, Object>> spans = new ArrayList<>();
                    int mapped = 0;
                    for (int j = 0; j < timing.spans().size(); j++) {
                        var span = timing.spans().get(j);
                        String symbol = span.symbol();
                        long end = span.endSampleExclusive();
                        if (english && j + 1 < timing.spans().size()) {
                            var next = timing.spans().get(j + 1);
                            String pair = symbol + next.symbol();
                            if (end == next.startSample() && VISEMES.containsKey(pair)) {
                                symbol = pair;
                                end = next.endSampleExclusive();
                                j++;
                            }
                        }
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("symbol", symbol);
                        if (span.startSample() < 0 || end > s.samples().length || end <= span.startSample()) throw mismatch();
                        long startTick = unchanged ? span.startSample() : mapping.orElseThrow().map(span.startSample());
                        long endTick = unchanged ? end : mapping.orElseThrow().map(end);
                        if (endTick <= startTick) throw mismatch();
                        item.put("startTick", offset + startTick);
                        item.put("endTickExclusive", offset + endTick);
                        Integer viseme = visemes.get(symbol);
                        if (viseme == null && spanish) {
                            viseme = SPANISH_GENERAL_IPA_VISEMES.get(symbol);
                            if (viseme != null) item.put("visemeBasis", "GENERAL_IPA_VISEME_TABLE");
                        }
                        if (viseme == null && spanish) {
                            viseme = SPANISH_COMPOSITE_ONSETS.get(symbol);
                            if (viseme != null) item.put("visemeBasis", "KOKORO_COMPOSITE_ONSET_APPROXIMATION");
                        }
                        if (viseme != null) { item.put("visemeId", viseme); mapped++; }
                        spans.add(item);
                    }
                    segment.put("status", mapped == 0 ? "UNMAPPED" : mapped == spans.size() ? "MAPPED" : "PARTIALLY_MAPPED");
                    segment.put("spans", List.copyOf(spans));
                }
            }
            segments.add(segment);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("basis", "KOKORO_PREDICTED_TOKEN_DURATIONS");
        result.put("ticksPerSecond", MediaDevDubTiming.SAMPLE_RATE);
        if (spanish || english) result.put("mappingSource", spanish ? LOCALE_MAPPING_SOURCE : MAPPING_SOURCE);
        result.put("targetLanguage", targetLanguage);
        result.put("translatedTranscript", transcriptRef);
        result.put("trackSha256", trackSha256);
        result.put("segments", List.copyOf(segments));
        result.put("note", "Model predictions and exact IPA matches, with explicitly marked composite onset approximations. "
                + "Unmapped symbols have no viseme ID. "
                + "Tempo-adjusted boundaries use estimated acoustic correspondence. "
                + "No observed visual lip synchronization is established.");
        return result;
    }

    private static MediaDevSpeechRuntime.SpeechRefusedException mismatch() {
        return new MediaDevSpeechRuntime.SpeechRefusedException(503, "DUB_TIMING_MISMATCH",
                "the synthesized timing does not match the translated segment; nothing was registered");
    }
}
