package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("integration")
class MediaDevJ16ReplayComparisonTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void replayMayChangeButPersistedOutputIdentityAndLineageMustMatch() throws Exception {
        String output = """
                {"outputId":"id","artifact":{"sha256":"digest"},"lineage":{"source":"source"},"replayed":false}
                """;
        String outputs = "{\"audio\":" + output + ",\"captions\":" + output + ",\"timing\":" + output + "}";
        var original = json.readTree(outputs);
        var reopened = json.readTree(outputs.replace("false", "true"));
        MediaDevTranslatedDubbedVideoIT.assertSameDubOutputs(reopened, original);
        assertThatThrownBy(() -> MediaDevTranslatedDubbedVideoIT.assertSameDubOutputs(
                json.readTree(outputs.replace("digest", "different")), original)).isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> MediaDevTranslatedDubbedVideoIT.assertSameDubOutputs(
                json.readTree(outputs.replace(":\"source\"", ":\"other\"")), original)).isInstanceOf(AssertionError.class);
    }
}
