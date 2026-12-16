package com.ghatana.media.launcher;

import java.time.Duration;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Coalesces the expensive runtime health probe used as a coarse HTTP admission check. */
final class MediaRequestReadiness {
    private record Observation(boolean ready, long observedAt) { }

    private final BooleanSupplier probe;
    private final LongSupplier clock;
    private final long readyAgeNanos;
    private volatile Observation observation;

    MediaRequestReadiness(BooleanSupplier probe, LongSupplier clock, Duration readyAge) {
        this.probe = Objects.requireNonNull(probe);
        this.clock = Objects.requireNonNull(clock);
        this.readyAgeNanos = Objects.requireNonNull(readyAge).toNanos();
        if (readyAgeNanos <= 0) throw new IllegalArgumentException("positive readiness age required");
    }

    boolean ready() {
        Observation current = observation;
        if (fresh(current, clock.getAsLong())) return current.ready();
        synchronized (this) {
            current = observation;
            if (fresh(current, clock.getAsLong())) return current.ready();
            boolean ready;
            try {
                ready = probe.getAsBoolean();
            } catch (RuntimeException unavailable) {
                ready = false;
            }
            observation = new Observation(ready, clock.getAsLong());
            return ready;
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
