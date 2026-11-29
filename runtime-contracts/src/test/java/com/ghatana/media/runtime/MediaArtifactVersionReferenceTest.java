package com.ghatana.media.runtime;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaArtifactVersionReferenceTest {
    private static final String VERSION = "av1_" + "a".repeat(36);

    @Test
    void canonicalReferenceRoundTripsExactArtifactAndVersion() {
        MediaArtifactVersionReference reference = new MediaArtifactVersionReference("artifact:/one", VERSION);

        assertThat(MediaArtifactVersionReference.parse(reference.canonicalRef())).isEqualTo(reference);
    }

    @Test
    void rejectsAmbiguousNonCanonicalOrMalformedReferences() {
        MediaArtifactVersionReference reference = new MediaArtifactVersionReference("artifact-1", VERSION);
        String canonical = reference.canonicalRef();

        assertThatThrownBy(() -> MediaArtifactVersionReference.parse(canonical + "="))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaArtifactVersionReference.parse("media-artifact-version:v1:***:YXYxX2E"))
                .isInstanceOf(IllegalArgumentException.class);
        String digestVersion = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("sha256:" + "a".repeat(64)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(() -> MediaArtifactVersionReference.parse(
                "media-artifact-version:v1:YQ:" + digestVersion))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiresBoundedOpaqueArtifactAndVersionIdentities() {
        assertThatThrownBy(() -> new MediaArtifactVersionReference(" ", VERSION))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaArtifactVersionReference("a".repeat(129), VERSION))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaArtifactVersionReference("é".repeat(65), VERSION))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaArtifactVersionReference("artifact-" + (char) 0xD800, VERSION))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaArtifactVersionReference("artifact-1", "sha256:" + "a".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediaArtifactVersionReference("artifact-1", "a".repeat(129)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
