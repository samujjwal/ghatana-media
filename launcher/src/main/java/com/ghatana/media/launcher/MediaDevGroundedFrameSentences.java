package com.ghatana.media.launcher;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.ghatana.media.launcher.MediaDevGroundedEvidence.Item;
import com.ghatana.media.launcher.MediaDevGroundedEvidence.Kind;

/** Verbatim sentence excerpts from a frame caption. The original remains in the evidence. */
final class MediaDevGroundedFrameSentences {
    private static final String ORIGIN_SUFFIX = "/sentence-extract-v1";
    private static final int MAX_CAPTION_CHARS = 4096;
    private static final int MAX_SENTENCES = 8;

    private MediaDevGroundedFrameSentences() { }

    static List<Item> derive(Item parent) {
        if (parent == null || parent.kind() != Kind.FRAME || parent.id() == null || parent.frame() == null
                || parent.origin() == null || parent.text() == null || parent.text().length() > MAX_CAPTION_CHARS) {
            return List.of();
        }
        String text = parent.text();
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        List<String> parts = new ArrayList<>();
        int start = sentences.first();
        for (int end = sentences.next(); end != BreakIterator.DONE; start = end, end = sentences.next()) {
            String part = text.substring(start, end).strip();
            if (!part.isEmpty()) {
                if (parts.size() == MAX_SENTENCES) return List.of();
                parts.add(part);
            }
        }
        if (parts.size() < 2) return List.of();
        List<Item> result = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            String part = parts.get(i);
            if (part.length() > 360) continue;
            result.add(new Item(parent.id() + ".S" + i, Kind.FRAME, parent.startMicros(), parent.endMicros(),
                    parent.frame(), parent.box(), part, parent.origin() + ORIGIN_SUFFIX));
        }
        return List.copyOf(result);
    }

    static String parentId(Item item) {
        if (item.kind() != Kind.FRAME || item.id() == null || item.origin() == null
                || !item.origin().endsWith(ORIGIN_SUFFIX)) return null;
        int split = item.id().lastIndexOf(".S");
        if (split < 1 || !item.id().substring(split + 2).matches("[0-9]+")) return null;
        return item.id().substring(0, split);
    }
}
