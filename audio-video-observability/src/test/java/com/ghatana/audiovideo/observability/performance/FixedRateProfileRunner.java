package com.ghatana.audiovideo.observability.performance;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;

/**
 * Test-side fixed-rate workload driver. Latency starts at the scheduled arrival,
 * including scheduler and queue delay. A caller must supply the actual authorized
 * operation and independently qualify its host before making any capacity claim.
 */
public final class FixedRateProfileRunner {
    private FixedRateProfileRunner() {}

    @FunctionalInterface
    public interface Operation {
        void run(int index) throws Exception;
    }

    public record Result(int offered, int succeeded, int failed, int rejected, int timedOut,
                         boolean workersTerminated, double p50Millis, double p95Millis,
                         double p99Millis) {
        public Result {
            if (offered < 1 || succeeded < 0 || failed < 0 || rejected < 0 || timedOut < 0
                    || (long) succeeded + failed + rejected + timedOut != offered) {
                throw new IllegalArgumentException("Invalid fixed-rate operation counts");
            }
        }

        public boolean completedWithoutLoss() {
            return workersTerminated && succeeded == offered;
        }
    }

    private static final int PENDING = 0, RUNNING = 1, SUCCEEDED = 2, FAILED = 3, REJECTED = 4, TIMED_OUT = 5;

    /**
     * Offer exactly {@code operations} arrivals at the requested rate. Queue
     * capacity is bounded by concurrency. Unfinished work is interrupted after
     * the final scheduled arrival plus {@code drainBudget}.
     */
    public static Result run(int concurrency, int requestsPerSecond, int operations,
                             Duration drainBudget, Operation operation) throws InterruptedException {
        if ((concurrency != 1 && concurrency != 16 && concurrency != 64)
                || requestsPerSecond < 1 || requestsPerSecond > 1_000
                || operations < 1 || operations > MediaResourceProfileHarness.MAX_QUALIFICATION_OPERATIONS_PER_SURFACE
                || drainBudget == null || drainBudget.isNegative() || drainBudget.isZero()
                || drainBudget.compareTo(MediaResourceProfileHarness.MAX_BUDGET) > 0 || operation == null) {
            throw new IllegalArgumentException("Invalid fixed-rate workload");
        }
        long interval = TimeUnit.SECONDS.toNanos(1) / requestsPerSecond;
        // Avoid accepting an accidentally multi-hour workload.
        long window = Math.multiplyExact((long) operations - 1, interval);
        if (window > Duration.ofMinutes(5).toNanos()) {
            throw new IllegalArgumentException("Fixed-rate window exceeds five minutes");
        }
        AtomicIntegerArray states = new AtomicIntegerArray(operations);
        AtomicLongArray latencies = new AtomicLongArray(operations);
        ThreadPoolExecutor workers = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(concurrency), runnable -> {
                    Thread thread = new Thread(runnable, "media-fixed-rate-worker");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        workers.prestartAllCoreThreads();
        long start = System.nanoTime();
        boolean terminated;
        try {
            for (int i = 0; i < operations; i++) {
                long arrival = start + i * interval;
                await(arrival);
                final int index = i;
                try {
                    workers.execute(() -> {
                        if (!states.compareAndSet(index, PENDING, RUNNING)) return;
                        try {
                            operation.run(index);
                            latencies.set(index, Math.max(0, System.nanoTime() - arrival));
                            states.compareAndSet(index, RUNNING, SUCCEEDED);
                        } catch (Exception failure) {
                            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                            latencies.set(index, Math.max(0, System.nanoTime() - arrival));
                            states.compareAndSet(index, RUNNING, FAILED);
                        } catch (Error failure) {
                            latencies.set(index, Math.max(0, System.nanoTime() - arrival));
                            states.compareAndSet(index, RUNNING, FAILED);
                            throw failure;
                        }
                    });
                } catch (RejectedExecutionException rejected) {
                    states.compareAndSet(index, PENDING, REJECTED);
                }
            }
            workers.shutdown();
            long deadline = start + window + drainBudget.toNanos();
            terminated = workers.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } finally {
            workers.shutdownNow();
            for (int i = 0; i < operations; i++) {
                if (!states.compareAndSet(i, PENDING, TIMED_OUT)) states.compareAndSet(i, RUNNING, TIMED_OUT);
            }
        }
        int succeeded = 0, failed = 0, rejected = 0, timedOut = 0, measured = 0;
        long[] samples = new long[operations];
        for (int i = 0; i < operations; i++) {
            switch (states.get(i)) {
                case SUCCEEDED -> { succeeded++; samples[measured++] = latencies.get(i); }
                case FAILED -> { failed++; samples[measured++] = latencies.get(i); }
                case REJECTED -> rejected++;
                case TIMED_OUT -> timedOut++;
                default -> throw new IllegalStateException("Unclassified operation");
            }
        }
        Arrays.sort(samples, 0, measured);
        return new Result(operations, succeeded, failed, rejected, timedOut, terminated,
                percentile(samples, measured, .50), percentile(samples, measured, .95),
                percentile(samples, measured, .99));
    }

    private static void await(long arrival) throws InterruptedException {
        for (;;) {
            if (Thread.interrupted()) throw new InterruptedException();
            long remaining = arrival - System.nanoTime();
            if (remaining <= 0) return;
            LockSupport.parkNanos(remaining);
        }
    }

    private static double percentile(long[] samples, int count, double quantile) {
        if (count == 0) return Double.NaN;
        return samples[(int) Math.ceil(count * quantile) - 1] / 1_000_000.0;
    }
}
