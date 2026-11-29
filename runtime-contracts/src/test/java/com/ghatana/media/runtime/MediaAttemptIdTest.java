package com.ghatana.media.runtime;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MediaAttemptIdTest {
    @Test
    void derivesStableVersionedIdFromPersistedAttemptKey() {
        String id = MediaAttemptId.fromPersistedKey("tenant-1", "job-1", 1);

        assertThat(id).isEqualTo("media-attempt-v1:ceaa0cd6cc92c9deb8396b2a1761a047b700daca9d861d61c271ec5ab916a022");
        assertThat(MediaAttemptId.fromPersistedKey("tenant-1", "job-1", 1)).isEqualTo(id);
        assertThat(id).hasSize(81);
    }

    @Test
    void lengthPrefixesFieldsToKeepAmbiguousBoundariesDistinct() {
        assertThat(MediaAttemptId.fromPersistedKey("ab", "c", 1))
                .isNotEqualTo(MediaAttemptId.fromPersistedKey("a", "bc", 1));
    }

    @Test
    void distinguishesTenantJobAndAttemptComponents() {
        String base = MediaAttemptId.fromPersistedKey("tenant-1", "job-1", 1);

        assertThat(MediaAttemptId.fromPersistedKey("tenant-2", "job-1", 1)).isNotEqualTo(base);
        assertThat(MediaAttemptId.fromPersistedKey("tenant-1", "job-2", 1)).isNotEqualTo(base);
        assertThat(MediaAttemptId.fromPersistedKey("tenant-1", "job-1", 2)).isNotEqualTo(base);
    }

    @Test
    void rejectsMissingOrBlankKeyFieldsAndNonpositiveAttempts() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MediaAttemptId.fromPersistedKey(null, "job-1", 1));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MediaAttemptId.fromPersistedKey(" ", "job-1", 1));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MediaAttemptId.fromPersistedKey("tenant-1", null, 1));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MediaAttemptId.fromPersistedKey("tenant-1", "\t", 1));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MediaAttemptId.fromPersistedKey("tenant-1", "job-1", 0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MediaAttemptId.fromPersistedKey("tenant-1", "job-1", -1));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> MediaAttemptId.fromPersistedKey("tenant-" + (char) 0xD800, "job-1", 1));
    }
}
