package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("integration")
class MediaDevJ16TranslationReferenceTest {
    @Test void mapsWholeNarrationAndSentenceAlignedSegments() {
        assertThat(MediaDevJ16TranslationReference.revision(
                List.of(MediaDevJ16TranslationReference.NARRATION), List.of("machine")))
                .containsExactly(String.join(" ", MediaDevJ16TranslationReference.SPANISH));
        assertThat(MediaDevJ16TranslationReference.revision(List.of(
                "Big Buck Bunny is by the Blender Foundation.", "The music and tone are from Kenney."),
                List.of("first", "second"))).containsExactlyElementsOf(MediaDevJ16TranslationReference.SPANISH);
    }

    @Test void rejectsPartialMissingAndChangedSourceInsteadOfInventingAlignment() {
        for (List<String> source : List.of(
                List.of("Big Buck Bunny is by the Blender", "Foundation. The music and tone are from Kenney."),
                List.of("Big Buck Bunny is by the Blender Foundation."),
                List.of("Big Buck Bunny is by the Blender Foundation.", "The music and tone are from Kenny."))) {
            assertThatThrownBy(() -> MediaDevJ16TranslationReference.revision(source,
                    java.util.Collections.nCopies(source.size(), "machine")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void usesEquivalentAlternateWhenReferenceAlreadyMatches() {
        var result = MediaDevJ16TranslationReference.revision(List.of(MediaDevJ16TranslationReference.NARRATION),
                List.of(String.join(" ", MediaDevJ16TranslationReference.SPANISH)));
        assertThat(result).hasSize(1);
        assertThat(result.getFirst()).contains("Fundación Blender", "Kenney")
                .isNotEqualTo(String.join(" ", MediaDevJ16TranslationReference.SPANISH));
    }

    @Test void correctsOnlyTheAuthoredProperNameForTheScriptedRevision() {
        assertThat(MediaDevJ16TranslationReference.revisionWithAuthoredSpelling(List.of(
                "Big Buck Bunny is by the Blender Foundation.", "The music and tone are from Kenny."),
                List.of("first", "second"))).containsExactlyElementsOf(MediaDevJ16TranslationReference.SPANISH);
        assertThatThrownBy(() -> MediaDevJ16TranslationReference.revisionWithAuthoredSpelling(List.of(
                "Big Buck Bunny is by the Blender Foundation.", "The music is from Kenny."),
                List.of("first", "second"))).isInstanceOf(IllegalArgumentException.class);
    }
}
