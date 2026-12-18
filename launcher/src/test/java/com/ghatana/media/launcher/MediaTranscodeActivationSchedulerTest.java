package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaTranscodeActivationSchedulerTest {
    private static final class TestRegistry extends SimpleMeterRegistry implements AutoCloseable { }

    private static MediaTranscodeActivationScheduler scheduler(SimpleMeterRegistry registry, int capacity) {
        return new MediaTranscodeActivationScheduler(1, capacity, new MediaTranscodeAdmissionMetrics(registry));
    }

    @Test
    void failedRegistrationAndFatalActivationReleaseTheirPendingEntries() throws Exception {
        try (var registry = new TestRegistry()) {
            var scheduler = scheduler(registry, 1);
            var failed = new AtomicReference<CompletableFuture<?>>();
            try {
                assertThatThrownBy(() -> scheduler.submit("job", future -> {
                    throw new IllegalStateException("registration failed");
                }, new Cancellation(), () -> {}, () -> CompletableFuture.completedFuture(null)))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(scheduler.submit("job", future -> { failed.set(future); return true; },
                        new Cancellation(), () -> {}, () -> { throw new AssertionError("activation failed"); }))
                        .isEqualTo(MediaTranscodeActivationScheduler.Submission.SCHEDULED);
                assertThat(failed.get().handle((value, failure) -> failure).get(5, TimeUnit.SECONDS))
                        .isInstanceOf(AssertionError.class);
                // Completion listeners may still be removing the pending entry when the
                // failed future becomes observable to this thread.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                MediaTranscodeActivationScheduler.Submission retry;
                do {
                    retry = scheduler.submit("job", future -> true, new Cancellation(), () -> {},
                            () -> CompletableFuture.completedFuture(null));
                    if (retry == MediaTranscodeActivationScheduler.Submission.REPLAY) Thread.sleep(1);
                } while (retry == MediaTranscodeActivationScheduler.Submission.REPLAY && System.nanoTime() < deadline);
                assertThat(retry).isEqualTo(MediaTranscodeActivationScheduler.Submission.SCHEDULED);
            } finally {
                assertThat(scheduler.shutdownAndAwait(Duration.ofSeconds(5))).isTrue();
            }
        }
    }

    @Test
    void rejectsSaturatedQueueAndCompletesRejectedRegistration() throws Exception {
        try (var registry = new TestRegistry()) {
            var scheduler = scheduler(registry, 1);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var rejected = new AtomicReference<CompletableFuture<?>>();
            try {
                assertThat(scheduler.submit("first", future -> true, new Cancellation(), () -> {}, () -> {
                    entered.countDown();
                    await(release);
                    return CompletableFuture.completedFuture(null);
                })).isEqualTo(MediaTranscodeActivationScheduler.Submission.SCHEDULED);
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(scheduler.submit("queued", future -> true, new Cancellation(), () -> {},
                        () -> CompletableFuture.completedFuture(null)))
                        .isEqualTo(MediaTranscodeActivationScheduler.Submission.SCHEDULED);
                assertThat(scheduler.submit("overflow", future -> { rejected.set(future); return true; },
                        new Cancellation(), () -> {}, () -> CompletableFuture.completedFuture(null)))
                        .isEqualTo(MediaTranscodeActivationScheduler.Submission.REJECTED);
                assertThat(rejected.get().isCompletedExceptionally()).isTrue();
            } finally {
                release.countDown();
                assertThat(scheduler.shutdownAndAwait(Duration.ofSeconds(5))).isTrue();
            }
        }
    }

    @Test
    void cancellationBeforeActivationSkipsProviderAndReplaySharesThePendingWork() throws Exception {
        try (var registry = new TestRegistry()) {
            var scheduler = scheduler(registry, 2);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var cancelled = new CountDownLatch(1);
            var calls = new AtomicInteger();
            var token = new Cancellation();
            try {
                scheduler.submit("blocker", future -> true, new Cancellation(), () -> {}, () -> {
                    entered.countDown();
                    await(release);
                    return CompletableFuture.completedFuture(null);
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(scheduler.submit("job", future -> true, token, cancelled::countDown, () -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(null);
                })).isEqualTo(MediaTranscodeActivationScheduler.Submission.SCHEDULED);
                assertThat(scheduler.submit("job", future -> true, new Cancellation(), () -> {},
                        () -> { calls.incrementAndGet(); return CompletableFuture.completedFuture(null); }))
                        .isEqualTo(MediaTranscodeActivationScheduler.Submission.REPLAY);
                token.cancel();
                release.countDown();
                assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(calls.get()).isZero();
            } finally {
                release.countDown();
                assertThat(scheduler.shutdownAndAwait(Duration.ofSeconds(5))).isTrue();
            }
        }
    }

    @Test
    void shutdownCompletesQueuedRegistrationsAndCanBeRetriedAfterTimeout() throws Exception {
        try (var registry = new TestRegistry()) {
            var scheduler = scheduler(registry, 1);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var queued = new AtomicReference<CompletableFuture<?>>();
            try {
                scheduler.submit("running", future -> true, new Cancellation(), () -> {}, () -> {
                    entered.countDown();
                    boolean done = false;
                    while (!done) {
                        try { release.await(); done = true; }
                        catch (InterruptedException ignored) { /* simulate an interrupt-resistant store call */ }
                    }
                    return CompletableFuture.completedFuture(null);
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                scheduler.submit("queued", future -> { queued.set(future); return true; }, new Cancellation(),
                        () -> {}, () -> CompletableFuture.completedFuture(null));
                assertThat(scheduler.shutdownAndAwait(Duration.ofMillis(10))).isFalse();
                assertThat(queued.get().isCompletedExceptionally()).isTrue();
            } finally {
                release.countDown();
                assertThat(scheduler.shutdownAndAwait(Duration.ofSeconds(5))).isTrue();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
