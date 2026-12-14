package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevQualityWorkerAdmissionTest {
    @Test
    void failedTerminationKeepsTheSlotClosedUntilTheOldWorkerIsReaped() {
        MediaDevQualityWorkerAdmission admission = new MediaDevQualityWorkerAdmission();

        assertThat(admission.tryAcquire()).isTrue();
        admission.finish(false);

        assertThat(admission.workerMayOutliveInvocation()).isTrue();
        assertThat(admission.tryAcquire()).isFalse();

        admission.markReaped();

        assertThat(admission.workerMayOutliveInvocation()).isFalse();
        assertThat(admission.tryAcquire()).isTrue();
        admission.finish(true);
        assertThat(admission.tryAcquire()).isTrue();
    }

    @Test
    void shutdownClosesAdmissionEvenIfARequestAlreadyHeldTheSlot() {
        MediaDevQualityWorkerAdmission admission = new MediaDevQualityWorkerAdmission();

        assertThat(admission.tryAcquire()).isTrue();
        admission.close();
        admission.finish(true);

        assertThat(admission.tryAcquire()).isFalse();
    }
}
