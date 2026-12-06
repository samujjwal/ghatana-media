package com.ghatana.media.stt.engine.native_whisper;

import com.ghatana.media.stt.api.WordTiming;
import com.ghatana.media.common.InferenceError;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Maps the native token alignments to locale-aware word spans. */
final class WhisperTimestampMapper {
    private WhisperTimestampMapper() {}

    static List<WordTiming> toWords(WhisperNativeResult result) {
        StringBuilder alignedText = new StringBuilder();
        List<TokenSpan> spans = new ArrayList<>(result.tokenText.length);
        for (int index = 0; index < result.tokenText.length; index++) {
            String token = result.tokenText[index];
            if (token == null || token.isEmpty()) continue;
            int start = alignedText.length();
            alignedText.append(token);
            spans.add(new TokenSpan(start, alignedText.length(),
                    result.tokenStartCentiseconds[index], result.tokenEndCentiseconds[index],
                    result.tokenConfidence[index]));
        }

        Locale locale = Locale.forLanguageTag(result.language);
        if (locale.getLanguage().isBlank()) locale = Locale.ROOT;
        BreakIterator words = BreakIterator.getWordInstance(locale);
        words.setText(alignedText.toString());
        List<TextSpan> wordSpans = new ArrayList<>();
        int start = words.first();
        for (int end = words.next(); end != BreakIterator.DONE; start = end, end = words.next()) {
            String word = alignedText.substring(start, end);
            if (containsWordCharacter(word)) wordSpans.add(new TextSpan(start, end, word));
        }

        int firstWord = 0;
        for (TokenSpan token : spans) {
            while (firstWord < wordSpans.size() && wordSpans.get(firstWord).end <= token.start) firstWord++;
            int overlappedWords = 0;
            for (int wordIndex = firstWord; wordIndex < wordSpans.size()
                    && wordSpans.get(wordIndex).start < token.end; wordIndex++) {
                TextSpan word = wordSpans.get(wordIndex);
                if (token.end > word.start && token.start < word.end && ++overlappedWords > 1) {
                    throw new InferenceError(
                            "Native Whisper token alignment cannot separate multiple words in one token", null, false);
                }
            }
        }

        List<WordTiming> timings = new ArrayList<>(wordSpans.size());
        int firstToken = 0;
        for (TextSpan word : wordSpans) {
            long startCs = Long.MAX_VALUE;
            long endCs = Long.MIN_VALUE;
            double confidenceSum = 0.0;
            int confidenceCount = 0;
            while (firstToken < spans.size() && spans.get(firstToken).end <= word.start) firstToken++;
            for (int tokenIndex = firstToken; tokenIndex < spans.size()
                    && spans.get(tokenIndex).start < word.end; tokenIndex++) {
                TokenSpan span = spans.get(tokenIndex);
                if (span.end <= word.start) continue;
                if (span.startCs < 0 || span.endCs <= span.startCs) {
                    throw new InferenceError("Native Whisper returned an invalid token timestamp", null, false);
                }
                startCs = Math.min(startCs, span.startCs);
                endCs = Math.max(endCs, span.endCs);
                if (Float.isFinite(span.confidence) && span.confidence >= 0.0f) {
                    confidenceSum += span.confidence;
                    confidenceCount++;
                }
            }
            if (startCs == Long.MAX_VALUE || endCs <= startCs) {
                throw new InferenceError("Native Whisper did not timestamp every transcript word", null, false);
            }
            double confidence = confidenceCount == 0 ? 0.0 : confidenceSum / confidenceCount;
            timings.add(new WordTiming(word.text, startCs / 100.0, endCs / 100.0, confidence));
        }
        return List.copyOf(timings);
    }

    private static boolean containsWordCharacter(String value) {
        return value.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    private record TextSpan(int start, int end, String text) {}

    private record TokenSpan(int start, int end, long startCs, long endCs, float confidence) {}
}
