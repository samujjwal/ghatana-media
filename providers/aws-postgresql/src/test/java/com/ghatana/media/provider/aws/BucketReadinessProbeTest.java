package com.ghatana.media.provider.aws;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class BucketReadinessProbeTest {
    @Test
    void callersDuringSuccessfulHeadRequireFreshHeadAndAllObserveItsFailure() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var heads = new AtomicInteger();
        var unavailable = new IllegalStateException("bucket unavailable");
        var probe = new BucketReadinessProbe(() -> {
            int call = heads.incrementAndGet();
            if (call == 1) {
                started.countDown();
                try {
                    assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            }
            if (call == 2) throw unavailable;
        });
        var failures = new AtomicInteger();
        var group = new ArrayList<Thread>();
        var first = java.util.concurrent.CompletableFuture.runAsync(probe::verify, Thread::startVirtualThread);
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 64; i++) {
                group.add(Thread.startVirtualThread(() -> {
                    try {
                        probe.verify();
                    } catch (IllegalStateException failure) {
                        if (failure.getCause() == unavailable) failures.incrementAndGet();
                    }
                }));
            }
            // Wait for the entire group to queue before unblocking the first HEAD.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (group.stream().anyMatch(t -> t.getState() != Thread.State.BLOCKED
                    && t.getState() != Thread.State.WAITING)) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(1);
            }
            assertThat(heads.get()).isOne();
        } finally {
            release.countDown();
        }
        first.get(5, TimeUnit.SECONDS);
        for (Thread thread : group) assertThat(thread.join(Duration.ofSeconds(5))).isTrue();
        assertThat(failures.get()).isEqualTo(64);
        assertThat(heads.get()).isEqualTo(2);
        probe.verify();
        probe.verify();
        assertThat(heads.get()).isEqualTo(4);
    }
}
