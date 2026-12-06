package com.ghatana.media.stt.engine.native_whisper;

/** JNI result containing recognized text and optional native token alignments. */
final class WhisperNativeResult {
    final String text;
    final String language;
    final String[] tokenText;
    final long[] tokenStartCentiseconds;
    final long[] tokenEndCentiseconds;
    final float[] tokenConfidence;

    WhisperNativeResult(String text, String language, String[] tokenText,
            long[] tokenStartCentiseconds, long[] tokenEndCentiseconds, float[] tokenConfidence) {
        this.text = text == null ? "" : text;
        this.language = language == null || language.isBlank() ? "und" : language;
        this.tokenText = tokenText == null ? new String[0] : tokenText.clone();
        this.tokenStartCentiseconds = tokenStartCentiseconds == null
                ? new long[0] : tokenStartCentiseconds.clone();
        this.tokenEndCentiseconds = tokenEndCentiseconds == null
                ? new long[0] : tokenEndCentiseconds.clone();
        this.tokenConfidence = tokenConfidence == null ? new float[0] : tokenConfidence.clone();
        int count = this.tokenText.length;
        if (count != this.tokenStartCentiseconds.length
                || count != this.tokenEndCentiseconds.length
                || count != this.tokenConfidence.length) {
            throw new IllegalArgumentException("Whisper token alignment arrays must have equal lengths");
        }
    }
}
