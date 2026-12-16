package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevTranslationBindingTest {
    private final Map<String, Object> clock = Map.of("kind", "DECODED_PCM_SAMPLE_CLOCK", "sampleFrames", 24000);
    private final List<Map<String, Object>> segments = List.of(Map.of("segmentId", "seg-0001", "startMillis", 0,
            "endMillis", 1000, "sourceText", "Hello", "text", "Hola"));

    private static String digest(String text) {
        return MediaDevProjectRenderRuntime.sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, Object> document() {
        var doc = new LinkedHashMap<String, Object>();
        doc.put("schema", MediaDevTranslationRuntime.DOCUMENT_SCHEMA);
        doc.put("requestId", "translation-request");
        doc.put("sourceLanguage", "en");
        doc.put("targetLanguage", "es");
        doc.put("sourceClock", clock);
        doc.put("segments", segments);
        return doc;
    }

    private Map<String, Object> metadata() {
        return Map.of("requestId", "translation-request", "sourceLanguage", "en", "targetLanguage", "es",
                "sourceClock", clock, "segmentCount", 1, "inputTextSha256", digest("Hello"),
                "outputTextSha256", digest("Hola"));
    }

    private static MediaDevTranslationRuntime.Translation parse(Map<String, Object> doc, Map<String, Object> metadata) {
        var artifact = new MediaArtifact("tenant", "owner", "translation", "av1_translation", "translation.json",
                "application/json", 100, "a".repeat(64), "local://translation", "INTERNAL", Instant.now(),
                Instant.now().plusSeconds(60), metadata);
        var output = new MediaDevDubSupport.Output(artifact, metadata, true);
        var json = MediaDevDubSupport.JSON.readTree(MediaDevDubSupport.JSON.writeValueAsBytes(doc));
        return MediaDevTranslationRuntime.parseTranslation(json, output);
    }

    @Test void acceptsOnlyTheBoundTranslation() {
        var parsed = parse(document(), metadata());
        assertThat(parsed.sourceLanguage()).isEqualTo("en");
        assertThat(parsed.targetLanguage()).isEqualTo("es");
        assertThat(parsed.segments()).containsExactly(new MediaDevTranslationRuntime.Segment("seg-0001", 0, 1000,
                "Hello", "Hola"));
    }

    @Test void rejectsChangedLanguageClockTextOrRequestBeforeDubbing() {
        for (var change : List.of(Map.<String, Object>of("targetLanguage", "fr"),
                Map.<String, Object>of("sourceLanguage", "fr"), Map.<String, Object>of("requestId", "other"),
                Map.<String, Object>of("sourceClock", Map.of("sampleFrames", 12000)),
                Map.<String, Object>of("segments", List.of(Map.of("segmentId", "seg-0001", "startMillis", 0,
                        "endMillis", 1000, "sourceText", "Hello", "text", "Changed"))),
                Map.<String, Object>of("segments", List.of(Map.of("segmentId", "seg-0001", "startMillis", 0,
                        "endMillis", 1000, "sourceText", "Changed", "text", "Hola"))))) {
            var changed = document();
            changed.putAll(change);
            assertThatThrownBy(() -> parse(changed, metadata()))
                    .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                            error -> assertThat(error.code()).isEqualTo("SOURCE_DOCUMENT_INVALID"));
        }
        var changed = new LinkedHashMap<>(metadata());
        changed.put("segmentCount", 2);
        assertThatThrownBy(() -> parse(document(), changed))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }
}
