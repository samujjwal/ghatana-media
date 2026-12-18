package com.ghatana.tts.local;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Runs Kokoro-82M (Apache-2.0, no voice cloning) through the repository's {@code kokoro_synth.py} sidecar as one
 * bounded process: argument array only (never a shell), cleared environment, offline hub access, no stdin, a
 * wall-clock deadline, cooperative cancellation and an output-size ceiling. Text is passed through a private
 * temporary file, never on the command line. Only voice packs listed in the verified manifest can be selected; no
 * voice embedding can be supplied by a caller.
 */
public final class LocalKokoroSynthesizer {
    public static final int MAX_TEXT_CHARS = 2_000;
    static final long MAX_WAV_BYTES = 8L * 1024 * 1024;
    private static final String SIDECAR_SHA_UNSET = "";

    public record Config(Path python, Path script, Path modelDir, Set<String> voices, String modelSha256,
                         Duration maxTimeout) {
        public Config {
            Objects.requireNonNull(python, "python");
            Objects.requireNonNull(script, "script");
            Objects.requireNonNull(modelDir, "modelDir");
            voices = Set.copyOf(voices);
            if (voices.isEmpty()) throw new IllegalArgumentException("no voices");
            if (!modelSha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("modelSha256");
        }
    }

    public record Synthesis(byte[] wav, int sampleRate, long samples, String voice, String modelSha256,
                            long elapsedMillis, KokoroPhonemeTiming timing) {
        public Synthesis(byte[] wav, int sampleRate, long samples, String voice, String modelSha256, long elapsedMillis) {
            this(wav, sampleRate, samples, voice, modelSha256, elapsedMillis, null);
        }
        @Override public byte[] wav() { return wav.clone(); }
        public long durationMillis() { return samples * 1000 / sampleRate; }
    }

    private final Config config;
    private final LocalKokoroWorker worker;

    public LocalKokoroSynthesizer(Config config) {
        this(config, null);
    }

    /** With a worker every synthesis goes through the persistent worker; there is no silent per-call fallback. */
    public LocalKokoroSynthesizer(Config config, LocalKokoroWorker worker) {
        this.config = Objects.requireNonNull(config, "config");
        this.worker = worker;
    }

    /** True when synthesis is served by the persistent worker rather than one process per call. */
    public boolean usesWorker() { return worker != null; }

    /** The persistent worker, or null in per-call mode. */
    public LocalKokoroWorker worker() { return worker; }

    /** In worker mode: the worker and its pinned script are still unchanged. Always true in per-call mode. */
    public boolean workerCurrent() { return worker == null || worker.ready(); }

    /**
     * Builds a synthesizer only when the interpreter and sidecar exist and, if the manifest pins a sidecar digest,
     * the script on disk matches it. Returns null when the runtime is unusable.
     */
    public static LocalKokoroSynthesizer forVerified(LocalModelManifest manifest, Path modelDir, Path python,
                                                     Path script, Duration maxTimeout) {
        return forVerified(manifest, modelDir, python, script, maxTimeout, null);
    }

    /** As above, optionally serving through {@code worker} (built by {@link LocalKokoroWorker#forVerified}). */
    public static LocalKokoroSynthesizer forVerified(LocalModelManifest manifest, Path modelDir, Path python,
                                                     Path script, Duration maxTimeout, LocalKokoroWorker worker) {
        if (python == null || script == null || !python.isAbsolute() || !script.isAbsolute()
                || !Files.isExecutable(python) || !Files.isRegularFile(script, LinkOption.NOFOLLOW_LINKS)) return null;
        LocalModelManifest.RuntimeBinding binding = manifest.runtime();
        if (binding == null || !"kokoro".equals(binding.name())) return null;
        try {
            if (!binding.executableSha256().isEmpty()
                    && !binding.executableSha256().equals(LocalModelManifest.sha256(script))) return null;
        } catch (IOException unreadable) {
            return null;
        }
        Set<String> voices = new TreeSet<>();
        for (LocalModelManifest.FileEntry entry : manifest.files()) {
            if (entry.role() == LocalModelManifest.FileRole.VOICE && entry.path().startsWith("voices/")
                    && entry.path().endsWith(".pt")) {
                String voice = entry.path().substring("voices/".length(), entry.path().length() - 3);
                // The one-shot sidecar serves English. The verified worker additionally serves Spanish.
                if (voice.matches("[a-z]{2}_[a-z]{2,16}")
                        && (voice.charAt(0) == 'a' || voice.charAt(0) == 'b'
                            || worker != null && voice.charAt(0) == 'e')) voices.add(voice);
            }
        }
        if (voices.isEmpty()) return null;
        return new LocalKokoroSynthesizer(new Config(python.toAbsolutePath().normalize(),
                script.toAbsolutePath().normalize(), modelDir.toAbsolutePath().normalize(), voices,
                manifest.first(LocalModelManifest.FileRole.WEIGHTS).sha256(), maxTimeout), worker);
    }

    public Set<String> voices() { return config.voices(); }

    /** Restrict the host profile to an explicitly selected subset of verified stock packs. */
    LocalKokoroSynthesizer restrictedTo(Set<String> selected) {
        if (selected == null || selected.isEmpty() || !config.voices().containsAll(selected)) return null;
        return new LocalKokoroSynthesizer(new Config(config.python(), config.script(), config.modelDir(), selected,
                config.modelSha256(), config.maxTimeout()), worker);
    }

    public Synthesis synthesize(String text, String voice, double speed, Duration budget,
                                BoundedProcessRunner.CancellationToken cancellation) throws LocalTtsException {
        return synthesize(text, voice, speed, budget, cancellation, false);
    }

    /** Requests model-predicted token timing when the persistent worker supports an exact mapping. */
    public Synthesis synthesizeWithTiming(String text, String voice, double speed, Duration budget,
                                          BoundedProcessRunner.CancellationToken cancellation) throws LocalTtsException {
        return synthesize(text, voice, speed, budget, cancellation, true);
    }

    private Synthesis synthesize(String text, String voice, double speed, Duration budget,
                                 BoundedProcessRunner.CancellationToken cancellation, boolean includeTiming) throws LocalTtsException {
        if (text == null || text.isBlank() || text.length() > MAX_TEXT_CHARS) {
            throw new LocalTtsException(LocalTtsException.Code.INVALID_INPUT,
                    "text must be 1-" + MAX_TEXT_CHARS + " characters");
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 0 || (c < 0x20 && c != '\n' && c != '\t' && c != '\r')) {
                throw new LocalTtsException(LocalTtsException.Code.INVALID_INPUT, "text contains a control character");
            }
        }
        if (voice == null || !config.voices().contains(voice)) {
            throw new LocalTtsException(LocalTtsException.Code.VOICE_NOT_ADMITTED,
                    "voice is not part of the verified model installation");
        }
        if (!Double.isFinite(speed) || speed < 0.5 || speed > 2.0) {
            throw new LocalTtsException(LocalTtsException.Code.INVALID_INPUT, "speed must be within [0.5, 2.0]");
        }
        if (budget.isNegative() || budget.isZero()) {
            throw new LocalTtsException(LocalTtsException.Code.TIMEOUT, "no time budget remains");
        }
        Duration timeout = budget.compareTo(config.maxTimeout()) < 0 ? budget : config.maxTimeout();
        if (worker != null) {
            long workerStarted = System.nanoTime();
            LocalKokoroWorker.Result served = worker.synthesize(text, voice, speed, timeout, cancellation, includeTiming);
            return new Synthesis(served.wav(), 24_000, served.samples(), voice, config.modelSha256(),
                    Duration.ofNanos(System.nanoTime() - workerStarted).toMillis(), served.timing());
        }
        if (voice.charAt(0) != 'a' && voice.charAt(0) != 'b') {
            // The pinned one-shot script only serves the English language codes; other languages need the worker.
            throw new LocalTtsException(LocalTtsException.Code.WORKER_UNAVAILABLE,
                    "voices of this language are served only by the persistent Kokoro worker");
        }
        Path work = null;
        long started = System.nanoTime();
        try {
            work = Files.createTempDirectory("media-kokoro-");
            Path textFile = work.resolve("in.txt");
            Path out = work.resolve("out.wav");
            Files.writeString(textFile, text, StandardCharsets.UTF_8);
            List<String> command = List.of(config.python().toString(), "-I", config.script().toString(),
                    "--model-dir", config.modelDir().toString(), "--voice", voice,
                    "--speed", Double.toString(speed), "--lang", voice.substring(0, 1),
                    "--text-file", textFile.toString(), "--out", out.toString());
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(command, work,
                    Map.of("PATH", "/usr/bin:/bin", "HOME", work.toString(), "LC_ALL", "C.UTF-8",
                            "HF_HUB_OFFLINE", "1", "TRANSFORMERS_OFFLINE", "1", "XDG_CACHE_HOME", work.toString(),
                            "TORCH_HOME", work.toString(), "PYTHONDONTWRITEBYTECODE", "1",
                            "CUDA_VISIBLE_DEVICES", "", "OMP_NUM_THREADS", "4"),
                    timeout, 16 * 1024, 64 * 1024, cancellation, out, MAX_WAV_BYTES);
            switch (result.end()) {
                case TIMED_OUT -> throw new LocalTtsException(LocalTtsException.Code.TIMEOUT,
                        "Kokoro synthesis exceeded its time budget");
                case CANCELLED -> throw new LocalTtsException(LocalTtsException.Code.CANCELLED,
                        "Kokoro synthesis was cancelled");
                case STDOUT_OVERFLOW, WATCHED_FILE_TOO_LARGE -> throw new LocalTtsException(
                        LocalTtsException.Code.OUTPUT_TOO_LARGE, "Kokoro output exceeded its ceiling");
                case EXITED -> { }
            }
            if (result.exitCode() != 0) {
                throw new LocalTtsException(LocalTtsException.Code.PROCESS_FAILED,
                        "Kokoro sidecar exited with code " + result.exitCode());
            }
            if (!Files.isRegularFile(out, LinkOption.NOFOLLOW_LINKS) || Files.size(out) > MAX_WAV_BYTES) {
                throw new LocalTtsException(LocalTtsException.Code.OUTPUT_INVALID, "no bounded WAV output");
            }
            byte[] wav = Files.readAllBytes(out);
            long[] shape = validate(wav);
            return new Synthesis(wav, (int) shape[0], shape[1], voice, config.modelSha256(),
                    Duration.ofNanos(System.nanoTime() - started).toMillis());
        } catch (IOException failure) {
            throw new LocalTtsException(LocalTtsException.Code.RUNTIME_UNAVAILABLE,
                    "Kokoro sidecar could not be started or staged");
        } finally {
            if (work != null) deleteTree(work);
        }
    }

    /** Decode the entire bounded WAV before admitting duration. A flat signal cannot be speech. */
    static long[] validate(byte[] wav) throws LocalTtsException {
        if (wav == null || wav.length > MAX_WAV_BYTES) {
            throw new LocalTtsException(LocalTtsException.Code.OUTPUT_INVALID, "invalid synthesized audio size");
        }
        try (AudioInputStream stream = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
            AudioFormat format = stream.getFormat();
            long frames = stream.getFrameLength();
            if (!AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding()) || format.getChannels() != 1
                    || format.getSampleSizeInBits() != 16 || format.isBigEndian()
                    || format.getSampleRate() != 24_000 || format.getFrameSize() != Short.BYTES
                    || frames < 1 || frames > wav.length / Short.BYTES
                    || !javax.sound.sampled.AudioFileFormat.Type.WAVE.equals(
                            AudioSystem.getAudioFileFormat(new ByteArrayInputStream(wav)).getType())) {
                throw new LocalTtsException(LocalTtsException.Code.OUTPUT_INVALID,
                        "synthesized audio is not mono 24 kHz PCM16");
            }
            byte[] buffer = new byte[8192];
            long decoded = 0;
            int first = -1;
            boolean varied = false;
            for (int count; (count = stream.read(buffer)) != -1;) {
                if (count == 0 || count % Short.BYTES != 0) {
                    throw new LocalTtsException(LocalTtsException.Code.OUTPUT_INVALID, "invalid PCM frame boundary");
                }
                for (int i = 0; !varied && i < count; i += Short.BYTES) {
                    int sample = Byte.toUnsignedInt(buffer[i]) | (Byte.toUnsignedInt(buffer[i + 1]) << 8);
                    if (first < 0) first = sample;
                    varied = sample != first;
                }
                decoded += count / Short.BYTES;
            }
            if (decoded != frames || !varied) {
                throw new LocalTtsException(LocalTtsException.Code.OUTPUT_INVALID,
                        "synthesized audio is truncated or contains only a constant signal");
            }
            return new long[]{24_000, decoded};
        } catch (LocalTtsException typed) {
            throw typed;
        } catch (Exception invalid) {
            throw new LocalTtsException(LocalTtsException.Code.OUTPUT_INVALID, "synthesized audio is not a valid WAV");
        }
    }

    private static void deleteTree(Path root) {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) Files.deleteIfExists(child);
            Files.deleteIfExists(root);
        } catch (IOException ignored) {
            // temporary staging only
        }
    }
}
