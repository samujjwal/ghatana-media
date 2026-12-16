package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
        }, clock::get, Duration.ofNanos(100));
        assertTrue(gate.ready());
        clock.set(99);
        assertTrue(gate.ready());
        assertEquals(1, calls.get());
        clock.set(100);
        assertFalse(gate.ready());
        clock.set(109);
        assertFalse(gate.ready());
        clock.set(110);
        assertTrue(gate.ready());
        assertEquals(3, calls.get());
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
