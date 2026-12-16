package com.ghatana.media.launcher;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Coalesces the expensive runtime health probe used as a coarse HTTP admission check. */
final class MediaRequestReadiness {
    private record Observation(boolean ready, long observedAt) { }

    private final BooleanSupplier probe;
    private final LongSupplier clock;
    private final long readyAgeNanos;
    private final Executor refreshExecutor;
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Observation observation;

    MediaRequestReadiness(BooleanSupplier probe, LongSupplier clock, Duration readyAge) {
        this(probe, clock, readyAge, task -> Thread.startVirtualThread(task));
    }

    MediaRequestReadiness(BooleanSupplier probe, LongSupplier clock, Duration readyAge, Executor refreshExecutor) {
        this.probe = Objects.requireNonNull(probe);
        this.clock = Objects.requireNonNull(clock);
        this.refreshExecutor = Objects.requireNonNull(refreshExecutor);
        this.readyAgeNanos = Objects.requireNonNull(readyAge).toNanos();
        if (readyAgeNanos <= 0) throw new IllegalArgumentException("positive readiness age required");
    }

    boolean ready() {
        Observation current = observation;
        if (current == null) {
            synchronized (this) {
                current = observation;
                if (current == null) current = observe();
            }
        }
        long now = clock.getAsLong();
        long elapsed = now - current.observedAt();
        // Refresh before expiry so a remote health probe never blocks requests
        // behind a monitor. An expired observation still fails closed.
        long age = current.ready() ? readyAgeNanos : Math.max(1, readyAgeNanos / 10);
        if (elapsed < 0 || elapsed >= Math.max(1, age / 2)) refresh();
        current = observation;
        return fresh(current, clock.getAsLong()) && current.ready();
    }

    private Observation observe() {
        boolean ready;
        try {
            ready = probe.getAsBoolean();
        } catch (RuntimeException unavailable) {
            ready = false;
        }
        Observation result = new Observation(ready, clock.getAsLong());
        observation = result;
        return result;
    }

    private void refresh() {
        if (!refreshing.compareAndSet(false, true)) return;
        try {
            refreshExecutor.execute(() -> {
                try { observe(); }
                finally { refreshing.set(false); }
            });
        } catch (RuntimeException unavailable) {
            refreshing.set(false);
        }
    }

    private boolean fresh(Observation current, long now) {
        if (current == null) return false;
        long elapsed = now - current.observedAt();
        // Retry an unavailable dependency sooner than a healthy observation expires.
        long age = current.ready() ? readyAgeNanos : Math.max(1, readyAgeNanos / 10);
        return elapsed >= 0 && elapsed < age;
    }
}
