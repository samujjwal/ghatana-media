package com.ghatana.media.integration;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/** Distinct code points only, with no transcript text or token sequence in failure output. */
final class MediaDevJ16PhonemeDiagnostics {
    private MediaDevJ16PhonemeDiagnostics() { }

    static List<String> unmappedCodePoints(JsonNode phoneticTiming) {
        var points = new TreeSet<Integer>();
        for (JsonNode segment : phoneticTiming.path("segments")) {
            for (JsonNode span : segment.path("spans")) {
                if (!span.path("visemeId").isIntegralNumber()) {
                    span.path("symbol").asString("").codePoints()
                            .filter(c -> !Character.isWhitespace(c) && ".,!?:;¡¿…'\\\"-ˈˌ".indexOf(c) < 0)
                            .forEach(points::add);
                }
            }
        }
        return points.stream().map(c -> String.format(Locale.ROOT, "U+%04X", c)).toList();
    }
}
