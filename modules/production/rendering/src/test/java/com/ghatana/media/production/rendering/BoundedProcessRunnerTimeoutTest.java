package com.ghatana.media.production.rendering;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
}
