package com.ghatana.audiovideo.observability.performance;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class FixedRateProfileRunnerTest {
    @Test
    void countsRealSuccessAndFailureAtEachRequiredConcurrency() throws Exception {
        for (int concurrency : new int[]{1, 16, 64}) {
            var result = FixedRateProfileRunner.run(concurrency, 100, 3, Duration.ofSeconds(2), index -> {
                if (index == 1) throw new IllegalStateException("fixture failure");
            });
            assertThat(result.offered()).isEqualTo(3);
            assertThat(result.succeeded()).isEqualTo(2);
            assertThat(result.failed()).isEqualTo(1);
            assertThat(result.rejected()).isZero();
            assertThat(result.timedOut()).isZero();
            assertThat(result.workersTerminated()).isTrue();
            assertThat(result.completedWithoutLoss()).isFalse();
            assertThat(result.p50Millis()).isGreaterThanOrEqualTo(0);
            assertThat(result.p95Millis()).isGreaterThanOrEqualTo(result.p50Millis());
            assertThat(result.p99Millis()).isGreaterThanOrEqualTo(result.p95Millis());
        }
    }

    @Test
    void saturatedWorkersExposeRejectionsAndTimeouts() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        var result = FixedRateProfileRunner.run(1, 1_000, 30, Duration.ofMillis(30), index -> release.await());
        assertThat(result.succeeded()).isZero();
        assertThat(result.rejected()).isPositive();
        assertThat(result.timedOut()).isPositive();
        assertThat(result.succeeded() + result.failed() + result.rejected() + result.timedOut()).isEqualTo(30);
        assertThat(result.workersTerminated()).isFalse();
        assertThat(result.p95Millis()).isNaN();
    }

    @Test
    void refusesInvalidAndUnboundedSchedules() {
        for (int concurrency : new int[]{0, 2, 65}) {
            assertThatIllegalArgumentException().isThrownBy(() ->
                    FixedRateProfileRunner.run(concurrency, 50, 1, Duration.ofSeconds(1), index -> {}));
        }
        assertThatIllegalArgumentException().isThrownBy(() ->
                FixedRateProfileRunner.run(1, 0, 1, Duration.ofSeconds(1), index -> {}));
        assertThatIllegalArgumentException().isThrownBy(() ->
                FixedRateProfileRunner.run(1, 1, 302, Duration.ofSeconds(1), index -> {}));
        assertThatIllegalArgumentException().isThrownBy(() ->
                FixedRateProfileRunner.run(1, 50, 1, Duration.ZERO, index -> {}));
    }
}
