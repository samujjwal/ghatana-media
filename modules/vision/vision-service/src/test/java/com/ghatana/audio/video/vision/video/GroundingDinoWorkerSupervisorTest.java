package com.ghatana.audio.video.vision.video;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GroundingDinoWorkerSupervisorTest {
    private static final String IMAGE = "sha256:" + "a".repeat(64);
    private static final String INSTANCE = "b".repeat(64);
    @TempDir Path root;

    @Test
    void requiresExplicitDevScopeAllowlistedImageAndExactProtectedFiles() throws Exception {
        var owner = Files.getOwner(root);
        var env = Map.of("MEDIA_OCI_BROKER_DINO_SCOPE", "DEV_ONLY",
                "MEDIA_OCI_BROKER_DINO_PROFILE_ID", "dino-dev",
                "MEDIA_OCI_BROKER_DINO_IMAGE", IMAGE,
                "MEDIA_OCI_BROKER_DINO_APP_ROOT", root.resolve("app").toString(),
                "MEDIA_OCI_BROKER_DINO_MODEL_ROOT", root.resolve("model").toString());
        Files.createDirectory(root.resolve("app"));
        Files.createDirectory(root.resolve("model"));
        assertThat(GroundingDinoWorkerConfig.load(Map.of(), Set.of(IMAGE), owner)).isEmpty();
        assertThat(GroundingDinoWorkerConfig.load(env, Set.of(), owner)).isEmpty();
        assertThat(GroundingDinoWorkerConfig.load(env, Set.of(IMAGE), owner)).isEmpty();
    }

    @Test
    void launchesOnlyFixedOfflineReadOnlySandboxAndRejectsBadRequests() throws Exception {
        var config = new GroundingDinoWorkerConfig("dino-dev", IMAGE, root.resolve("app"),
                root.resolve("model"), Files.getOwner(root));
        var supervisor = new GroundingDinoWorkerSupervisor("docker", 1000, 1000, config, INSTANCE,
                (command, input, timeout, stdout, stderr) -> { throw new AssertionError("No launch expected"); });
        List<String> command = supervisor.createCommand("media-dino-test", "test");
        assertThat(command).contains("--pull=never", "--platform=linux/amd64", "--network=none",
                "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges:true", "--interactive",
                "--memory=4294967296", "--memory-swap=4294967296", "--entrypoint=/usr/local/bin/python3",
                IMAGE, "-I", "/app/" + GroundingDinoWorkerConfig.WORKER);
        assertThat(command).contains("type=bind,source=" + config.appRoot() + ",target=/app,readonly",
                "type=bind,source=" + config.modelRoot() + ",target=/model,readonly");
        assertThatThrownBy(() -> supervisor.execute("other", "dog", "0".repeat(64), new byte[]{1}, 1000))
                .isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> supervisor.execute("dino-dev", "unapproved", "0".repeat(64), new byte[]{1}, 1000))
                .isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> supervisor.execute("dino-dev", "dog", "0".repeat(64), new byte[]{1}, 1000))
                .isInstanceOf(java.io.IOException.class);
        assertThat(supervisor.effectiveLimits(JsonMapper.builder().build().readTree("[{}]"), "test")).isFalse();
        supervisor.close();
    }

    @Test
    void closeAndCompletionRemoveTheActiveWorkerOnlyOnce() throws Exception {
        var config = new GroundingDinoWorkerConfig("dino-dev", IMAGE, root.resolve("app"),
                root.resolve("model"), Files.getOwner(root));
        var removing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var removals = new AtomicInteger();
        var supervisor = new GroundingDinoWorkerSupervisor("docker", 1000, 1000, config, INSTANCE,
                (command, input, timeout, stdout, stderr) -> {
                    assertThat(command).containsExactly("docker", "rm", "--force", "c".repeat(64));
                    removals.incrementAndGet();
                    removing.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new java.io.IOException("test timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(interrupted);
                    }
                    return new WhisperOciWorkerSupervisor.CommandResult(0, null, null, false, false);
                });
        setActiveContainer(supervisor, "c".repeat(64));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var close = executor.submit(supervisor::close);
            assertThat(removing.await(5, TimeUnit.SECONDS)).isTrue();
            var finish = executor.submit(() -> supervisor.finish("c".repeat(64), "unused", "unused", true));
            release.countDown();
            close.get(5, TimeUnit.SECONDS);
            assertThat(finish.get(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
        supervisor.close();
        assertThat(removals).hasValue(1);
        assertThat(supervisor.ready()).isFalse();
    }

    @Test
    void failedRemovalClosesAdmissionAndCanBeRetriedOnClose() throws Exception {
        var config = new GroundingDinoWorkerConfig("dino-dev", IMAGE, root.resolve("app"),
                root.resolve("model"), Files.getOwner(root));
        var removals = new AtomicInteger();
        var supervisor = new GroundingDinoWorkerSupervisor("docker", 1000, 1000, config, INSTANCE,
                (command, input, timeout, stdout, stderr) -> new WhisperOciWorkerSupervisor.CommandResult(
                        removals.incrementAndGet() == 1 ? 1 : 0, null, null, false, false));
        setActiveContainer(supervisor, "c".repeat(64));
        assertThat(supervisor.finish("c".repeat(64), "unused", "unused", true)).isFalse();
        assertThat(supervisor.ready()).isFalse();
        supervisor.close();
        supervisor.close();
        assertThat(removals).hasValue(2);
    }

    /** Simulate the container ID published after docker create without launching Docker. */
    @SuppressWarnings("unchecked")
    private static void setActiveContainer(GroundingDinoWorkerSupervisor supervisor, String id) throws Exception {
        var field = GroundingDinoWorkerSupervisor.class.getDeclaredField("active");
        field.setAccessible(true);
        ((AtomicReference<String>) field.get(supervisor)).set(id);
    }
}
