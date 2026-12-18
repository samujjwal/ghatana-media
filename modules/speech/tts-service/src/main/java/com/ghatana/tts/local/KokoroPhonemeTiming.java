package com.ghatana.tts.local;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/** Kokoro model-token durations on the exact synthesized PCM clock. These are model predictions. */
public record KokoroPhonemeTiming(String textSha256, String wavSha256, List<Span> spans, List<Word> words) {
    public record Span(String symbol, long startSample, long endSampleExclusive) { }
    public record Word(String text, int firstSpan, int endSpanExclusive) { }

    public KokoroPhonemeTiming(String textSha256, String wavSha256, List<Span> spans) {
        this(textSha256, wavSha256, spans, List.of());
    }

    public KokoroPhonemeTiming { spans = List.copyOf(spans); words = List.copyOf(words); }

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    static KokoroPhonemeTiming decode(String encoded, String text, String voice, byte[] wav, long samples)
            throws LocalTtsException {
        if (encoded == null) return null;
        try {
            if (encoded.length() > 12_000) throw new IllegalArgumentException();
            JsonNode doc = JSON.readTree(Base64.getDecoder().decode(encoded));
            String textHash = sha256(text.getBytes(StandardCharsets.UTF_8));
            String wavHash = sha256(wav);
            if (!"kokoro-token-duration-v1".equals(doc.path("schema").asString(""))
                    || doc.path("sampleRate").asInt(-1) != 24_000
                    || !voice.equals(doc.path("voice").asString(""))
                    || !textHash.equals(doc.path("textSha256").asString(""))
                    || !wavHash.equals(doc.path("wavSha256").asString(""))) throw new IllegalArgumentException();
            JsonNode tokens = doc.path("spans");
            if (!tokens.isArray() || tokens.isEmpty() || tokens.size() > 256) throw new IllegalArgumentException();
            List<Span> spans = new ArrayList<>();
            long previous = -1;
            for (JsonNode token : tokens) {
                if (!token.isArray() || token.size() != 3 || !token.get(0).isString()
                        || !token.get(1).isIntegralNumber() || !token.get(2).isIntegralNumber()
                        || !token.get(1).canConvertToLong() || !token.get(2).canConvertToLong()) {
                    throw new IllegalArgumentException();
                }
                String symbol = token.get(0).asString();
                long start = token.get(1).asLong(), end = token.get(2).asLong();
                if (symbol.codePointCount(0, symbol.length()) != 1 || Character.isISOControl(symbol.codePointAt(0))
                        || start < 0 || start != previous && previous >= 0 || end <= start || end > samples
                        || start % 600 != 0 || end % 600 != 0) throw new IllegalArgumentException();
                spans.add(new Span(symbol, start, end));
                previous = end;
            }
            List<Word> words = new ArrayList<>();
            JsonNode wordNodes = doc.path("words");
            if (!wordNodes.isMissingNode() && !wordNodes.isNull()) {
                if (!wordNodes.isArray() || wordNodes.isEmpty() || wordNodes.size() > 64) {
                    throw new IllegalArgumentException();
                }
                int lastEnd = 0;
                for (JsonNode word : wordNodes) {
                    if (!word.isArray() || word.size() != 3 || !word.get(0).isString()
                            || !word.get(1).isIntegralNumber() || !word.get(1).canConvertToInt()
                            || !word.get(2).isIntegralNumber() || !word.get(2).canConvertToInt()) {
                        throw new IllegalArgumentException();
                    }
                    String value = word.get(0).asString();
                    int first = word.get(1).asInt(), end = word.get(2).asInt();
                    if (!value.matches("[\\p{L}\\p{M}]+(?:['’][\\p{L}\\p{M}]+)*") || first < lastEnd
                            || end <= first || end > spans.size()) throw new IllegalArgumentException();
                    words.add(new Word(value, first, end));
                    lastEnd = end;
                }
            }
            return new KokoroPhonemeTiming(textHash, wavHash, spans, words);
        } catch (Exception invalid) {
            throw new LocalTtsException(LocalTtsException.Code.OUTPUT_INVALID, "invalid source-bound Kokoro timing");
        }
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
