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
                "--ipc=private", "--cgroupns=private", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges:true", "--interactive",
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
    void preflightRejectsChangedNamespacesExtraPrivilegesAndResourceLimits() throws Exception {
        var app = root.resolve("app");
        var model = root.resolve("model");
        var config = new GroundingDinoWorkerConfig("dino-dev", IMAGE, app, model, Files.getOwner(root));
        var supervisor = new GroundingDinoWorkerSupervisor("docker", 1000, 1000, config, INSTANCE,
                (command, input, timeout, stdout, stderr) -> { throw new AssertionError("No launch expected"); });
        var json = JsonMapper.builder().build();
        var host = new java.util.HashMap<String, Object>();
        host.putAll(Map.of("NetworkMode", "none", "IpcMode", "private", "CgroupnsMode", "private",
                "PidMode", "", "UTSMode", "", "UsernsMode", "", "ReadonlyRootfs", true,
                "Privileged", false, "Init", true));
        host.putAll(Map.of("Memory", 4L * 1024 * 1024 * 1024, "MemorySwap", 4L * 1024 * 1024 * 1024,
                "NanoCpus", 2_000_000_000L, "PidsLimit", 64, "CapDrop", List.of("ALL"),
                "SecurityOpt", List.of("no-new-privileges:true"),
                "Tmpfs", Map.of("/tmp", "rw,nosuid,nodev,noexec,size=128m,nr_inodes=4096"),
                "Ulimits", List.of(Map.of("Name", "nofile", "Soft", 128, "Hard", 128),
                        Map.of("Name", "core", "Soft", 0, "Hard", 0),
                        Map.of("Name", "fsize", "Soft", 134217728, "Hard", 134217728))));
        var cfg = Map.of("OpenStdin", true, "User", "1000:1000", "Entrypoint", List.of("/usr/local/bin/python3"),
                "Cmd", List.of("-I", "/app/" + GroundingDinoWorkerConfig.WORKER),
                "Labels", Map.of("com.ghatana.media.dino.broker-instance", INSTANCE,
                        "com.ghatana.media.dino.invocation", "invocation", "com.ghatana.media.dino.worker", "true"));
        var mounts = List.of(Map.of("Type", "bind", "Source", app.toString(), "Destination", "/app", "RW", false),
                Map.of("Type", "bind", "Source", model.toString(), "Destination", "/model", "RW", false));
        var item = Map.of("Image", IMAGE, "Config", cfg, "HostConfig", host, "Mounts", mounts);
        assertThat(supervisor.effectiveLimits(json.readTree(json.writeValueAsString(List.of(item))), "invocation")).isTrue();
        var changes = Map.<String, Object>ofEntries(Map.entry("IpcMode", "host"), Map.entry("CgroupnsMode", "host"),
                Map.entry("PidMode", "host"), Map.entry("UTSMode", "host"), Map.entry("UsernsMode", "host"),
                Map.entry("SecurityOpt", List.of("no-new-privileges:true", "seccomp=unconfined")),
                Map.entry("CapDrop", List.of("ALL", "NET_ADMIN")), Map.entry("DeviceRequests", List.of(Map.of("Count", -1))),
                Map.entry("Binds", List.of("/host:/app")), Map.entry("VolumesFrom", List.of("other")),
                Map.entry("ExtraHosts", List.of("other:127.0.0.1")), Map.entry("GroupAdd", List.of("0")),
                Map.entry("PidsLimit", -1));
        for (var change : changes.entrySet()) {
            var altered = new java.util.HashMap<>(host);
            altered.put(change.getKey(), change.getValue());
            var candidate = Map.of("Image", IMAGE, "Config", cfg, "HostConfig", altered, "Mounts", mounts);
            assertThat(supervisor.effectiveLimits(json.readTree(json.writeValueAsString(List.of(candidate))), "invocation"))
                    .as("changed %s", change.getKey()).isFalse();
        }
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
