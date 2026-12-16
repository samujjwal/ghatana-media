package com.ghatana.media.launcher;

import com.ghatana.media.launcher.MediaDevProviderCatalog.State;
import com.ghatana.tts.local.LocalKokoroSynthesizer;
import com.ghatana.tts.local.LocalKokoroTtsProvider;
import com.ghatana.tts.local.LocalTtsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Opt-in Linux J-27 provider boundary. Exercises a private worker and the launcher's actual catalog probe.
 * This does not start a launcher, authorize jobs, register artifacts or establish durable request finality.
 */
@EnabledIfEnvironmentVariable(named = "MEDIA_J27_KOKORO_ROOT", matches = "/.+")
class MediaDevKokoroOutageLiveTest {
    @Test
    @Timeout(600)
    void installedStockVoiceRecoversFromHungAndTerminatedPrivateWorker(@TempDir Path directory) throws Exception {
        Path root = Path.of(System.getenv("MEDIA_J27_KOKORO_ROOT"));
        Path repo = Path.of("").toAbsolutePath();
        while (repo != null && !Files.isRegularFile(repo.resolve("tools/model-runtimes/kokoro_worker.py"))) {
            repo = repo.getParent();
        }
        assertThat(repo).isNotNull();
        Path scripts = repo.resolve("tools/model-runtimes");
        // The worker pool includes the script path in its key. Never signal a shared worker.
        Path script = Files.copy(scripts.resolve("kokoro_worker.py"), directory.resolve("kokoro_worker.py"));
        var provider = LocalKokoroTtsProvider.fromEnvironment(Map.of(
                "MEDIA_LOCAL_MODEL_ROOT", root.toString(),
                "MEDIA_KOKORO_PYTHON", root.resolve("runtimes/kokoro-venv/bin/python").toString(),
                "MEDIA_KOKORO_SCRIPT", scripts.resolve("kokoro_synth.py").toString(),
                "MEDIA_KOKORO_WORKER", "true", "MEDIA_KOKORO_WORKER_SCRIPT", script.toString(),
                "MEDIA_KOKORO_DEVICE", "cpu"));
        assertThat(provider.ready()).as("manifest-verified Kokoro worker installation").isTrue();
        var probe = new MediaDevProviderCatalog.KokoroProbe(provider);
        var synth = provider.synthesizer();
        assertThat(synth.usesWorker()).isTrue();
        try (var worker = synth.worker()) {
            assertThat(probe.observe().state()).isEqualTo(State.UNAVAILABLE);
            var baseline = speak(synth);
            var ready = probe.observe();
            assertThat(ready.state()).isEqualTo(State.READY);
            assertThat(ready.voices()).contains(baseline.voice());
            assertThat(worker.startCount()).isOne();
            var hung = ownChild(script);
            var stop = new ProcessBuilder("/bin/kill", "-STOP", Long.toString(hung.pid())).start();
            assertThat(stop.waitFor(5, TimeUnit.SECONDS)).isTrue();
            assertThat(stop.exitValue()).isZero();
            var degraded = probe.observe();
            assertThat(degraded.state()).isEqualTo(State.DEGRADED);
            assertThat(degraded.reason()).isEqualTo("WORKER_HEALTH_UNREACHABLE");
            assertThat(degraded.voices()).isEmpty();
            assertThatThrownBy(() -> synth.synthesize("Check the local voice.", baseline.voice(), 1.0,
                    Duration.ofSeconds(1), () -> false)).isInstanceOfSatisfying(LocalTtsException.class,
                    failure -> assertThat(failure.code()).isEqualTo(LocalTtsException.Code.TIMEOUT));
            assertThat(hung.isAlive()).isFalse();
            assertThat(worker.startCount()).as("no fallback or hidden restart after timeout").isOne();
            assertThat(probe.observe().state()).isEqualTo(State.UNAVAILABLE);
            assertSameProfile(baseline, speak(synth));
            assertThat(worker.startCount()).isEqualTo(2);
            assertThat(probe.observe().state()).isEqualTo(State.READY);

            var terminated = ownChild(script);
            assertThat(terminated.destroyForcibly()).isTrue();
            terminated.onExit().get(10, TimeUnit.SECONDS);
            var down = probe.observe();
            assertThat(down.state()).isEqualTo(State.UNAVAILABLE);
            assertThat(down.reason()).isEqualTo("WORKER_NOT_RUNNING");
            assertThat(down.voices()).isEmpty();
            assertSameProfile(baseline, speak(synth));
            assertThat(worker.startCount()).isEqualTo(3);
            var restored = probe.observe();
            assertThat(restored.state()).isEqualTo(State.READY);
            assertThat(restored.digests()).isEqualTo(ready.digests());
            assertThat(restored.voices()).isEqualTo(ready.voices());
        }
    }

    private static LocalKokoroSynthesizer.Synthesis speak(LocalKokoroSynthesizer synth) throws Exception {
        var result = synth.synthesize("Check the local voice.", LocalKokoroTtsProvider.DEFAULT_VOICE, 1.0,
                Duration.ofSeconds(120), () -> false);
        assertThat(result.samples()).isPositive();
        assertThat(result.sampleRate()).isEqualTo(24_000);
        assertThat(result.wav().length).isGreaterThan(44);
        return result;
    }

    private static void assertSameProfile(LocalKokoroSynthesizer.Synthesis expected,
                                          LocalKokoroSynthesizer.Synthesis actual) {
        assertThat(actual.voice()).isEqualTo(expected.voice());
        assertThat(actual.modelSha256()).isEqualTo(expected.modelSha256());
    }

    private static ProcessHandle ownChild(Path script) {
        try (var children = ProcessHandle.current().children()) {
            var workers = children.filter(p -> p.info().arguments()
                    .map(args -> Arrays.asList(args).contains(script.toString())).orElse(false)).toList();
            assertThat(workers).as("one matching child of this JVM").hasSize(1);
            return workers.getFirst();
        }
    }
}
