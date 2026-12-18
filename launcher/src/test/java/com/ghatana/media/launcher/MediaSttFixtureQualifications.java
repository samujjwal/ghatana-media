package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaSttLanguageQualification;
import java.time.Instant;
import java.util.List;

/** Qualification facts for the synthetic launcher test profile only. */
final class MediaSttFixtureQualifications {
    private MediaSttFixtureQualifications() { }

    static MediaSttLanguageQualification.Registry profileA() {
        return new MediaSttLanguageQualification.Registry(List.of(new MediaSttLanguageQualification.Entry(
                "en-US", MediaSttLanguageQualification.Status.QUALIFIED, "profile-a", "v1",
                "sha256:" + "a".repeat(64), "test-fixture-only", Instant.EPOCH,
                Instant.parse("2100-01-01T00:00:00Z"))));
    }
}
