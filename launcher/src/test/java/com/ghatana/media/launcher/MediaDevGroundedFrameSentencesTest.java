package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ghatana.media.launcher.MediaDevGroundedEvidence.Frame;
import com.ghatana.media.launcher.MediaDevGroundedEvidence.Item;
import com.ghatana.media.launcher.MediaDevGroundedEvidence.Kind;

class MediaDevGroundedFrameSentencesTest {
    private static final Frame FRAME = new Frame(90_000, "1/90000", 640, 360, 24);

    private static Item caption(String text) {
        return new Item("F0", Kind.FRAME, 1_000_000, 1_000_000, FRAME, null, text, "florence");
    }

    @Test
    void derivesOnlyVerbatimSentencesWithParentIdentityAndClock() {
        var original = caption("A silver bicycle moves forward. It is near a wall.");
        var parts = MediaDevGroundedFrameSentences.derive(original);
        assertThat(parts).hasSize(2);
        assertThat(parts).extracting(Item::text).containsExactly("A silver bicycle moves forward.", "It is near a wall.");
        for (var part : parts) {
            assertThat(original.text()).contains(part.text());
            assertThat(MediaDevGroundedFrameSentences.parentId(part)).isEqualTo(original.id());
            assertThat(part.frame()).isEqualTo(original.frame());
            assertThat(part.startMicros()).isEqualTo(original.startMicros());
            assertThat(part.endMicros()).isEqualTo(original.endMicros());
        }
    }

    @Test
    void ignoresSingleOversizedAndNonCaptionInputs() {
        assertThat(MediaDevGroundedFrameSentences.derive(caption("One sentence."))).isEmpty();
        assertThat(MediaDevGroundedFrameSentences.derive(caption("x".repeat(4097)))).isEmpty();
        assertThat(MediaDevGroundedFrameSentences.derive(new Item("O0", Kind.FRAME_OBJECT, 1, 1,
                FRAME, null, "One. Two.", "vision"))).isEmpty();
    }

    @Test
    void guidedSelectionPrefersCorroboratedExtractOverFullCaption() {
        var clock = new MediaDevGroundedClock("container-clock:fixture", 0L, 10_000_000L,
                new MediaDevGroundedClock.Stream(0, 1, 90_000, 0, 0, 640, 360, 0),
                new MediaDevGroundedClock.Stream(1, 1, 48_000, 144_000, 3_000_000L, 0, 0, 48_000));
        var original = caption("A silver bicycle moves forward. It is beside a blue wall.");
        var items = new ArrayList<Item>();
        items.add(original);
        items.addAll(MediaDevGroundedFrameSentences.derive(original));
        items.add(new Item("T0", Kind.TRANSCRIPT_SEGMENT, 800_000, 1_300_000, null, null,
                "silver bicycle moves forward", "speech"));
        items.add(new Item("D0", Kind.FRAME_TEXT, 1_000_000, 1_000_000, FRAME,
                new MediaDevGroundedEvidence.Box(1, 1, 20, 20), "SILVER BICYCLE", "di"));
        var modalities = List.of(MediaDevGroundedAnswerRuntime.ExcerptModality.SPEECH,
                MediaDevGroundedAnswerRuntime.ExcerptModality.FRAME, MediaDevGroundedAnswerRuntime.ExcerptModality.SCREEN);
        var guided = MediaDevGroundedEvidence.excerpts(modalities, items, clock, true, true);
        assertThat(guided.answer().status()).isEqualTo("GROUNDED");
        assertThat(guided.offeredIds()).contains("F0.S0").doesNotContain("F0");
        assertThat(MediaDevGroundedEvidence.excerpts(modalities, items, clock, true).offeredIds()).contains("F0");
    }
}
