package com.ghatana.media.launcher;

import io.grpc.Context;
import io.grpc.Status;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Bounds fresh stream preparations before they enter the existing creative and model admission.
 * Waiting calls hold no creative permit or request-ledger reservation. Delivery holds no permit.
 */
final class MediaDevSpeechSynthesisAdmission {
    private static final long CANCELLATION_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(25);
    private final Semaphore outstanding;
    private final Semaphore active;

    MediaDevSpeechSynthesisAdmission(int maxOutstanding, int concurrency) {
        if (concurrency < 1 || maxOutstanding < concurrency) {
            throw new IllegalArgumentException("invalid speech synthesis admission capacity");
        }
        outstanding = new Semaphore(maxOutstanding);
        active = new Semaphore(concurrency, true);
    }

    <T> T call(Duration wait, Supplier<T> operation) {
        Objects.requireNonNull(wait, "wait");
        Objects.requireNonNull(operation, "operation");
        if (wait.isNegative() || wait.isZero()) throw new IllegalArgumentException("positive wait required");
        Context context = Context.current();
        requireActive(context);
        if (!outstanding.tryAcquire()) throw capacity();
        boolean acquired = false;
        long started = System.nanoTime();
        try {
            long waitNanos = wait.toNanos();
            while (!acquired) {
                requireActive(context);
                long remaining = waitNanos - (System.nanoTime() - started);
                if (remaining <= 0) throw capacity();
                var deadline = context.getDeadline();
                if (deadline != null) remaining = Math.min(remaining, deadline.timeRemaining(TimeUnit.NANOSECONDS));
                if (remaining <= 0) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
                acquired = active.tryAcquire(Math.min(remaining, CANCELLATION_POLL_NANOS), TimeUnit.NANOSECONDS);
            }
            requireActive(context);
            return operation.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            requireActive(context);
            throw capacity();
        } finally {
            if (acquired) active.release();
            outstanding.release();
        }
    }

    private static void requireActive(Context context) {
        var deadline = context.getDeadline();
        if (deadline != null && deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
        if (context.isCancelled()) throw Status.CANCELLED.asRuntimeException();
    }

    private static MediaDevRenderAdmission.CapacityExhaustedException capacity() {
        return new MediaDevRenderAdmission.CapacityExhaustedException("global");
    }
}
