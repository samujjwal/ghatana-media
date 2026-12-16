package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.ghatana.media.launcher.MediaDevGroundedEvidence.Box;
import com.ghatana.media.launcher.MediaDevGroundedEvidence.Frame;
import com.ghatana.media.launcher.MediaDevGroundedEvidence.Item;
import com.ghatana.media.launcher.MediaDevGroundedEvidence.Kind;

class MediaDevGroundedTextLinesTest {
    private static final Frame FRAME = new Frame(21, "1/24", 640, 360, 21);

    private static Item word(String id, String text, double x, double y, double width, double height) {
        return new Item(id, Kind.FRAME_TEXT, 875_000, 875_000, FRAME,
                new Box(x, y, width, height), text, "Document Intelligence/ghatana.paddleocr@0.1.0/PP-OCRv5-en");
    }

    @Test
    void joinsSpatialWordsInReadingOrderWithTheirUnionBox() {
        var result = MediaDevGroundedTextLines.derive(List.of(
                word("4", "RIGHT", 143, 20, 30, 12), word("2", "SQUARE", 53, 20, 42, 12),
                word("1", "BLUE", 20, 20, 27, 12), word("3", "MOVES", 101, 20, 36, 12)), 0);
        assertThat(result).singleElement().satisfies(line -> {
            assertThat(line.id()).isEqualTo("DIL0.0");
            assertThat(line.text()).isEqualTo("BLUE SQUARE MOVES RIGHT");
            assertThat(line.box()).isEqualTo(new Box(20, 20, 153, 12));
            assertThat(line.frame()).isEqualTo(FRAME);
            assertThat(line.startMicros()).isEqualTo(875_000);
            assertThat(line.origin()).endsWith("/spatial-line-v1");
        });
    }

    @Test
    void doesNotJoinSeparateRowsDistantWordsDifferentFramesOrInvalidBoxes() {
        var first = word("1", "BLUE", 20, 20, 27, 12);
        var otherFrame = new Item("5", Kind.FRAME_TEXT, 875_000, 875_000,
                new Frame(22, "1/24", 640, 360, 22), new Box(50, 20, 25, 12), "RED", first.origin());
        assertThat(MediaDevGroundedTextLines.derive(List.of(first,
                word("2", "SQUARE", 200, 20, 42, 12), word("3", "MOVES", 50, 50, 36, 12),
                word("4", "INVALID", Double.NaN, 20, 30, 12), otherFrame), 0)).isEmpty();
    }

    @Test
    void refusesUnboundedOrOverlappingWordSets() {
        var duplicate = word("2", "SQUARE", 20, 20, 27, 12);
        assertThat(MediaDevGroundedTextLines.derive(List.of(word("1", "BLUE", 20, 20, 27, 12), duplicate), 0)).isEmpty();
        assertThat(MediaDevGroundedTextLines.derive(java.util.Collections.nCopies(257, duplicate), 0)).isEmpty();
    }
}
