package com.ghatana.audio.video.vision.local;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** DEV-only Florence sidecar lifecycle and process-resource observation; no quality/admission claim. */
class LocalVisionSidecarLifecycleIT {

    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration CLOSE_BOUND = Duration.ofSeconds(10);
    private static final Duration INFERENCE_TIMEOUT = Duration.ofMinutes(8);
    private static final long SAMPLE_INTERVAL_MILLIS = 50;

    @Test
    void florenceSidecarStartupWarmInferenceResourcesAndCloseAreObserved() throws Exception {
        assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")
                        && Files.isDirectory(Path.of("/proc")),
                () -> "SKIPPED: process-tree RSS/FD sampling requires Linux procfs");
        assumeTrue(Files.isReadable(Path.of("/proc/self/status"))
                        && Files.isReadable(Path.of("/proc/self/fd")),
                () -> "SKIPPED: procfs status or FD entries are not readable");

        Path home = Path.of(System.getProperty("user.home"));
        Path models = Path.of(System.getenv().getOrDefault("MEDIA_LOCAL_VISION_MODELS_ROOT",
                home.resolve(".local/share/ghatana-media/models").toString()));
        Path python = Path.of(System.getenv().getOrDefault("MEDIA_LOCAL_VISION_PYTHON",
                home.resolve(".local/share/ghatana-media/runtimes/vision-venv/bin/python").toString()));
        Path script = LocalVisionRealModelsIT.locateScript();
        Path florenceDir = models.resolve("florence-2-large");
        if (script == null) {
            assumeTrue(false, () -> "SKIPPED: tools/model-runtimes/vision/vision_sidecar.py is absent");
        }
        if (!Files.isExecutable(python)) {
            assumeTrue(false, () -> "SKIPPED: pinned vision Python runtime is absent: " + python);
        }
        if (!Files.isRegularFile(florenceDir.resolve("ghatana-model-manifest.json"))) {
            assumeTrue(false, () -> "SKIPPED: pinned Florence model manifest is absent: " + florenceDir);
        }

        LocalModelAdmission florence = LocalVisionTestFixtures.florence(florenceDir);
        var qualified = florence.evaluate();
        assertThat(qualified.qualified()).as(qualified.reasonCode()).isTrue();
        assertThat(qualified.manifest().license().spdx()).isEqualTo("MIT");

        long startupStarted = System.nanoTime();
        LocalVisionSidecarProcess sidecar = LocalVisionSidecarProcess.start(
                python, script, models, STARTUP_TIMEOUT);
        long startupMillis = elapsedMillis(startupStarted);
        ProcessTreeSampler sampler = new ProcessTreeSampler(sidecar.processHandleForTesting());
        LocalVisionEngine engine = new LocalVisionEngine(sidecar.client(INFERENCE_TIMEOUT), florence,
                new LocalModelAdmission(models.resolve("qwen2.5-vl-7b-instruct"),
                        LocalVisionEngine.QWEN_MODEL_ID, "MULTIMODAL_QA", "Apache-2.0"),
                LocalVisionRightsAuthority.unavailable());

        long warmupMillis = -1;
        long warmInferenceMillis = -1;
        long closeMillis = -1;
        boolean withinCloseBound = false;
        boolean allObservedPidsExited = false;
        try {
            sampler.start();
            warmupMillis = engine.warmUp(false).get(INFERENCE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(warmupMillis).as("Florence-only generated-image warm-up elapsed time").isNotNegative();

            byte[] generatedPng = LocalVisionTestFixtures.testImagePng();
            long inferenceStarted = System.nanoTime();
            Map<String, Object> result = engine.analyze(generatedPng, LocalVisionTestFixtures.sha256(generatedPng),
                    Set.of("caption"));
            warmInferenceMillis = elapsedMillis(inferenceStarted);
            assertThat(result).isNotNull();
        } finally {
            long closeStarted = System.nanoTime();
            sidecar.close();
            long deadline = closeStarted + CLOSE_BOUND.toNanos();
            while (sampler.anyCapturedProcessAlive() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            long closeElapsedNanos = System.nanoTime() - closeStarted;
            closeMillis = TimeUnit.NANOSECONDS.toMillis(closeElapsedNanos);
            withinCloseBound = closeElapsedNanos <= CLOSE_BOUND.toNanos();
            allObservedPidsExited = !sampler.anyCapturedProcessAlive();
            sampler.close();
        }

        assertThat(closeMillis).as("sidecar close plus observed process-tree exit").isLessThanOrEqualTo(CLOSE_BOUND.toMillis());
        assertThat(withinCloseBound).as("close plus process-tree exit stayed within the exact bound").isTrue();
        assertThat(allObservedPidsExited).as("every captured owned process PID exited within the close bound").isTrue();
        assertThat(sampler.failure()).as("/proc process resource sampling failure").isNull();
        assertThat(sampler.sampleCount()).as("resource samples").isPositive();
        assertThat(sampler.observedPids()).as("captured sidecar process tree").isNotEmpty();
        assertThat(sampler.peakTreeRssKiB()).as("sampled process-tree RSS").isPositive();
        assertThat(sampler.peakTreeFileDescriptors()).as("sampled process-tree file descriptors").isPositive();

        System.out.printf("FLORENCE_LIFECYCLE startup_ms=%d warmup_ms=%d warm_inference_ms=%d "
                        + "observed_pids=%s sampled_peak_tree_rss_kib=%d peak_tree_fds=%d samples=%d close_to_exit_ms=%d%n",
                startupMillis, warmupMillis, warmInferenceMillis, sampler.observedPids(),
                sampler.peakTreeRssKiB(), sampler.peakTreeFileDescriptors(), sampler.sampleCount(), closeMillis);
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private record ResourceUse(long rssKiB, long fileDescriptors) { }

    /** Samples only the owned sidecar process tree, retaining handles for post-close exit verification. */
    private static final class ProcessTreeSampler implements AutoCloseable {
        private final ProcessHandle root;
        private final Map<Long, ProcessHandle> observed = new LinkedHashMap<>();
        private final AtomicBoolean running = new AtomicBoolean();
        private Thread thread;
        private volatile Throwable failure;
        private long peakTreeRssKiB;
        private long peakTreeFileDescriptors;
        private int sampleCount;

        private ProcessTreeSampler(ProcessHandle root) {
            this.root = root;
        }

        private void start() {
            sample();
            running.set(true);
            thread = new Thread(() -> {
                while (running.get()) {
                    sample();
                    try {
                        Thread.sleep(SAMPLE_INTERVAL_MILLIS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }, "vision-sidecar-resource-sampler");
            thread.setDaemon(true);
            thread.start();
        }

        private synchronized void sample() {
            try {
                List<ProcessHandle> current = new ArrayList<>();
                current.add(root);
                try (Stream<ProcessHandle> descendants = root.descendants()) {
                    current.addAll(descendants.toList());
                }
                long rss = 0;
                long descriptors = 0;
                boolean measured = false;
                for (ProcessHandle process : current) {
                    observed.put(process.pid(), process);
                    if (!process.isAlive()) continue;
                    ResourceUse use = readUsage(process.pid());
                    if (use == null) continue;
                    rss += use.rssKiB();
                    descriptors += use.fileDescriptors();
                    measured = true;
                }
                if (measured) {
                    peakTreeRssKiB = Math.max(peakTreeRssKiB, rss);
                    peakTreeFileDescriptors = Math.max(peakTreeFileDescriptors, descriptors);
                    sampleCount++;
                }
            } catch (IOException | RuntimeException samplingFailure) {
                failure = samplingFailure;
                running.set(false);
            }
        }

        private static ResourceUse readUsage(long pid) throws IOException {
            Path processDir = Path.of("/proc", Long.toString(pid));
            if (!Files.isDirectory(processDir)) return null;
            long rssKiB = -1;
            try (BufferedReader status = Files.newBufferedReader(processDir.resolve("status"))) {
                for (String line; (line = status.readLine()) != null; ) {
                    if (line.startsWith("VmRSS:")) {
                        String[] fields = line.trim().split("\\s+");
                        rssKiB = Long.parseLong(fields[1]);
                        break;
                    }
                }
            } catch (java.nio.file.NoSuchFileException exitedDuringSample) {
                return null;
            }
            if (rssKiB < 0) return null;
            long descriptors;
            try (Stream<Path> fds = Files.list(processDir.resolve("fd"))) {
                descriptors = fds.count();
            } catch (java.nio.file.NoSuchFileException exitedDuringSample) {
                return null;
            }
            return new ResourceUse(rssKiB, descriptors);
        }

        private synchronized boolean anyCapturedProcessAlive() {
            return observed.values().stream().anyMatch(ProcessHandle::isAlive);
        }

        private synchronized List<Long> observedPids() {
            return observed.keySet().stream().sorted().toList();
        }

        private synchronized long peakTreeRssKiB() { return peakTreeRssKiB; }
        private synchronized long peakTreeFileDescriptors() { return peakTreeFileDescriptors; }
        private synchronized int sampleCount() { return sampleCount; }
        private Throwable failure() { return failure; }

        @Override
        public void close() throws InterruptedException {
            running.set(false);
            if (thread != null) {
                thread.interrupt();
                thread.join(2_000);
                if (thread.isAlive()) throw new IllegalStateException("resource sampler did not stop promptly");
            }
        }
    }
}
