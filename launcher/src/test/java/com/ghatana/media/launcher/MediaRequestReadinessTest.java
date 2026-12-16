package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MediaRequestReadinessTest {
    @Test void refreshesHealthyAndFailedObservationsWithinTheirBounds() {
        var clock = new AtomicLong();
        var calls = new AtomicInteger();
        var gate = new MediaRequestReadiness(() -> {
            int call = calls.incrementAndGet();
            if (call == 2) throw new IllegalStateException("unavailable");
            return true;
        }, clock::get, Duration.ofNanos(100), Runnable::run);
        assertTrue(gate.ready());
        clock.set(49);
        assertTrue(gate.ready());
        assertEquals(1, calls.get());
        clock.set(50);
        assertFalse(gate.ready());
        clock.set(54);
        assertFalse(gate.ready());
        clock.set(55);
        assertTrue(gate.ready());
        assertEquals(3, calls.get());
    }

    @Test void earlyRefreshDoesNotBlockFreshRequestsOrExtendExpiredObservation() throws Exception {
        var clock = new AtomicLong();
        var calls = new AtomicInteger();
        var scheduled = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var first = new AtomicBoolean(true);
        var gate = new MediaRequestReadiness(() -> calls.incrementAndGet() == 1,
                clock::get, Duration.ofNanos(100), task -> {
                    if (first.getAndSet(false)) task.run(); else scheduled.add(task);
                });
        assertTrue(gate.ready());
        clock.set(50);
        assertTrue(gate.ready());
        assertTrue(gate.ready());
        assertEquals(1, scheduled.size());
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            clock.set(100);
            var expired = workers.submit(gate::ready);
            assertFalse(expired.isDone());
            assertEquals(1, scheduled.size());
            scheduled.remove().run();
            assertFalse(expired.get(5, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
        }
    }

    @Test void rejectedRefreshCannotExtendAnExpiredObservation() {
        var clock = new AtomicLong();
        var first = new AtomicBoolean(true);
        var gate = new MediaRequestReadiness(() -> true, clock::get, Duration.ofNanos(100),
                task -> {
                    if (first.getAndSet(false)) task.run();
                    else throw new java.util.concurrent.RejectedExecutionException();
                });
        assertTrue(gate.ready());
        clock.set(100);
        assertFalse(gate.ready());
        var cold = new MediaRequestReadiness(() -> true, clock::get, Duration.ofNanos(100),
                task -> { throw new java.util.concurrent.RejectedExecutionException(); });
        assertFalse(cold.ready());
    }

    @Test void idleRequestRecoversOnItsFirstFreshProbe() {
        var clock = new AtomicLong();
        var calls = new AtomicInteger();
        var gate = new MediaRequestReadiness(() -> { calls.incrementAndGet(); return true; },
                clock::get, Duration.ofNanos(100), Runnable::run);
        assertTrue(gate.ready());
        clock.set(10_000);
        assertTrue(gate.ready());
        assertEquals(2, calls.get());
    }

    @Test void expiredAndColdWaitsAreBoundedAndShareTheSameProbe() throws Exception {
        var clock = new AtomicLong();
        var calls = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var initial = new AtomicBoolean(true);
        var gate = new MediaRequestReadiness(() -> {
            calls.incrementAndGet();
            if (initial.getAndSet(false)) return true;
            entered.countDown();
            try { release.await(); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            return true;
        }, clock::get, Duration.ofNanos(100), task -> Thread.startVirtualThread(task), Duration.ofMillis(100));
        assertTrue(gate.ready());
        clock.set(100);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(gate::ready);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var second = workers.submit(gate::ready);
            assertFalse(first.get(5, TimeUnit.SECONDS));
            assertFalse(second.get(5, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
        } finally {
            release.countDown();
        }
        var cold = new MediaRequestReadiness(() -> true, clock::get, Duration.ofNanos(100),
                task -> { }, Duration.ofMillis(10));
        assertFalse(cold.ready());
    }

    @Test void concurrentRequestsShareOneProbe() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var gate = new MediaRequestReadiness(() -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("probe timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
            return true;
        }, () -> 0L, Duration.ofSeconds(2));
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(gate::ready);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var second = workers.submit(gate::ready);
            release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS));
            assertTrue(second.get(5, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
        }
    }
}
