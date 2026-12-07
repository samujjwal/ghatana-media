package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevRenderCancellationTest {
    @Test
    void cancellationBeforeRegistrationWinsAndPreventsCommit() {
        var cancellation = new MediaDevRenderCancellation();

        assertThat(cancellation.cancel()).isEqualTo(MediaDevRenderCancellation.CancelResult.REQUESTED);
        assertThat(cancellation.beginCommit()).isFalse();
        assertThat(cancellation.isCancelled()).isTrue();
    }

    @Test
    void registrationBoundaryWinsAndReportsCancellationAsTooLate() {
        var cancellation = new MediaDevRenderCancellation();

        assertThat(cancellation.beginCommit()).isTrue();
        assertThat(cancellation.cancel()).isEqualTo(MediaDevRenderCancellation.CancelResult.COMMITTING);
        assertThat(cancellation.isCancelled()).isFalse();
        assertThat(cancellation.beginCommit()).isTrue();
    }
}
