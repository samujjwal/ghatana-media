package com.ghatana.media.launcher;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;

/** Bounded handoff for already durable transcode admissions. */
final class MediaTranscodeActivationScheduler {
    enum Submission { SCHEDULED, REPLAY, REJECTED }

    private final ThreadPoolExecutor executor;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> pending = new ConcurrentHashMap<>();
    private final MediaTranscodeAdmissionMetrics metrics;

    MediaTranscodeActivationScheduler(int workers, int queueCapacity, MediaTranscodeAdmissionMetrics metrics) {
        if (workers < 1 || queueCapacity < 1) throw new IllegalArgumentException("positive activation bounds required");
        this.metrics = Objects.requireNonNull(metrics);
        AtomicInteger sequence = new AtomicInteger();
        executor = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity), task -> {
                    Thread thread = new Thread(task, "media-transcode-activation-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }

    /** Registration occurs before a worker can run, so cancellation can always find the handoff. */
    Submission submit(String jobId, Predicate<CompletableFuture<?>> register, Cancellation cancellation,
            Runnable cancelledBeforeActivation, Supplier<CompletableFuture<?>> activation) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        if (pending.putIfAbsent(jobId, completion) != null) return Submission.REPLAY;
        completion.whenComplete((ignored, failure) -> pending.remove(jobId, completion));
        final boolean registered;
        try {
            registered = register.test(completion);
        } catch (RuntimeException | Error failure) {
            completion.completeExceptionally(failure);
            throw failure;
        }
        if (!registered) {
            completion.complete(null);
            return Submission.REPLAY;
        }
        long queuedAt = System.nanoTime();
        Task task = new Task(completion, () -> {
            metrics.record(MediaTranscodeAdmissionMetrics.Stage.ACTIVATION_QUEUE, System.nanoTime() - queuedAt);
            if (cancellation.cancelled()) {
                cancelledBeforeActivation.run();
                completion.completeExceptionally(new java.util.concurrent.CancellationException("activation cancelled"));
                return;
            }
            CompletableFuture<?> result = Objects.requireNonNull(activation.get());
            result.whenComplete((value, failure) -> {
                if (failure == null) completion.complete(null);
                else completion.completeExceptionally(failure);
            });
        });
        try {
            executor.execute(task);
            return Submission.SCHEDULED;
        } catch (RejectedExecutionException rejected) {
            task.discard(rejected);
            return Submission.REJECTED;
        }
    }

    /** Stop queued work and wait for synchronous activation to leave its store boundaries. */
    boolean shutdownAndAwait(Duration timeout) {
        List<Runnable> abandoned = executor.shutdownNow();
        for (Runnable task : abandoned) {
            if (task instanceof Task activation) activation.discard(new RejectedExecutionException("runtime stopped"));
        }
        boolean interrupted = false;
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (!executor.isTerminated()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                try {
                    executor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException interruption) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static final class Task implements Runnable {
        private final CompletableFuture<Void> completion;
        private final Runnable operation;
        private final AtomicBoolean started = new AtomicBoolean();

        Task(CompletableFuture<Void> completion, Runnable operation) {
            this.completion = completion;
            this.operation = operation;
        }

        @Override public void run() {
            if (!started.compareAndSet(false, true) || completion.isCancelled()) return;
            try {
                operation.run();
            } catch (RuntimeException failure) {
                completion.completeExceptionally(failure);
            } catch (Error failure) {
                completion.completeExceptionally(failure);
                throw failure;
            }
        }

        void discard(RuntimeException failure) {
            if (started.compareAndSet(false, true)) completion.completeExceptionally(failure);
        }
    }
}
