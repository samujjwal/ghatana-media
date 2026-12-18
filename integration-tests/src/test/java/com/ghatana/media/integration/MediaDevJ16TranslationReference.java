package com.ghatana.media.integration;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Sentence-aligned reference for the pinned J16 stock narration. */
final class MediaDevJ16TranslationReference {
    static final String NARRATION = "Big Buck Bunny is by the Blender Foundation. The music and tone are from Kenney.";
    private static final List<String> SOURCE = List.of(
            "Big Buck Bunny is by the Blender Foundation.", "The music and tone are from Kenney.");
    static final List<String> SPANISH = List.of(
            "Big Buck Bunny es de la Fundación Blender.", "La música y el tono son de Kenney.");
    private static final List<String> ALTERNATE = List.of(
            "Big Buck Bunny es una obra de la Fundación Blender.", "La música y el tono proceden de Kenney.");

    private MediaDevJ16TranslationReference() { }

    /** Correct the stock source's authored proper-name spelling for the scripted translation revision only. */
    static List<String> revisionWithAuthoredSpelling(List<String> sourceSegments, List<String> translations) {
        List<String> corrected = sourceSegments.stream()
                .map(text -> text.replaceAll("(?iu)\\bKenny\\b", "Kenney")).toList();
        return revision(corrected, translations);
    }

    /** Map only complete reference sentences to their actual source windows. */
    static List<String> revision(List<String> sourceSegments, List<String> translations) {
        if (sourceSegments.isEmpty() || sourceSegments.size() != translations.size()) {
            throw new IllegalArgumentException("J16 translation segments are missing or inconsistent");
        }
        List<String> revised = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        int next = 0;
        for (String segment : sourceSegments) {
            int start = next;
            String source = normalize(segment);
            StringBuilder expected = new StringBuilder();
            boolean matched = false;
            while (next < SOURCE.size()) {
                if (!expected.isEmpty()) expected.append(' ');
                expected.append(normalize(SOURCE.get(next++)));
                if (expected.toString().equals(source)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) throw new IllegalArgumentException("J16 source segment does not align with a complete reference sentence: " + start);
            starts.add(start);
            revised.add(String.join(" ", SPANISH.subList(start, next)));
        }
        if (next != SOURCE.size()) throw new IllegalArgumentException("J16 source reference is incomplete");
        if (revised.equals(translations)) {
            int end = starts.size() == 1 ? SOURCE.size() : starts.get(1);
            revised.set(0, String.join(" ", ALTERNATE.subList(0, end)));
        }
        return List.copyOf(revised);
    }

    private static String normalize(String text) {
        if (text == null) throw new IllegalArgumentException("J16 source text is missing");
        return Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }
}
