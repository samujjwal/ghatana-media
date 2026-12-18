package com.ghatana.stt.local;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Conservative ASR-estimated word boundaries. This is not forced alignment or a visual lip measurement. */
public final class WhisperWordAlignment {
    private static final int MAX_TOKENS = 8192;
    private static final int MAX_WORDS = 4096;
    private static final double MIN_TOKEN_PROBABILITY = 0.5;
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+(?:['’][\\p{L}\\p{M}\\p{N}]+)*");
    private static final Pattern SPECIAL = Pattern.compile("\\[(?:_[A-Z0-9_]+_|_TT_[0-9]{1,6})\\]");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record Word(String text, long startMillis, long endMillis, double minimumTokenProbability) { }
    public record Result(String textSha256, String inputWavSha256, String modelSha256, String runtimeSha256,
                         List<Word> words, String timingBasis) {
        public Result(String textSha256, String inputWavSha256, String modelSha256, String runtimeSha256,
                      List<Word> words) {
            this(textSha256, inputWavSha256, modelSha256, runtimeSha256, words, "WHISPER_TOKEN_TIMESTAMPS");
        }
        public Result { words = List.copyOf(words); }
    }

    private record Token(int start, int end, long from, long to, double probability) { }

    private WhisperWordAlignment() { }

    /** Read the actual segment offsets emitted by whisper.cpp's word splitter. These are ASR estimates. */
    static Optional<Result> parseWordSegments(byte[] json, String expected, int samples, byte[] wav,
                                             String modelSha256, String runtimeSha256) {
        try {
            JsonNode segments = JSON.readTree(json).path("transcription");
            if (!segments.isArray() || segments.isEmpty() || samples < 1) return Optional.empty();
            List<Word> words = new ArrayList<>();
            long lastEnd = 0;
            int tokenCount = 0;
            for (JsonNode segment : segments) {
                JsonNode offsets = segment.path("offsets"), nodes = segment.path("tokens");
                if (!offsets.path("from").isIntegralNumber() || !offsets.path("to").isIntegralNumber()
                        || !segment.path("text").isString() || !nodes.isArray() || nodes.isEmpty()) return Optional.empty();
                long from = offsets.path("from").asLong(-1), to = offsets.path("to").asLong(-1);
                if (from < lastEnd || to < from || to > samples / 16L) return Optional.empty();
                StringBuilder text = new StringBuilder();
                List<Token> tokens = new ArrayList<>();
                for (JsonNode node : nodes) {
                    if (++tokenCount > MAX_TOKENS || !node.path("text").isString()
                            || !node.path("id").isIntegralNumber()) return Optional.empty();
                    String part = node.path("text").asString();
                    if (node.path("id").asInt(-1) >= 50_000 && SPECIAL.matcher(part).matches()) continue;
                    if (part.length() > 1024 || text.length() + part.length() > 128 * 1024) return Optional.empty();
                    int start = text.length();
                    text.append(part);
                    double probability = node.path("p").isNumber() ? node.path("p").asDouble(-1) : -1;
                    tokens.add(new Token(start, text.length(), from, to, probability));
                }
                String segmentText = segment.path("text").asString();
                List<String> segmentWords = normalizedWords(segmentText);
                // whisper.cpp can emit a zero-duration leading special-token segment.
                if (segmentText.isBlank() && text.isEmpty() && tokens.isEmpty()) {
                    lastEnd = to;
                    continue;
                }
                if (to <= from) return Optional.empty();
                lastEnd = to;
                if (segmentWords.size() != 1 || !segmentWords.equals(normalizedWords(text.toString()))) return Optional.empty();
                Matcher word = WORD.matcher(text);
                if (!word.find()) return Optional.empty();
                int start = word.start(), end = word.end();
                double min = 1;
                boolean found = false;
                for (Token token : tokens) {
                    if (token.end() <= start || token.start() >= end) continue;
                    if (!Double.isFinite(token.probability()) || token.probability() < MIN_TOKEN_PROBABILITY
                            || token.probability() > 1) return Optional.empty();
                    found = true;
                    min = Math.min(min, token.probability());
                }
                if (!found || words.size() >= MAX_WORDS) return Optional.empty();
                words.add(new Word(segmentWords.getFirst(), from, to, min));
            }
            if (words.isEmpty() || !normalizedWords(expected).equals(words.stream().map(Word::text).toList())) {
                return Optional.empty();
            }
            return Optional.of(new Result(sha256(expected.getBytes(StandardCharsets.UTF_8)), sha256(wav),
                    modelSha256, runtimeSha256, words, "WHISPER_WORD_SPLIT_SEGMENTS"));
        } catch (Exception malformed) {
            return Optional.empty();
        }
    }

    static Optional<Result> parse(byte[] json, String expected, int samples, byte[] wav,
                                  String modelSha256, String runtimeSha256) {
        try {
            JsonNode segments = JSON.readTree(json).path("transcription");
            if (!segments.isArray() || segments.isEmpty() || samples < 1) return Optional.empty();
            List<Word> words = new ArrayList<>();
            long lastEnd = 0;
            int tokenCount = 0;
            for (JsonNode segment : segments) {
                JsonNode nodes = segment.path("tokens");
                if (!nodes.isArray() || nodes.isEmpty()) return Optional.empty();
                StringBuilder text = new StringBuilder();
                List<Token> tokens = new ArrayList<>();
                for (JsonNode node : nodes) {
                    if (++tokenCount > MAX_TOKENS || !node.path("text").isString()
                            || !node.path("id").isIntegralNumber()) return Optional.empty();
                    String part = node.path("text").asString();
                    if (node.path("id").asInt(-1) >= 50_000 && SPECIAL.matcher(part).matches()) continue;
                    if (part.length() > 1024 || text.length() + part.length() > 128 * 1024) return Optional.empty();
                    int start = text.length();
                    text.append(part);
                    JsonNode offsets = node.path("offsets");
                    long from = offsets.path("from").isIntegralNumber() ? offsets.path("from").asLong(-1) : -1;
                    long to = offsets.path("to").isIntegralNumber() ? offsets.path("to").asLong(-1) : -1;
                    double p = node.path("p").isNumber() ? node.path("p").asDouble(-1) : -1;
                    tokens.add(new Token(start, text.length(), from, to, p));
                }
                if (!normalizedWords(text.toString()).equals(normalizedWords(segment.path("text").asString("")))) {
                    return Optional.empty();
                }
                Matcher match = WORD.matcher(text);
                int tokenIndex = 0;
                int previousWordLastToken = -1;
                while (match.find()) {
                    while (tokenIndex < tokens.size() && tokens.get(tokenIndex).end() <= match.start()) tokenIndex++;
                    int first = tokenIndex, last = first;
                    while (last + 1 < tokens.size() && tokens.get(last + 1).start() < match.end()) last++;
                    if (first >= tokens.size() || first <= previousWordLastToken) return Optional.empty();
                    long from = Long.MAX_VALUE, to = -1, previousTokenEnd = lastEnd;
                    boolean positiveInterval = false;
                    double min = 1;
                    for (int i = first; i <= last; i++) {
                        Token token = tokens.get(i);
                        // whisper.cpp can quantize a subword to a point. A complete word must still
                        // contain a positive measured interval, and token times must remain ordered.
                        if (token.from() < previousTokenEnd || token.to() < token.from() || token.to() > samples / 16L
                                || !Double.isFinite(token.probability()) || token.probability() < MIN_TOKEN_PROBABILITY
                                || token.probability() > 1) return Optional.empty();
                        positiveInterval |= token.to() > token.from();
                        previousTokenEnd = token.to();
                        from = Math.min(from, token.from());
                        to = Math.max(to, token.to());
                        min = Math.min(min, token.probability());
                    }
                    if (!positiveInterval || from < lastEnd || to <= from || words.size() >= MAX_WORDS) return Optional.empty();
                    words.add(new Word(normalize(match.group()), from, to, min));
                    lastEnd = to;
                    previousWordLastToken = last;
                }
            }
            List<String> wanted = normalizedWords(expected);
            if (wanted.isEmpty() || !wanted.equals(words.stream().map(Word::text).toList())) return Optional.empty();
            return Optional.of(new Result(sha256(expected.getBytes(StandardCharsets.UTF_8)), sha256(wav),
                    modelSha256, runtimeSha256, words));
        } catch (Exception malformed) {
            return Optional.empty();
        }
    }

    public static List<String> normalizedWords(String text) {
        Matcher m = WORD.matcher(text);
        List<String> words = new ArrayList<>();
        while (m.find()) {
            if (words.size() >= MAX_WORDS) return List.of();
            words.add(normalize(m.group()));
        }
        return List.copyOf(words);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replace('’', '\'').toLowerCase(Locale.ROOT);
    }

    public static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
