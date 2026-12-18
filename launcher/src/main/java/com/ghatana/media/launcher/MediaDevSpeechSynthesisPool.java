package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken;
import com.ghatana.tts.local.LocalKokoroSynthesizer;
import com.ghatana.tts.local.LocalKokoroTtsProvider;
import com.ghatana.tts.local.LocalKokoroWorker;
import com.ghatana.tts.local.LocalTtsException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;

/** Optional DEV_ONLY pool of separately verified CPU workers for fresh streaming synthesis. */
final class MediaDevSpeechSynthesisPool implements AutoCloseable {
    static final String WORKERS_ENV = "MEDIA_DEV_KOKORO_STREAM_WORKERS";
    private final ArrayBlockingQueue<LocalKokoroSynthesizer> available;
    private final int capacity;
    private final LocalKokoroWorker ownedWorker;
    private volatile boolean closed;

    MediaDevSpeechSynthesisPool(List<LocalKokoroSynthesizer> slots, LocalKokoroWorker ownedWorker) {
        if (slots.size() != 2 || slots.get(0) == slots.get(1)) {
            throw new IllegalArgumentException("two independent Kokoro synthesis slots are required");
        }
        available = new ArrayBlockingQueue<>(slots.size(), true, slots);
        capacity = slots.size();
        this.ownedWorker = ownedWorker;
    }

    int capacity() { return capacity; }

    /** The default remains the existing single verified worker. No pool is created without explicit opt-in. */
    static MediaDevSpeechSynthesisPool fromEnvironment(LocalKokoroTtsProvider provider, Map<String, String> env) {
        String configured = env.get(WORKERS_ENV);
        if (configured == null || configured.isBlank() || "1".equals(configured)) return null;
        if (!"2".equals(configured)) throw new IllegalArgumentException(WORKERS_ENV + " must be 1 or 2");
        if (!"true".equalsIgnoreCase(env.get(LocalKokoroTtsProvider.ENV_WORKER))
                || !"cpu".equals(env.get(LocalKokoroTtsProvider.ENV_DEVICE))
                || provider == null || !provider.ready() || provider.synthesizer().worker() == null) {
            throw new IllegalStateException("DEV stream workers require a verified persistent CPU Kokoro provider");
        }
        Path python = Path.of(Objects.requireNonNull(env.get(LocalKokoroTtsProvider.ENV_PYTHON)));
        Path script = Path.of(Objects.requireNonNull(env.get(LocalKokoroTtsProvider.ENV_SCRIPT)));
        String workerOverride = env.get(LocalKokoroTtsProvider.ENV_WORKER_SCRIPT);
        Path workerScript = workerOverride == null || workerOverride.isBlank()
                ? script.resolveSibling("kokoro_worker.py") : Path.of(workerOverride);
        var install = provider.install();
        Path manifest = install.modelDir().resolve("manifest.json");
        var config = LocalKokoroWorker.Config.of(python, workerScript, install.modelDir(), manifest).withDevice("cpu");
        int cpuThreads = provider.synthesizer().worker().cpuThreads();
        LocalKokoroWorker extra = LocalKokoroWorker.forVerified(
                install.manifest(), manifest, config, install::stillCurrent, cpuThreads);
        if (extra == null) throw new IllegalStateException("the second DEV Kokoro worker is not manifest verified");
        var second = LocalKokoroSynthesizer.forVerified(install.manifest(), install.modelDir(), python, script,
                Duration.ofMinutes(3), extra);
        if (second == null) {
            extra.close();
            throw new IllegalStateException("the second DEV Kokoro synthesizer is not manifest verified");
        }
        return new MediaDevSpeechSynthesisPool(List.of(provider.synthesizer(), second), extra);
    }

    LocalKokoroSynthesizer.Synthesis synthesize(String text, String voice, double speed, Duration budget,
            CancellationToken cancellation) throws LocalTtsException {
        if (closed || cancellation.isCancelled()) {
            throw new LocalTtsException(LocalTtsException.Code.CANCELLED, "DEV Kokoro stream was cancelled");
        }
        // The stream admission owns at most the configured number of preparations.
        LocalKokoroSynthesizer slot = available.poll();
        if (slot == null) throw new LocalTtsException(LocalTtsException.Code.WORKER_BUSY, "DEV Kokoro stream slots are busy");
        try {
            if (closed || cancellation.isCancelled()) {
                throw new LocalTtsException(LocalTtsException.Code.CANCELLED, "DEV Kokoro stream was cancelled");
            }
            return slot.synthesize(text, voice, speed, budget, cancellation);
        } finally {
            if (!closed) available.offer(slot);
        }
    }

    @Override public void close() {
        closed = true;
        available.clear();
        if (ownedWorker != null) ownedWorker.close();
    }
}
