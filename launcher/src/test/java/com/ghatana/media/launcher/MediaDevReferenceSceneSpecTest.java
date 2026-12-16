package com.ghatana.media.launcher;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevReferenceSceneSpecTest {
    private static final Map<String, Object> PARAMETERS = Map.of(
            "palette", List.of("#101828", "#38BDF8"),
            "subject", Map.of("referenceId", "hero", "height", 0.5));

    @Test
    void onlyTheInstalledTemplateVersionCanEnterCanonicalProvenance() {
        for (Object version : List.of(1, 1L)) {
            var parsed = MediaDevReferenceSceneSpec.parse(
                    Map.of("id", "product-spotlight", "version", version), 7, 2, PARAMETERS, null);
            assertThat(parsed.templateVersion()).isEqualTo(1);
        }
        for (Object version : java.util.Arrays.asList(null, "1", 0, 2, 1.5, Long.MAX_VALUE)) {
            var template = new LinkedHashMap<String, Object>();
            template.put("id", "product-spotlight");
            template.put("version", version);
            assertThatThrownBy(() -> MediaDevReferenceSceneSpec.parse(template, 7, 2, PARAMETERS, null))
                    .isInstanceOfSatisfying(MediaDevReferenceSceneRuntime.RefSceneRefusedException.class, failure -> {
                        assertThat(failure.status()).isEqualTo(422);
                        assertThat(failure.code()).isEqualTo("REFERENCE_SCENE_SPEC_INVALID");
                        assertThat(failure.details()).containsEntry("path", "$.template.version");
                    });
        }
    }
}
