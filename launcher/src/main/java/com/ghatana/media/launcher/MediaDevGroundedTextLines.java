package com.ghatana.media.launcher;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.ghatana.media.launcher.MediaDevGroundedEvidence.Box;
import com.ghatana.media.launcher.MediaDevGroundedEvidence.Item;

/** Derive spatial lines from the word boxes of one decoded frame. Raw OCR remains available. */
final class MediaDevGroundedTextLines {
    private static final int MAX_WORDS = 256;
    private static final int MAX_LINE_CHARS = 360;

    private MediaDevGroundedTextLines() { }

    static List<Item> derive(List<Item> observations, int frameIndex) {
        if (observations.size() > MAX_WORDS) return List.of();
        var words = observations.stream().filter(MediaDevGroundedTextLines::wordBox)
                .sorted(Comparator.comparingDouble((Item item) -> centerY(item.box()))
                        .thenComparingDouble(item -> item.box().x()).thenComparing(Item::id)).toList();
        List<List<Item>> rows = new ArrayList<>();
        for (Item word : words) {
            List<Item> row = rows.stream().filter(r -> sameRow(r.get(0), word)).findFirst().orElse(null);
            if (row == null) {
                row = new ArrayList<>();
                rows.add(row);
            }
            row.add(word);
        }
        List<Item> lines = new ArrayList<>();
        for (List<Item> row : rows) {
            row.sort(Comparator.comparingDouble((Item item) -> item.box().x()).thenComparing(Item::id));
            List<Item> run = new ArrayList<>();
            for (Item word : row) {
                if (!run.isEmpty() && !adjacent(run.get(run.size() - 1).box(), word.box())) {
                    append(lines, run, frameIndex);
                    run.clear();
                }
                run.add(word);
            }
            append(lines, run, frameIndex);
        }
        return List.copyOf(lines);
    }

    private static boolean wordBox(Item item) {
        if (item == null || item.id() == null || item.origin() == null || item.kind() != MediaDevGroundedEvidence.Kind.FRAME_TEXT
                || item.frame() == null || item.box() == null || item.text() == null
                || !item.text().strip().matches("[\\p{L}\\p{N}]+")) return false;
        Box b = item.box();
        return Double.isFinite(b.x()) && Double.isFinite(b.y()) && Double.isFinite(b.width())
                && Double.isFinite(b.height()) && b.x() >= 0 && b.y() >= 0 && b.width() > 0 && b.height() > 0
                && b.x() + b.width() <= item.frame().width() && b.y() + b.height() <= item.frame().height();
    }

    private static double centerY(Box box) { return box.y() + box.height() / 2; }

    private static boolean sameRow(Item first, Item other) {
        if (!first.frame().equals(other.frame()) || first.startMicros() != other.startMicros()
                || first.endMicros() != other.endMicros() || !first.origin().equals(other.origin())) return false;
        Box a = first.box(), b = other.box();
        double overlap = Math.min(a.y() + a.height(), b.y() + b.height()) - Math.max(a.y(), b.y());
        return overlap >= 0.65 * Math.min(a.height(), b.height())
                && Math.min(a.height(), b.height()) >= 0.6 * Math.max(a.height(), b.height());
    }

    private static boolean adjacent(Box a, Box b) {
        double gap = b.x() - (a.x() + a.width());
        return gap >= -0.2 * Math.min(a.width(), b.width()) && gap <= 1.5 * Math.max(a.height(), b.height());
    }

    private static void append(List<Item> lines, List<Item> run, int frameIndex) {
        if (run.size() < 2) return;
        String text = String.join(" ", run.stream().map(item -> item.text().strip()).toList());
        if (text.length() > MAX_LINE_CHARS) return;
        double x = Double.POSITIVE_INFINITY, y = Double.POSITIVE_INFINITY, right = 0, bottom = 0;
        for (Item item : run) {
            Box box = item.box();
            x = Math.min(x, box.x()); y = Math.min(y, box.y());
            right = Math.max(right, box.x() + box.width()); bottom = Math.max(bottom, box.y() + box.height());
        }
        Item first = run.get(0);
        lines.add(new Item("DIL" + frameIndex + "." + lines.size(), MediaDevGroundedEvidence.Kind.FRAME_TEXT,
                first.startMicros(), first.endMicros(), first.frame(), new Box(x, y, right - x, bottom - y),
                text, first.origin() + "/spatial-line-v1"));
    }
}
