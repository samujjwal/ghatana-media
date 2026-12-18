package com.ghatana.stt.local;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import tools.jackson.databind.JsonNode;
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
import java.util.Optional;

/**
 * Extracts the first audio stream of a media container (for example the audio track of an MP4) as a mono 16 kHz PCM16
 * WAV through FFmpeg. Optional FFprobe and FFmpeg use argument arrays, a cleared environment, no stdin, a
 * shared deadline, cooperative cancellation and output-size ceilings. A multimodal operation can
 * transcribe the very source artifact version it also analyses visually; a plain WAV source never goes through it.
 * The produced WAV is re-read by the caller's normal WAV decoder, so a container without audio or with undecodable
 * audio is a typed {@link LocalSpeechException.Code#INVALID_INPUT}, never a success.
 */
public final class LocalMediaAudioExtractor {
    static final long MAX_WAV_BYTES = LocalWhisperCppRunner.MAX_INPUT_BYTES;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A continuous sample clock measured on the first audio stream, before resampling. */
    public record AudioSpan(long startPts, long sampleCount, int sampleRate) { }
    public record Extraction(byte[] wav, Optional<AudioSpan> span) { }

    private final Path ffmpeg;
    private final Duration maxTimeout;

    /** Returns null when {@code ffmpeg} is not an absolute, executable regular file. */
    public static LocalMediaAudioExtractor forExecutable(Path ffmpeg, Duration maxTimeout) {
        if (ffmpeg == null || !ffmpeg.isAbsolute() || !Files.isExecutable(ffmpeg) || !Files.isRegularFile(ffmpeg)) {
            return null;
        }
        return new LocalMediaAudioExtractor(ffmpeg.normalize(), maxTimeout);
    }

    private LocalMediaAudioExtractor(Path ffmpeg, Duration maxTimeout) {
        this.ffmpeg = Objects.requireNonNull(ffmpeg, "ffmpeg");
        this.maxTimeout = Objects.requireNonNull(maxTimeout, "maxTimeout");
    }

    public byte[] extractWav16kMono(byte[] container, Duration budget,
                                    BoundedProcessRunner.CancellationToken cancellation) throws LocalSpeechException {
        return extract(container, budget, cancellation, null).wav();
    }

    /** An optional server-configured probe inspects the same private input under the extraction deadline. */
    public Extraction extract(byte[] container, Duration budget, BoundedProcessRunner.CancellationToken cancellation,
                              Path ffprobe) throws LocalSpeechException {
        Objects.requireNonNull(container, "container");
        if (container.length < 16) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "source is too small to be media");
        }
        return extractInput(container, null, budget, cancellation, ffprobe);
    }

    /** Reuse the owner's already verified private staging file without copying it into the heap. */
    public Extraction extractStaged(Path source, Duration budget, BoundedProcessRunner.CancellationToken cancellation,
                                    Path ffprobe) throws LocalSpeechException {
        if (!source.isAbsolute() || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT, "an absolute staged file is required");
        }
        return extractInput(null, source, budget, cancellation, ffprobe);
    }

    private Extraction extractInput(byte[] container, Path staged, Duration budget,
                                    BoundedProcessRunner.CancellationToken cancellation, Path ffprobe)
            throws LocalSpeechException {
        if (budget.isNegative() || budget.isZero()) {
            throw new LocalSpeechException(LocalSpeechException.Code.TIMEOUT, "no time budget remains");
        }
        Duration timeout = budget.compareTo(maxTimeout) < 0 ? budget : maxTimeout;
        long start = System.nanoTime();
        Path work = null;
        try {
            work = Files.createTempDirectory("media-audio-extract-");
            Path in = staged == null ? work.resolve("in.bin") : staged;
            Path out = work.resolve("out.wav");
            if (staged == null) Files.write(in, container);
            var environment = Map.of("PATH", "/usr/bin:/bin", "HOME", work.toString(), "LC_ALL", "C.UTF-8");
            var span = Optional.<AudioSpan>empty();
            if (ffprobe != null && ffprobe.isAbsolute() && Files.isRegularFile(ffprobe) && Files.isExecutable(ffprobe)) {
                var probe = BoundedProcessRunner.run(List.of(ffprobe.toString(), "-v", "error",
                        "-protocol_whitelist", "file", "-select_streams", "a:0", "-show_entries",
                        "stream=index,time_base,sample_rate,start_pts,duration_ts:frame=stream_index,pts,duration,nb_samples",
                        "-of", "json", in.toString()), work, environment, timeout, 2 * 1024 * 1024, 8192,
                        cancellation, null, 0);
                checkEnd(probe);
                if (probe.succeeded() && probe.stderrBytes() == 0) span = measuredSpan(probe.stdout());
            }
            var command = new ArrayList<>(List.of(ffmpeg.toString(), "-nostdin", "-hide_banner", "-loglevel",
                    "error", "-y", "-protocol_whitelist", "file", "-i", in.toString(), "-vn", "-map", "0:a:0"));
            // AAC can decode a padded last frame. Trim in the source sample domain, before the resampler.
            span.ifPresent(value -> command.addAll(List.of("-af", "atrim=end_sample=" + value.sampleCount())));
            command.addAll(List.of("-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-f", "wav", out.toString()));
            Duration remaining = timeout.minusNanos(System.nanoTime() - start);
            if (remaining.isZero() || remaining.isNegative()) {
                throw new LocalSpeechException(LocalSpeechException.Code.TIMEOUT, "audio extraction deadline elapsed");
            }
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(command, work, environment, remaining,
                    16 * 1024, 64 * 1024, cancellation, out, MAX_WAV_BYTES);
            checkEnd(result);
            if (result.exitCode() != 0 || !Files.isRegularFile(out, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(out) < 45 || Files.size(out) > MAX_WAV_BYTES) {
                throw new LocalSpeechException(LocalSpeechException.Code.INVALID_INPUT,
                        "source has no decodable audio stream");
            }
            return new Extraction(Files.readAllBytes(out), result.stderrBytes() == 0 ? span : Optional.empty());
        } catch (IOException failure) {
            throw new LocalSpeechException(LocalSpeechException.Code.RUNTIME_UNAVAILABLE,
                    "FFmpeg could not be started or staged");
        } finally {
            if (work != null) deleteTree(work);
        }
    }

    private static void checkEnd(BoundedProcessRunner.Result result) throws LocalSpeechException {
        switch (result.end()) {
            case TIMED_OUT -> throw new LocalSpeechException(LocalSpeechException.Code.TIMEOUT,
                    "audio extraction exceeded its time budget");
            case CANCELLED -> throw new LocalSpeechException(LocalSpeechException.Code.CANCELLED,
                    "audio extraction was cancelled");
            case STDOUT_OVERFLOW, WATCHED_FILE_TOO_LARGE -> throw new LocalSpeechException(
                    LocalSpeechException.Code.INVALID_INPUT, "audio extraction exceeded its output bound");
            case EXITED -> { }
        }
    }

    /** Only a one-tick-per-sample stream is supported. A shortened last packet must end
     * exactly at the declared stream end. Missing frames, overlap or guessed PTS cannot bind a clock. */
    static Optional<AudioSpan> measuredSpan(byte[] report) {
        try {
            JsonNode root = JSON.readTree(report);
            var streams = root.path("streams");
            var frames = root.path("frames");
            if (!streams.isArray() || streams.size() != 1 || !frames.isArray() || frames.isEmpty()) return Optional.empty();
            var stream = streams.get(0);
            int rate = Integer.parseInt(stream.path("sample_rate").asString(""));
            long index = integer(stream, "index");
            long start = integer(stream, "start_pts");
            long count = integer(stream, "duration_ts");
            if (rate <= 0 || index < 0 || count <= 0 || !("1/" + rate).equals(stream.path("time_base").asString(""))) {
                return Optional.empty();
            }
            long end = Math.addExact(start, count);
            long next = start;
            for (var frame : frames) {
                long decoded = integer(frame, "nb_samples");
                long duration = integer(frame, "duration");
                if (integer(frame, "stream_index") != index || integer(frame, "pts") != next
                        || duration <= 0 || duration > decoded) return Optional.empty();
                next = Math.addExact(next, duration);
                if (next > end || (duration != decoded && next != end)) return Optional.empty();
            }
            return next == end ? Optional.of(new AudioSpan(start, count, rate)) : Optional.empty();
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    private static long integer(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isIntegralNumber()) throw new IllegalArgumentException("missing audio frame clock");
        return Long.parseLong(value.asString());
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
