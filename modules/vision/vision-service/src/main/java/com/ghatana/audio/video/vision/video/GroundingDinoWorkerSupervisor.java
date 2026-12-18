package com.ghatana.audio.video.vision.video;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

/** Fixed, isolated DEV candidate. This path never accepts caller-selected commands, paths or images. */
final class GroundingDinoWorkerSupervisor implements AutoCloseable {
    static final int MAX_IMAGE_BYTES = 4 * 1024 * 1024;
    static final int MAX_RESULT_BYTES = 16 * 1024;
    private static final long MEMORY = 4L * 1024 * 1024 * 1024;
    private static final String ENTRY = "/usr/local/bin/python3";
    private static final String SCRIPT = "/app/" + GroundingDinoWorkerConfig.WORKER;
    private static final String INSTANCE = "com.ghatana.media.dino.broker-instance";
    private static final String LABEL = "com.ghatana.media.dino.worker";
    private static final String OWNER = "com.ghatana.media.dino.invocation";
    private static final tools.jackson.databind.ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final String docker;
    private final long uid;
    private final long gid;
    private final GroundingDinoWorkerConfig config;
    private final WhisperOciWorkerSupervisor.CommandRunner runner;
    private final String instance;
    private final Semaphore slots = new Semaphore(1);
    private final AtomicReference<String> active = new AtomicReference<>();
    private volatile boolean closed;

    GroundingDinoWorkerSupervisor(String docker, long uid, long gid, GroundingDinoWorkerConfig config,
            String instance, WhisperOciWorkerSupervisor.CommandRunner runner) {
        if (docker == null || docker.isBlank() || docker.chars().anyMatch(Character::isWhitespace)
                || uid <= 0 || gid < 0 || instance == null || !instance.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid trusted DINO worker configuration");
        }
        this.docker = docker;
        this.uid = uid;
        this.gid = gid;
        this.config = java.util.Objects.requireNonNull(config);
        this.instance = instance;
        this.runner = java.util.Objects.requireNonNull(runner);
    }

    String profileId() { return config.profileId(); }
    String imageId() { return config.image(); }

    boolean start() {
        try {
            var listed = command(List.of(docker, "ps", "--all", "--quiet", "--filter", "label=" + LABEL + "=true",
                    "--filter", "label=" + INSTANCE + "=" + instance), null, Duration.ofSeconds(10), 65536);
            if (!ok(listed)) return false;
            String ids = text(listed).trim();
            if (!ids.isEmpty()) for (String id : ids.split("\\R")) {
                if (!id.matches("[a-f0-9]{64}") || !remove(id)) return false;
            }
            return ready();
        } catch (IOException | RuntimeException unavailable) { return false; }
    }

    boolean ready() {
        if (closed) return false;
        try {
            config.verify();
            var image = command(List.of(docker, "image", "inspect", "--format",
                    "{{.Id}}|{{.Os}}|{{.Architecture}}", config.image()), null, Duration.ofSeconds(10), 4096);
            return ok(image) && text(image).trim().equals(config.image() + "|linux|amd64");
        } catch (IOException | RuntimeException unavailable) { return false; }
    }

    JsonNode execute(String profile, String target, String sourceSha, byte[] image, long budgetMillis) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0, budgetMillis));
        if (!config.profileId().equals(profile) || !GroundingDinoWorkerConfig.CLASSES.contains(target)
                || image == null || image.length == 0 || image.length > MAX_IMAGE_BYTES
                || !sha(image).equals(sourceSha) || budgetMillis < 1 || budgetMillis > 300_000) {
            throw new IOException("DINO request not admitted");
        }
        if (closed || !slots.tryAcquire()) throw new IOException("DINO worker unavailable");
        // A preceding invocation may have closed admission between the first check and acquisition.
        if (closed) {
            slots.release();
            throw new IOException("DINO worker unavailable");
        }
        String invocation = UUID.randomUUID().toString();
        String name = "media-dino-" + invocation;
        String id = null;
        boolean attempted = false;
        active.set(name);
        try {
            if (!ready()) throw new IOException("DINO worker not ready");
            if (closed) throw new IOException("DINO worker closed");
            List<String> create = createCommand(name, invocation);
            attempted = true;
            var created = command(create, null, remaining(deadline, Duration.ofSeconds(15)), 8192);
            if (!ok(created) || !text(created).trim().matches("[a-f0-9]{64}")) {
                throw new IOException("DINO worker creation failed");
            }
            id = text(created).trim();
            active.set(id);
            var inspection = command(List.of(docker, "inspect", id), null, remaining(deadline, Duration.ofSeconds(10)), 65536);
            if (!ok(inspection) || !effectiveLimits(JSON.readTree(text(inspection)), invocation)) {
                throw new IOException("DINO sandbox preflight failed");
            }
            if (closed) throw new IOException("DINO worker closed");
            var request = JSON.createObjectNode();
            request.put("imageBase64", Base64.getEncoder().encodeToString(image));
            request.putArray("tasks").add("detect");
            request.putArray("targetClasses").add(target);
            request.put("maxNewTokens", 256);
            var result = command(List.of(docker, "start", "--attach", "--interactive", id),
                    JSON.writeValueAsBytes(request), remaining(deadline, Duration.ofMillis(budgetMillis)), MAX_RESULT_BYTES);
            if (!ok(result)) throw new IOException("DINO worker did not complete");
            JsonNode output = JSON.readTree(result.stdout());
            if (!"OK".equals(output.path("status").asString()) || !"DEV_ONLY_OCI_CPU".equals(output.path("scope").asString())
                    || !GroundingDinoWorkerConfig.MODEL_ID.equals(output.path("modelId").asString())
                    || !GroundingDinoWorkerConfig.REVISION.equals(output.path("revision").asString())
                    || !GroundingDinoWorkerConfig.FILE_SET_SHA.equals(output.path("fileSetSha256").asString())
                    || !GroundingDinoWorkerConfig.WORKER_SHA.equals(output.path("workerSha256").asString())
                    || !"2.15.0+cpu".equals(output.path("runtimeTorch").asString())
                    || !"0.29.2+cpu".equals(output.path("runtimeTorchvision").asString())) {
                throw new IOException("DINO worker identity mismatch");
            }
            return output;
        } finally {
            boolean cleaned;
            try {
                cleaned = finish(id, name, invocation, attempted);
            } finally {
                slots.release();
            }
            if (!cleaned) {
                throw new IOException("DINO worker cleanup remains unknown");
            }
        }
    }

    List<String> createCommand(String name, String invocation) {
        return List.of(docker, "create", "--name", name, "--interactive", "--pull=never", "--platform=linux/amd64",
                "--label", LABEL + "=true", "--label", INSTANCE + "=" + instance, "--label", OWNER + "=" + invocation,
                "--memory=" + MEMORY, "--memory-swap=" + MEMORY, "--cpus=2", "--pids-limit=64",
                "--ulimit=nofile=128:128", "--ulimit=core=0:0", "--ulimit=fsize=134217728:134217728",
                "--network=none", "--ipc=private", "--cgroupns=private", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges:true",
                "--init", "--stop-timeout=2", "--tmpfs", "/tmp:rw,nosuid,nodev,noexec,size=128m,nr_inodes=4096",
                "--user=" + uid + ":" + gid, "--workdir=/tmp", "--env=HOME=/tmp", "--env=HF_HUB_OFFLINE=1",
                "--env=TRANSFORMERS_OFFLINE=1", "--env=OMP_NUM_THREADS=2", "--env=MKL_NUM_THREADS=2",
                "--env=OPENBLAS_NUM_THREADS=1", "--mount", "type=bind,source=" + config.appRoot() + ",target=/app,readonly",
                "--mount", "type=bind,source=" + config.modelRoot() + ",target=/model,readonly",
                "--entrypoint=" + ENTRY, config.image(), "-I", SCRIPT);
    }

    boolean effectiveLimits(JsonNode response, String invocation) {
        if (!response.isArray() || response.size() != 1) return false;
        JsonNode item = response.get(0), host = item.path("HostConfig"), cfg = item.path("Config"), mounts = item.path("Mounts");
        if (!config.image().equals(item.path("Image").asString()) || !cfg.path("OpenStdin").asBoolean()
                || !(uid + ":" + gid).equals(cfg.path("User").asString())
                || !ENTRY.equals(cfg.path("Entrypoint").path(0).asString()) || cfg.path("Entrypoint").size() != 1
                || cfg.path("Cmd").size() != 2 || !"-I".equals(cfg.path("Cmd").path(0).asString())
                || !SCRIPT.equals(cfg.path("Cmd").path(1).asString())
                || !instance.equals(cfg.path("Labels").path(INSTANCE).asString())
                || !invocation.equals(cfg.path("Labels").path(OWNER).asString())
                || !"true".equals(cfg.path("Labels").path(LABEL).asString())
                || !"none".equals(host.path("NetworkMode").asString()) || !host.path("ReadonlyRootfs").asBoolean()
                || !"private".equals(host.path("IpcMode").asString())
                || !"private".equals(host.path("CgroupnsMode").asString())
                || !"".equals(host.path("PidMode").asString()) || !"".equals(host.path("UTSMode").asString())
                || !"".equals(host.path("UsernsMode").asString())
                || host.path("Privileged").asBoolean() || !host.path("Init").asBoolean()
                || host.path("Memory").asLong() != MEMORY || host.path("MemorySwap").asLong() != MEMORY
                || host.path("NanoCpus").asLong() != 2_000_000_000L || host.path("PidsLimit").asLong() != 64
                || !only(host.path("CapDrop"), "ALL") || !only(host.path("SecurityOpt"), "no-new-privileges:true")
                || host.path("CapAdd").size() != 0 || host.path("Devices").size() != 0
                || host.path("DeviceRequests").size() != 0 || host.path("Binds").size() != 0
                || host.path("VolumesFrom").size() != 0 || host.path("ExtraHosts").size() != 0
                || host.path("GroupAdd").size() != 0
                || !"rw,nosuid,nodev,noexec,size=128m,nr_inodes=4096".equals(host.path("Tmpfs").path("/tmp").asString())
                || !limitsMatch(host.path("Ulimits")) || !mounts.isArray() || mounts.size() != 2) return false;
        Map<String, String> expected = Map.of("/app", config.appRoot().toString(), "/model", config.modelRoot().toString());
        var seen = new java.util.HashSet<String>();
        for (JsonNode mount : mounts) {
            String dest = mount.path("Destination").asString();
            if (!seen.add(dest) || !"bind".equals(mount.path("Type").asString()) || mount.path("RW").asBoolean(true)
                    || !java.util.Objects.equals(expected.get(dest), mount.path("Source").asString())) return false;
        }
        return seen.equals(expected.keySet());
    }

    private static boolean limitsMatch(JsonNode limits) {
        var found = new java.util.HashMap<String, String>();
        for (JsonNode limit : limits) found.put(limit.path("Name").asString(),
                limit.path("Soft").asLong() + ":" + limit.path("Hard").asLong());
        return "128:128".equals(found.get("nofile")) && "0:0".equals(found.get("core"))
                && "134217728:134217728".equals(found.get("fsize"));
    }

    private static boolean only(JsonNode array, String value) {
        return array.isArray() && array.size() == 1 && value.equals(array.get(0).asString());
    }

    private boolean removeOwnedName(String name, String invocation) {
        try {
            var inspected = command(List.of(docker, "inspect", name), null, Duration.ofSeconds(5), 65536);
            if (!ok(inspected)) return false;
            JsonNode labels = JSON.readTree(text(inspected)).path(0).path("Config").path("Labels");
            if (instance.equals(labels.path(INSTANCE).asString()) && invocation.equals(labels.path(OWNER).asString())
                    && "true".equals(labels.path(LABEL).asString())) {
                String id = JSON.readTree(text(inspected)).path(0).path("Id").asString();
                return id.matches("[a-f0-9]{64}") && remove(id);
            }
        } catch (IOException | RuntimeException ignored) { }
        return false;
    }

    private boolean remove(String id) {
        try { return ok(command(List.of(docker, "rm", "--force", id), null, Duration.ofSeconds(15), 4096)); }
        catch (IOException | RuntimeException unavailable) { return false; }
    }

    /** Close and request completion may race to remove the same container. */
    synchronized boolean finish(String id, String name, String invocation, boolean attempted) {
        boolean cleaned = !attempted || active.get() == null
                || (id != null ? remove(id) : removeOwnedName(name, invocation));
        if (cleaned) active.set(null);
        else closed = true;
        return cleaned;
    }

    @Override public synchronized void close() {
        closed = true;
        String id = active.get();
        if (id != null && id.matches("[a-f0-9]{64}") && remove(id)) active.compareAndSet(id, null);
    }

    private WhisperOciWorkerSupervisor.CommandResult command(List<String> command, byte[] input, Duration timeout, int limit)
            throws IOException {
        return runner.run(command, input, timeout, limit, 8192);
    }
    private static boolean ok(WhisperOciWorkerSupervisor.CommandResult r) {
        return !r.timedOut() && r.exitCode() == 0 && !r.outputExceeded() && r.cleanupConfirmed();
    }
    private static Duration remaining(long deadline, Duration limit) throws IOException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new IOException("DINO worker deadline expired");
        Duration left = Duration.ofNanos(nanos);
        return left.compareTo(limit) < 0 ? left : limit;
    }
    private static String text(WhisperOciWorkerSupervisor.CommandResult r) { return new String(r.stdout(), StandardCharsets.UTF_8); }
    private static String sha(byte[] data) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
