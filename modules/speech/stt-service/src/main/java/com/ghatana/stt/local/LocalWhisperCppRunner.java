package com.ghatana.stt.local;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runs the locally built whisper.cpp {@code whisper-cli} (MIT) against a verified ggml weight file as one bounded
 * process: argument array only (never a shell), cleared environment, no stdin, wall-clock deadline, cooperative
 * cancellation, bounded stdout and a watched output-size ceiling. Audio is staged into a private temporary
 * directory that is always removed. Tool diagnostics are never surfaced.
 */
public final class LocalWhisperCppRunner {
    static final int MAX_INPUT_BYTES = 4 * 1024 * 1024;
    static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    public record Config(Path executable, Path modelFile, String modelSha256, int threads, Duration maxTimeout) {
        public Config {
            Objects.requireNonNull(executable, "executable");
            Objects.requireNonNull(modelFile, "modelFile");
            if (!modelSha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("modelSha256");
            if (threads < 1 || threads > 64) throw new IllegalArgumentException("threads must be 1-64");
            if (maxTimeout.isNegative() || maxTimeout.isZero()) throw new IllegalArgumentException("maxTimeout");
        }
    }

    public record Segment(long startMillis, long endMillis, String text) { }

    public record Transcription(String text, List<Segment> segments, String language, String modelSha256,
                                long elapsedMillis) { }

    /** A transcript and, when the same decoder output supports it, estimated word boundaries. */
    public record TimedTranscription(Transcription transcription, java.util.Optional<WhisperWordAlignment.Result> alignment) { }

    private final Config config;
    private final String executableSha256;
    private final Map<String, String> librarySha256;
    private final boolean requireReadOnly;
    private final boolean usePinnedLoader;

    public LocalWhisperCppRunner(Config config) {
        this(config, digestExecutable(Objects.requireNonNull(config, "config").executable()), Map.of(), false, false);
    }

    private LocalWhisperCppRunner(Config config, String executableSha256, Map<String, String> librarySha256,
                                  boolean requireReadOnly, boolean usePinnedLoader) {
        this.config = Objects.requireNonNull(config, "config");
        if (executableSha256 == null || !executableSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("executable must have an exact SHA-256 pin");
        }
        this.executableSha256 = executableSha256;
        this.librarySha256 = Map.copyOf(librarySha256);
        this.requireReadOnly = requireReadOnly;
        this.usePinnedLoader = usePinnedLoader;
    }

    /**
     * Builds a runner only when the executable exists, is executable, and matches the manifest's pinned
     * executable digest. Returns null when the runtime is not usable.
     */
    public static LocalWhisperCppRunner forVerified(LocalModelManifest manifest, Path modelFile, Path executable,
                                                    int threads, Duration maxTimeout) {
        return forVerified(manifest, modelFile, executable, threads, maxTimeout, false);
    }

    public static LocalWhisperCppRunner forVerified(LocalModelManifest manifest, Path modelFile, Path executable,
                                                    int threads, Duration maxTimeout, boolean requireReadOnly) {
        if (executable == null || !executable.isAbsolute()
                || !Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(executable)) {
            return null;
        }
        LocalModelManifest.RuntimeBinding binding = manifest.runtime();
        if (binding == null || !"whisper.cpp".equals(binding.name())) return null;
        try {
            if (binding.executableSha256() == null
                    || !binding.executableSha256().matches("[0-9a-f]{64}")
                    || !binding.executableSha256().equals(LocalModelManifest.sha256(executable))) {
                return null;
            }
        } catch (IOException unreadable) {
            return null;
        }
        var runner = new LocalWhisperCppRunner(new Config(executable.toAbsolutePath().normalize(), modelFile,
                manifest.first(LocalModelManifest.FileRole.WEIGHTS).sha256(), threads, maxTimeout),
                binding.executableSha256(), binding.librarySha256(), requireReadOnly,
                LocalModelManifest.DEV_TINY_MODEL_KEY.equals(manifest.modelKey())
                        || LocalModelManifest.DEV_SMALL_MODEL_KEY.equals(manifest.modelKey()));
        return runner.executableMatchesPin() ? runner : null;
    }

    /** Revalidate the local binary against the captured owner pin before advertising or dispatching inference. */
    public boolean executableMatchesPin() {
        Path executable = config.executable();
        if (!executable.isAbsolute() || !Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS)
                || !Files.isExecutable(executable)) return false;
        try {
            if (!executableSha256.equals(LocalModelManifest.sha256(executable))) return false;
            if (usePinnedLoader && (!LocalModelManifest.DEV_TINY_RUNTIME_LIBRARIES.equals(librarySha256)
                    || !Files.isExecutable(executable.getParent().resolve("ld-linux-x86-64.so.2")))) return false;
            if (requireReadOnly && (!Files.getFileStore(executable).isReadOnly()
                    || !Files.getFileStore(config.modelFile()).isReadOnly())) return false;
            if (!librarySha256.isEmpty()) {
                var expected = new java.util.HashSet<>(librarySha256.keySet());
                expected.add(executable.getFileName().toString());
                try (var entries = Files.list(executable.getParent())) {
                    if (!entries.map(path -> path.getFileName().toString())
                            .collect(java.util.stream.Collectors.toSet()).equals(expected)) return false;
                }
            }
            for (var pin : librarySha256.entrySet()) {
                Path library = executable.getParent().resolve(pin.getKey());
                if (!Files.isRegularFile(library, LinkOption.NOFOLLOW_LINKS)
                        || requireReadOnly && !Files.getFileStore(library).isReadOnly()
                        || !pin.getValue().equals(LocalModelManifest.sha256(library))) return false;
            }
            return true;
        } catch (IOException unreadable) {
            return false;
        }
    }

    private List<String> commandPrefix() {
        List<String> command = new ArrayList<>();
        if (usePinnedLoader) {
            Path runtime = config.executable().getParent();
            // The DEV image uses musl; invoke the pinned glibc loader for this child only.
            command.add(runtime.resolve("ld-linux-x86-64.so.2").toString());
            command.add("--library-path");
            command.add(runtime.toString());
        }
        command.add(config.executable().toString());
        return command;
    }

    private Map<String, String> processEnvironment() {
        return Map.of("PATH", "/usr/bin:/bin", "LC_ALL", "C.UTF-8",
                "LD_LIBRARY_PATH", config.executable().getParent().toString());
    }

    /** Executes the same pinned runtime as inference, without loading a model. */
    public BoundedProcessRunner.Result probe(Duration budget) throws IOException {
        if (!executableMatchesPin()) throw new IOException("whisper.cpp runtime does not match its pin");
        List<String> command = commandPrefix();
        command.add("-h");
        var result = BoundedProcessRunner.run(command, config.executable().getParent(), processEnvironment(), budget,
                64 * 1024, 4096, BoundedProcessRunner.CancellationToken.NEVER, null, 0);
        if (!executableMatchesPin()) throw new IOException("whisper.cpp runtime changed during probe");
        return result;
    }

    public Transcription transcribe(byte[] wav, String language, Duration budget,
                                    BoundedProcessRunner.CancellationToken cancellation) throws LocalSpeechException {
        RunOutput result = runJson(wav, language, budget, cancellation, false);
        return parse(result.json(), language, result.elapsedMillis());
    }

    /** Use one word-split decoder invocation for both text and timing estimates. */
    public TimedTranscription transcribeTimed(byte[] wav, String language, Duration budget,
            BoundedProcessRunner.CancellationToken cancellation) throws LocalSpeechException {
        if (wav == null || wav.length < 44 || wav.length > MAX_INPUT_BYTES || !isRiffWave(wav)) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "input must be a bounded RIFF/WAVE file");
        }
        var pcm = PcmWav.decode(wav);
        if (pcm.sampleRate() != 16_000) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "timed transcription requires 16 kHz PCM");
        }
        RunOutput result = runJson(wav, language, budget, cancellation, true);
        Transcription transcription = parse(result.json(), language, result.elapsedMillis());
        var alignment = WhisperWordAlignment.parseWordSegments(result.json(), transcription.text(), pcm.samples().length,
                wav, config.modelSha256(), executableSha256);
        return new TimedTranscription(transcription, alignment);
    }

    /** Preserve ordinary transcript segments while reading word estimates from the same decoder pass. */
    public TimedTranscription transcribeWithTokenTiming(byte[] wav, String language, Duration budget,
            BoundedProcessRunner.CancellationToken cancellation) throws LocalSpeechException {
        if (wav == null || wav.length < 44 || wav.length > MAX_INPUT_BYTES || !isRiffWave(wav)) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "input must be a bounded RIFF/WAVE file");
        }
        var pcm = PcmWav.decode(wav);
        if (pcm.sampleRate() != 16_000) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "timed transcription requires 16 kHz PCM");
        }
        long started = System.nanoTime();
        RunOutput result;
        try {
            result = runJson(wav, language, budget, cancellation, true, false);
        } catch (LocalSpeechException failure) {
            if (failure.code() != LocalSpeechException.Code.OUTPUT_TOO_LARGE) throw failure;
            // Word metadata is optional. Retry ordinary output within the original total budget.
            Duration limit = budget.compareTo(config.maxTimeout()) < 0 ? budget : config.maxTimeout();
            Duration remaining = limit.minusNanos(Math.max(0, System.nanoTime() - started));
            if (remaining.isNegative() || remaining.isZero()) {
                throw new LocalSpeechException(LocalSpeechException.Code.TIMEOUT, "no time budget remains");
            }
            return new TimedTranscription(transcribe(wav, language, remaining, cancellation), java.util.Optional.empty());
        }
        Transcription transcription = parse(result.json(), language, result.elapsedMillis());
        return new TimedTranscription(transcription, WhisperWordAlignment.parse(result.json(), transcription.text(),
                pcm.samples().length, wav, config.modelSha256(), executableSha256));
    }

    /** Exact-word matching against Whisper's word-split segment estimates. Mismatches produce no alignment. */
    public java.util.Optional<WhisperWordAlignment.Result> alignWords(byte[] wav, String language, String expectedText,
            Duration budget, BoundedProcessRunner.CancellationToken cancellation) throws LocalSpeechException {
        if (wav == null || wav.length < 44 || wav.length > MAX_INPUT_BYTES
                || !("en".equals(language) || "es".equals(language))
                || expectedText == null || expectedText.isBlank() || expectedText.length() > 128 * 1024) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "invalid alignment transcript");
        }
        PcmWav.Pcm pcm = PcmWav.decode(wav);
        if (pcm.sampleRate() != 16_000) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "alignment requires 16 kHz PCM");
        }
        RunOutput result = runJson(wav, language, budget, cancellation, true);
        return WhisperWordAlignment.parseWordSegments(result.json(), expectedText, pcm.samples().length, wav,
                config.modelSha256(), executableSha256);
    }

    private record RunOutput(byte[] json, long elapsedMillis) { }

    private RunOutput runJson(byte[] wav, String language, Duration budget,
                              BoundedProcessRunner.CancellationToken cancellation, boolean full) throws LocalSpeechException {
        return runJson(wav, language, budget, cancellation, full, full);
    }

    private RunOutput runJson(byte[] wav, String language, Duration budget,
            BoundedProcessRunner.CancellationToken cancellation, boolean full, boolean splitWords) throws LocalSpeechException {
        Objects.requireNonNull(wav, "wav");
        if (wav.length < 44 || wav.length > MAX_INPUT_BYTES || !isRiffWave(wav)) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT,
                    "input must be a RIFF/WAVE file of at most " + MAX_INPUT_BYTES + " bytes");
        }
        if (language == null || !language.matches("[a-z]{2,3}")) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT,
                    "language must be an explicit 2-3 letter tag; auto-detection is not admitted");
        }
        if (budget.isNegative() || budget.isZero()) {
            throw new LocalSpeechException(LocalSpeechException.Code.TIMEOUT, "no time budget remains");
        }
        if (!executableMatchesPin()) {
            throw new LocalSpeechException(LocalSpeechException.Code.RUNTIME_UNAVAILABLE,
                    "whisper.cpp executable no longer matches its pin");
        }
        Duration timeout = budget.compareTo(config.maxTimeout()) < 0 ? budget : config.maxTimeout();
        Path work = null;
        long started = System.nanoTime();
        try {
            work = Files.createTempDirectory("media-whisper-");
            Path input = work.resolve("input.wav");
            Path outputBase = work.resolve("out");
            Path outputJson = work.resolve("out.json");
            Files.write(input, wav);
            List<String> command = commandPrefix();
            command.addAll(List.of("-m", config.modelFile().toString(),
                    "-f", input.toString(), "-l", language, "-t", Integer.toString(config.threads()),
                    "-np", full ? "-ojf" : "-oj", "-of", outputBase.toString()));
            // whisper.cpp wraps at token boundaries beginning with a space. Its emitted segment offsets
            // remain usable when an individual token has a zero-length interval.
            if (splitWords) command.addAll(List.of("-ml", "1", "-sow"));
            if (!executableMatchesPin()) {
                throw new LocalSpeechException(LocalSpeechException.Code.RUNTIME_UNAVAILABLE,
                        "whisper.cpp executable changed before dispatch");
            }
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(command, work,
                    processEnvironment(),
                    timeout, 64 * 1024, 64 * 1024, cancellation, outputJson, MAX_JSON_BYTES);
            if (!executableMatchesPin()) {
                throw new LocalSpeechException(LocalSpeechException.Code.RUNTIME_UNAVAILABLE,
                        "whisper.cpp runtime changed during inference");
            }
            switch (result.end()) {
                case TIMED_OUT -> throw new LocalSpeechException(LocalSpeechException.Code.TIMEOUT,
                        "whisper.cpp exceeded its time budget");
                case CANCELLED -> throw new LocalSpeechException(LocalSpeechException.Code.CANCELLED,
                        "whisper.cpp invocation was cancelled");
                case STDOUT_OVERFLOW, WATCHED_FILE_TOO_LARGE -> throw new LocalSpeechException(
                        LocalSpeechException.Code.OUTPUT_TOO_LARGE, "whisper.cpp output exceeded its ceiling");
                case EXITED -> { }
            }
            if (result.exitCode() != 0) {
                throw new LocalSpeechException(LocalSpeechException.Code.PROCESS_FAILED,
                        "whisper.cpp exited with code " + result.exitCode());
            }
            if (!Files.isRegularFile(outputJson, LinkOption.NOFOLLOW_LINKS)) {
                throw new LocalSpeechException(LocalSpeechException.Code.OUTPUT_INVALID, "no bounded JSON output");
            }
            if (Files.size(outputJson) > MAX_JSON_BYTES) {
                throw new LocalSpeechException(LocalSpeechException.Code.OUTPUT_TOO_LARGE, "whisper.cpp output exceeded its ceiling");
            }
            return new RunOutput(Files.readAllBytes(outputJson), Duration.ofNanos(System.nanoTime() - started).toMillis());
        } catch (IOException failure) {
            throw new LocalSpeechException(LocalSpeechException.Code.RUNTIME_UNAVAILABLE,
                    "whisper.cpp could not be started or staged");
        } finally {
            if (work != null) deleteTree(work);
        }
    }

    private static String digestExecutable(Path executable) {
        try {
            return LocalModelManifest.sha256(executable);
        } catch (IOException unreadable) {
            throw new IllegalArgumentException("executable cannot be pinned", unreadable);
        }
    }

    Transcription parse(byte[] json, String language, long elapsedMillis) throws LocalSpeechException {
        try {
            JsonNode root = JSON.readTree(json);
            JsonNode items = root.get("transcription");
            if (items == null || !items.isArray()) {
                throw new LocalSpeechException(LocalSpeechException.Code.OUTPUT_INVALID, "no transcription array");
            }
            List<Segment> segments = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            long previousEnd = 0;
            for (JsonNode item : items) {
                long from = item.path("offsets").path("from").asLong(-1);
                long to = item.path("offsets").path("to").asLong(-1);
                String part = item.path("text").asString("");
                if (from < 0 || to < from || from < previousEnd - 1) {
                    throw new LocalSpeechException(LocalSpeechException.Code.OUTPUT_INVALID, "invalid segment offsets");
                }
                previousEnd = to;
                String trimmed = part.strip();
                if (trimmed.isEmpty()) continue;
                segments.add(new Segment(from, to, trimmed));
                if (text.length() > 0) text.append(' ');
                text.append(trimmed);
                if (text.length() > 128 * 1024) {
                    throw new LocalSpeechException(LocalSpeechException.Code.OUTPUT_TOO_LARGE, "transcript too long");
                }
            }
            return new Transcription(text.toString(), List.copyOf(segments), language, config.modelSha256(),
                    elapsedMillis);
        } catch (LocalSpeechException typed) {
            throw typed;
        } catch (RuntimeException malformed) {
            throw new LocalSpeechException(LocalSpeechException.Code.OUTPUT_INVALID, "output JSON is malformed");
        }
    }

    static boolean isRiffWave(byte[] bytes) {
        return bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E';
    }

    private static void deleteTree(Path root) {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) Files.deleteIfExists(child);
            Files.deleteIfExists(root);
        } catch (IOException ignored) {
            // temporary staging only; the OS temp cleaner owns any leftover
        }
    }
}
