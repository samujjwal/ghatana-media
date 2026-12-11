package com.ghatana.media.production.rendering;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs one external program with an argument array (never a shell), a cleared environment, no stdin,
 * bounded stdout/stderr capture, a wall-clock deadline, cooperative cancellation, an optional watched
 * output-file byte ceiling, and process-tree termination. Stderr content is retained only as a byte
 * count and SHA-256; it is deliberately not exposed so tool diagnostics cannot leak into errors.
 */
public final class BoundedProcessRunner {
    private static final long POLL_MILLIS = 20;
    private static final long TERMINATION_CONFIRMATION_MILLIS = 5_000;

    private BoundedProcessRunner() { }

    @FunctionalInterface
    public interface CancellationToken {
        boolean isCancelled();
        CancellationToken NEVER = () -> false;
    }

    @FunctionalInterface
    public interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    /** Simple settable token. */
    public static final class CancellationSource implements CancellationToken {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        public void cancel() { cancelled.set(true); }
        @Override public boolean isCancelled() { return cancelled.get(); }
    }

    public enum End { EXITED, TIMED_OUT, CANCELLED, STDOUT_OVERFLOW, WATCHED_FILE_TOO_LARGE }

    public record Result(End end, int exitCode, byte[] stdout, long stderrBytes, String stderrSha256) {
        @Override public byte[] stdout() { return stdout.clone(); }
        public boolean succeeded() { return end == End.EXITED && exitCode == 0; }
        @Override public String toString() {
            return "Result[end=" + end + ", exitCode=" + exitCode + ", stdoutBytes=" + stdout.length
                    + ", stderrBytes=" + stderrBytes + "]";
        }
    }

    /**
     * @param watchedFile optional file whose size is polled; the process is killed when it exceeds
     *                    {@code watchedMaxBytes}
     * @throws IOException when the process cannot be started
     */
    public static Result run(List<String> command, Path workingDirectory, Map<String, String> environment,
            Duration timeout, int maxStdoutBytes, int maxStderrBytes, CancellationToken cancellation,
            Path watchedFile, long watchedMaxBytes) throws IOException {
        return run(command, workingDirectory, environment, timeout, maxStdoutBytes, maxStderrBytes,
                cancellation, watchedFile, watchedMaxBytes, ProcessBuilder::start);
    }

    public static Result run(List<String> command, Path workingDirectory, Map<String, String> environment,
            Duration timeout, int maxStdoutBytes, int maxStderrBytes, CancellationToken cancellation,
            Path watchedFile, long watchedMaxBytes, ProcessStarter starter) throws IOException {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(starter, "starter");
        if (command.isEmpty() || timeout.isNegative() || timeout.isZero() || maxStdoutBytes < 0 || maxStderrBytes < 0) {
            throw new IllegalArgumentException("invalid process invocation");
        }
        ProcessBuilder builder = new ProcessBuilder(List.copyOf(command));
        if (workingDirectory != null) builder.directory(workingDirectory.toFile());
        builder.environment().clear();
        builder.environment().putAll(environment == null ? Map.of() : environment);
        builder.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        Process process = starter.start(builder);
        ProcessHandle processHandle = process.toHandle();
        Map<Long, ProcessHandle> observedDescendants = new LinkedHashMap<>();
        Capture out = new Capture(process.getInputStream(), maxStdoutBytes, "bounded-process-stdout");
        Capture err = new Capture(process.getErrorStream(), maxStderrBytes, "bounded-process-stderr");
        CancellationToken token = cancellation == null ? CancellationToken.NEVER : cancellation;
        long startedNanos = System.nanoTime();
        long timeoutBudgetNanos = timeoutNanos(timeout);
        End end = End.EXITED;
        try {
            while (true) {
                collectDescendants(processHandle, observedDescendants);
                if (process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    // Capture children that were spawned immediately before the direct process exited.
                    collectDescendants(processHandle, observedDescendants);
                    break;
                }
                if (token.isCancelled()) { end = End.CANCELLED; break; }
                // Compare elapsed time instead of adding a potentially saturated timeout to the
                // monotonic clock; that addition can overflow for large positive Durations.
                if (System.nanoTime() - startedNanos >= timeoutBudgetNanos) { end = End.TIMED_OUT; break; }
                if (out.total.get() > maxStdoutBytes) { end = End.STDOUT_OVERFLOW; break; }
                if (watchedFile != null && size(watchedFile) > watchedMaxBytes) {
                    end = End.WATCHED_FILE_TOO_LARGE;
                    break;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            end = End.CANCELLED;
        } finally {
            IOException terminationFailure = null;
            try {
                // Confirm the whole tree before returning any terminal result, including EXITED. A direct
                // process can exit while a descendant still owns the output file or continues the effect.
                killTree(process, processHandle, observedDescendants);
            } catch (IOException failure) {
                terminationFailure = failure;
            }
            out.join();
            err.join();
            if (terminationFailure != null) throw terminationFailure;
        }
        if (end == End.EXITED && out.total.get() > maxStdoutBytes) end = End.STDOUT_OVERFLOW;
        if (end == End.EXITED && watchedFile != null && size(watchedFile) > watchedMaxBytes) {
            end = End.WATCHED_FILE_TOO_LARGE;
        }
        int exit = process.isAlive() ? -1 : process.exitValue();
        return new Result(end, exit, out.bytes(), err.total.get(), err.sha256());
    }

    /**
     * Keep every positive {@link Duration} representable as a finite monotonic deadline. A Duration
     * may be larger than {@code long} nanoseconds; saturating it avoids throwing after the child has
     * started (which would otherwise leave an unobserved process running).
     */
    private static long timeoutNanos(Duration timeout) {
        try {
            return timeout.toNanos();
        } catch (ArithmeticException tooLarge) {
            return Long.MAX_VALUE;
        }
    }

    private static long size(Path file) {
        try {
            return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? Files.size(file) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void killTree(Process process, ProcessHandle root, Map<Long, ProcessHandle> observed)
            throws IOException {
        boolean interrupted = Thread.interrupted();
        long startedNanos = System.nanoTime();
        IOException inspectionFailure = null;
        try {
            while (true) {
                try {
                    collectDescendants(root, observed);
                } catch (IOException failure) {
                    if (inspectionFailure == null) inspectionFailure = failure;
                }

                for (ProcessHandle descendant : observed.values()) {
                    try {
                        if (descendant.isAlive()) descendant.destroyForcibly();
                    } catch (RuntimeException ignored) {
                        // Keep polling. If this process remains alive at the deadline, finality is ambiguous.
                    }
                }
                try {
                    if (root.isAlive()) root.destroyForcibly();
                    if (process.isAlive()) process.destroyForcibly();
                } catch (RuntimeException ignored) {
                    // The process state below decides whether termination was confirmed.
                }

                try {
                    process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException cancellationInterrupted) {
                    interrupted = true;
                }

                boolean treeStopped;
                try {
                    treeStopped = !process.isAlive() && !root.isAlive()
                            && observed.values().stream().noneMatch(ProcessHandle::isAlive);
                } catch (RuntimeException unavailable) {
                    treeStopped = false;
                    if (inspectionFailure == null) {
                        inspectionFailure = new IOException("process tree termination could not be inspected", unavailable);
                    }
                }
                if (treeStopped && inspectionFailure == null) return;
                if (System.nanoTime() - startedNanos
                        >= TimeUnit.MILLISECONDS.toNanos(TERMINATION_CONFIRMATION_MILLIS)) {
                    throw new IOException("process tree termination could not be confirmed within "
                            + TERMINATION_CONFIRMATION_MILLIS + " ms", inspectionFailure);
                }
                try {
                    Thread.sleep(POLL_MILLIS);
                } catch (InterruptedException cancellationInterrupted) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void collectDescendants(ProcessHandle root, Map<Long, ProcessHandle> observed)
            throws IOException {
        try (var descendants = root.descendants()) {
            descendants.forEach(handle -> observed.put(handle.pid(), handle));
        } catch (RuntimeException unavailable) {
            throw new IOException("process descendants could not be inspected", unavailable);
        }
    }

    private static final class Capture implements Runnable {
        private final InputStream stream;
        private final int limit;
        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        private final MessageDigest digest = newDigest();
        final AtomicLong total = new AtomicLong();
        private final Thread thread;

        Capture(InputStream stream, int limit, String name) {
            this.stream = stream;
            this.limit = limit;
            this.thread = new Thread(this, name);
            this.thread.setDaemon(true);
            this.thread.start();
        }

        @Override public void run() {
            byte[] buffer = new byte[8192];
            try (stream) {
                int n;
                while ((n = stream.read(buffer)) >= 0) {
                    synchronized (this) {
                        long before = total.get();
                        int keep = (int) Math.max(0, Math.min(n, (long) limit - before));
                        if (keep > 0) {
                            kept.write(buffer, 0, keep);
                            digest.update(buffer, 0, keep);
                        }
                        total.addAndGet(n);
                    }
                }
            } catch (IOException ignored) {
                // stream closed by process kill
            }
        }

        void join() {
            try {
                thread.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        synchronized byte[] bytes() { return kept.toByteArray(); }
        synchronized String sha256() { return HexFormat.of().formatHex(((MessageDigest) cloneDigest()).digest()); }

        private Object cloneDigest() {
            try {
                return digest.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
        }

        private static MessageDigest newDigest() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
