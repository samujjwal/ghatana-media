package com.ghatana.media.production.rendering;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BoundedProcessRunnerTimeoutTest {
    @TempDir Path temp;

    @Test
    void acceptsPositiveTimeoutLongerThanNanosecondRangeWithoutLeakingStartedChild() throws Exception {
        var result = BoundedProcessRunner.run(List.of("/bin/sleep", "0.2"), temp, Map.of(),
                Duration.ofSeconds(Long.MAX_VALUE), 0, 0, BoundedProcessRunner.CancellationToken.NEVER, null, 0);

        assertThat(result.end()).isEqualTo(BoundedProcessRunner.End.EXITED);
        assertThat(result.exitCode()).isZero();
    }

    @Test
    void terminatesStartedChildWhenCheckingTheExecutionFenceFails() throws Exception {
        Path pidFile = temp.resolve("child.pid");
        var child = new AtomicReference<ProcessHandle>();
        var fenceFailure = new IllegalStateException("execution fence unavailable");
        try {
            assertThatThrownBy(() -> BoundedProcessRunner.run(
                    List.of("/bin/sh", "-c", "echo $$ > child.pid; exec /bin/sleep 30"), temp, Map.of(),
                    Duration.ofSeconds(10), 0, 0, () -> {
                        if (!Files.exists(pidFile)) return false;
                        try {
                            String pid = Files.readString(pidFile).trim();
                            if (pid.isEmpty()) return false;
                            child.set(ProcessHandle.of(Long.parseLong(pid)).orElseThrow());
                        } catch (IOException failure) {
                            throw new IllegalStateException(failure);
                        }
                        assertThat(child.get().isAlive()).isTrue();
                        throw fenceFailure;
                    }, null, 0)).isSameAs(fenceFailure);
            assertThat(child.get()).isNotNull();
            assertThat(child.get().isAlive()).isFalse();
        } finally {
            if (child.get() != null && child.get().isAlive()) child.get().destroyForcibly();
        }
    }

    @Test
    void enforcesShortTimeoutForLongRunningChild() throws Exception {
        var result = BoundedProcessRunner.run(List.of("/bin/sleep", "2"), temp, Map.of(),
                Duration.ofMillis(50), 0, 0, BoundedProcessRunner.CancellationToken.NEVER, null, 0);

        assertThat(result.end()).isEqualTo(BoundedProcessRunner.End.TIMED_OUT);
    }

    @Test
    void cancellationIsAmbiguousWhenDescendantTerminationCannotBeConfirmed() {
        AtomicBoolean directProcessAlive = new AtomicBoolean(true);
        ProcessHandle stubbornDescendant = fakeHandle(200, new AtomicBoolean(true), List.of(), false);
        ProcessHandle root = fakeHandle(100, directProcessAlive, List.of(stubbornDescendant), true);
        AtomicReference<FakeProcess> started = new AtomicReference<>();

        assertThatThrownBy(() -> BoundedProcessRunner.run(List.of("fake"), temp, Map.of(),
                Duration.ofSeconds(2), 0, 0, () -> true, null, 0, builder -> {
                    FakeProcess process = new FakeProcess(directProcessAlive, root);
                    started.set(process);
                    return process;
                }))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("process tree termination could not be confirmed");

        assertThat(started.get()).isNotNull();
        assertThat(started.get().isAlive()).isFalse();
    }

    private static ProcessHandle fakeHandle(long pid, AtomicBoolean alive, List<ProcessHandle> descendants,
                                            boolean destroyStopsProcess) {
        return (ProcessHandle) Proxy.newProxyInstance(
                ProcessHandle.class.getClassLoader(), new Class<?>[] {ProcessHandle.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "pid" -> pid;
                    case "isAlive" -> alive.get();
                    case "descendants", "children" -> descendants.stream();
                    case "destroy", "destroyForcibly" -> {
                        if (destroyStopsProcess) alive.set(false);
                        yield true;
                    }
                    case "supportsNormalTermination" -> false;
                    case "parent" -> Optional.empty();
                    case "info" -> ProcessHandle.current().info();
                    case "onExit" -> CompletableFuture.completedFuture((ProcessHandle) proxy);
                    case "compareTo" -> Long.compare(pid, ((ProcessHandle) arguments[0]).pid());
                    case "equals" -> proxy == arguments[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "fake-process-handle-" + pid;
                    default -> null;
                });
    }

    private static final class FakeProcess extends Process {
        private final AtomicBoolean alive;
        private final ProcessHandle handle;

        private FakeProcess(AtomicBoolean alive, ProcessHandle handle) {
            this.alive = alive;
            this.handle = handle;
        }

        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
        @Override public InputStream getInputStream() { return InputStream.nullInputStream(); }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public int waitFor() throws InterruptedException {
            while (alive.get()) Thread.sleep(10);
            return 137;
        }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (alive.get()) TimeUnit.NANOSECONDS.sleep(Math.min(unit.toNanos(timeout), TimeUnit.MILLISECONDS.toNanos(1)));
            return !alive.get();
        }
        @Override public int exitValue() {
            if (alive.get()) throw new IllegalThreadStateException("fake process is still alive");
            return 137;
        }
        @Override public void destroy() { alive.set(false); }
        @Override public Process destroyForcibly() { alive.set(false); return this; }
        @Override public boolean isAlive() { return alive.get(); }
        @Override public ProcessHandle toHandle() { return handle; }
    }
}
