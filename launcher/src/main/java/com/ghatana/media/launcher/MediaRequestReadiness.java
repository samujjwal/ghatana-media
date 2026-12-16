package com.ghatana.media.launcher;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Coalesces the expensive runtime health probe used as a coarse HTTP admission check. */
final class MediaRequestReadiness {
    private record Observation(boolean ready, long observedAt) { }

    private final BooleanSupplier probe;
    private final LongSupplier clock;
    private final long readyAgeNanos;
    private final long waitNanos;
    private final Executor refreshExecutor;
    private CompletableFuture<Observation> refreshing;
    private volatile Observation observation;

    MediaRequestReadiness(BooleanSupplier probe, LongSupplier clock, Duration readyAge) {
        this(probe, clock, readyAge, task -> Thread.startVirtualThread(task));
    }

    MediaRequestReadiness(BooleanSupplier probe, LongSupplier clock, Duration readyAge, Executor refreshExecutor) {
        this(probe, clock, readyAge, refreshExecutor, Duration.ofSeconds(5));
    }

    MediaRequestReadiness(BooleanSupplier probe, LongSupplier clock, Duration readyAge, Executor refreshExecutor,
                          Duration wait) {
        this.probe = Objects.requireNonNull(probe);
        this.clock = Objects.requireNonNull(clock);
        this.refreshExecutor = Objects.requireNonNull(refreshExecutor);
        this.readyAgeNanos = Objects.requireNonNull(readyAge).toNanos();
        this.waitNanos = Objects.requireNonNull(wait).toNanos();
        if (readyAgeNanos <= 0 || waitNanos <= 0) throw new IllegalArgumentException("positive readiness bounds required");
    }

    boolean ready() {
        Observation current = observation;
        long now = clock.getAsLong();
        if (fresh(current, now)) {
            long age = current.ready() ? readyAgeNanos : Math.max(1, readyAgeNanos / 10);
            // Fresh observations can be served while a single early refresh runs.
            if (now - current.observedAt() >= Math.max(1, age / 2)) refresh();
            current = observation;
            return fresh(current, clock.getAsLong()) && current.ready();
        }
        // Cold or expired observations cannot authorize a request. Wait for the same
        // real probe as other callers, with a bound even when the dependency hangs.
        try {
            refresh().get(waitNanos, TimeUnit.NANOSECONDS);
            current = observation;
            return fresh(current, clock.getAsLong()) && current.ready();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException unavailable) {
            return false;
        }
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

    private CompletableFuture<Observation> refresh() {
        final CompletableFuture<Observation> pending;
        synchronized (this) {
            if (refreshing != null) return refreshing;
            pending = new CompletableFuture<>();
            refreshing = pending;
        }
        try {
            refreshExecutor.execute(() -> {
                try { pending.complete(observe()); }
                catch (RuntimeException | Error failure) { pending.completeExceptionally(failure); }
                finally { clearRefresh(pending); }
            });
        } catch (RuntimeException unavailable) {
            pending.completeExceptionally(unavailable);
            clearRefresh(pending);
        }
        return pending;
    }

    private synchronized void clearRefresh(CompletableFuture<Observation> pending) {
        if (refreshing == pending) refreshing = null;
    }

    private boolean fresh(Observation current, long now) {
        if (current == null) return false;
        long elapsed = now - current.observedAt();
        // Retry an unavailable dependency sooner than a healthy observation expires.
        long age = current.ready() ? readyAgeNanos : Math.max(1, readyAgeNanos / 10);
        return elapsed >= 0 && elapsed < age;
    }
}
