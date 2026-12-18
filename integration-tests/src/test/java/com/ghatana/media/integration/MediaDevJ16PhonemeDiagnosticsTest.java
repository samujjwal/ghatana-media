package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
class MediaDevJ16PhonemeDiagnosticsTest {
    @Test void reportsDistinctUnmappedPhonemesWithoutTranscriptOrSequence() {
        var timing = MediaDevLiveFixtures.JSON.readTree("""
                {"segments":[{"spans":[{"symbol":"ɛ"},{"symbol":" "},{"symbol":"ˈ"},
                {"symbol":"a","visemeId":2},{"symbol":"ʝ"},{"symbol":"ɛ"}]}]}
                """);
        assertThat(MediaDevJ16PhonemeDiagnostics.unmappedCodePoints(timing)).containsExactly("U+025B", "U+029D");
    }
}
