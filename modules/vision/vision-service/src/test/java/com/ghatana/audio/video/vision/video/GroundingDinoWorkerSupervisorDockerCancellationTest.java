package com.ghatana.audio.video.vision.video;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Opt-in native Docker test. The configured roots must be broker-owned pinned DEV inputs. */
class GroundingDinoWorkerSupervisorDockerCancellationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "MEDIA_DINO_NATIVE_ROOT", matches = ".+")
    void closeRemovesTheRunningOwnedWorkerAndRejectsItsResult() throws Exception {
        Path root = Path.of(System.getenv("MEDIA_DINO_NATIVE_ROOT"));
        String docker = System.getenv().getOrDefault("MEDIA_DINO_NATIVE_DOCKER", "docker");
        String image = System.getenv("MEDIA_DINO_NATIVE_IMAGE");
        require(image != null && image.matches("sha256:[a-f0-9]{64}"), "pinned image required");
        byte[] input = Files.readAllBytes(root.resolve("input.jpg"));
        String instance = sha(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        var config = new GroundingDinoWorkerConfig("dino-cancel-dev", image, root.resolve("app"),
                root.resolve("model"), Files.getOwner(root.resolve("app")));
        var real = new WhisperOciWorkerSupervisor.ProcessBuilderCommandRunner();
        var starting = new CountDownLatch(1);
        var ownedId = new AtomicReference<String>();
        var supervisor = new GroundingDinoWorkerSupervisor(docker, 65534, 65534, config, instance,
                (command, stdin, timeout, stdout, stderr) -> {
                    if (command.size() == 5 && command.subList(1, 4).equals(List.of("start", "--attach", "--interactive"))) {
                        ownedId.set(command.get(4));
                        starting.countDown();
                    }
                    return real.run(command, stdin, timeout, stdout, stderr);
                });
        var executor = Executors.newSingleThreadExecutor();
        var result = executor.submit(() -> supervisor.execute("dino-cancel-dev", "dog", sha(input), input, 120_000));
        try {
            long startDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (starting.getCount() != 0 && !result.isDone() && System.nanoTime() < startDeadline) {
                starting.await(100, TimeUnit.MILLISECONDS);
            }
            if (result.isDone()) result.get(); // Preserve the real preflight failure.
            require(starting.getCount() == 0, "worker did not reach start");
            String id = ownedId.get();
            require(id != null && id.matches("[a-f0-9]{64}"), "owned worker ID missing");
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            boolean running = false;
            while (System.nanoTime() < until && !result.isDone()) {
                var inspect = real.run(List.of(docker, "inspect", "--format", "{{.State.Running}} {{.State.Pid}}", id),
                        null, Duration.ofSeconds(5), 4096, 4096);
                String state = new String(inspect.stdout(), StandardCharsets.UTF_8).trim();
                if (inspect.exitCode() == 0 && state.matches("true [1-9][0-9]*")) { running = true; break; }
                Thread.sleep(100);
            }
            require(running, "owned worker was not observed running");
            long closeStarted = System.nanoTime();
            supervisor.close();
            require(System.nanoTime() - closeStarted < TimeUnit.SECONDS.toNanos(25), "close exceeded its bound");
            try {
                result.get(25, TimeUnit.SECONDS);
                throw new AssertionError("cancelled worker returned a result");
            } catch (ExecutionException cancelled) {
                require(cancelled.getCause() instanceof IOException, "unexpected cancellation failure");
            }
            var remaining = real.run(List.of(docker, "ps", "--all", "--quiet", "--filter",
                    "label=com.ghatana.media.dino.broker-instance=" + instance), null, Duration.ofSeconds(5), 4096, 4096);
            require(remaining.exitCode() == 0 && remaining.stdout().length == 0, "owned worker still exists");
            require(!supervisor.ready(), "closed supervisor became ready");
            try {
                supervisor.execute("dino-cancel-dev", "dog", sha(input), input, 1000);
                throw new AssertionError("closed supervisor admitted another request");
            } catch (IOException expected) { /* closed admission */ }
            System.out.println("DINO_NATIVE_CANCEL_PASS running=true removed=true result=REJECTED instance=" + instance);
        } finally {
            supervisor.close();
            result.cancel(true);
            executor.shutdownNow();
            require(executor.awaitTermination(30, TimeUnit.SECONDS), "worker executor did not stop");
        }
    }

    /** Enables the same test in a broker-owned native Docker staging environment. */
    public static void main(String[] args) throws Exception {
        new GroundingDinoWorkerSupervisorDockerCancellationTest()
                .closeRemovesTheRunningOwnedWorkerAndRejectsItsResult();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
