package com.ghatana.media.launcher;

import io.grpc.Context;
import io.grpc.Status;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Bounds concurrent database-heavy speech stream checks without holding a permit during delivery. */
final class MediaDevSpeechReadAdmission {
    private static final long CANCELLATION_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(25);
    private final Semaphore permits;
    private final long waitNanos;

    MediaDevSpeechReadAdmission(int concurrency, Duration wait) {
        if (concurrency < 1 || wait.isNegative() || wait.isZero()) {
            throw new IllegalArgumentException("positive speech read capacity and wait are required");
        }
        permits = new Semaphore(concurrency, true);
        waitNanos = wait.toNanos();
    }

    <T> T call(Supplier<T> operation) {
        Objects.requireNonNull(operation, "operation");
        Context context = Context.current();
        long started = System.nanoTime();
        boolean acquired = false;
        try {
            while (!acquired) {
                requireActive(context);
                long remaining = waitNanos - (System.nanoTime() - started);
                if (remaining <= 0) throw unavailable();
                var deadline = context.getDeadline();
                if (deadline != null) remaining = Math.min(remaining, deadline.timeRemaining(TimeUnit.NANOSECONDS));
                if (remaining <= 0) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
                acquired = permits.tryAcquire(Math.min(remaining, CANCELLATION_POLL_NANOS), TimeUnit.NANOSECONDS);
            }
            requireActive(context);
            T result = operation.get();
            requireActive(context);
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            requireActive(context);
            throw unavailable();
        } finally {
            if (acquired) permits.release();
        }
    }

    private static void requireActive(Context context) {
        var deadline = context.getDeadline();
        if (deadline != null && deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
        if (context.isCancelled()) throw Status.CANCELLED.asRuntimeException();
    }

    void run(Runnable operation) {
        call(() -> { operation.run(); return null; });
    }

    private static MediaDevSpeechRuntime.SpeechRefusedException unavailable() {
        return new MediaDevSpeechRuntime.SpeechRefusedException(503, "SPEECH_STREAM_READ_CAPACITY",
                "speech stream read capacity is unavailable; retry the same request");
    }
}
