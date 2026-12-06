package com.ghatana.media.stt.engine.native_whisper;

import java.util.Locale;

/** Converts Java locales to whisper.cpp language hints. */
final class WhisperLanguage {
    private WhisperLanguage() {}

    static String code(Locale locale) {
        if (locale == null || locale.equals(Locale.ROOT)) return "auto";
        String language = locale.getLanguage();
        if (language == null || language.isBlank() || "und".equalsIgnoreCase(language)
                || "auto".equalsIgnoreCase(language)) return "auto";
        return locale.toLanguageTag();
    }
}
