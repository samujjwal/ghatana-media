package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.production.rendering.ProtectedRecorderToolchain;
import com.ghatana.audio.video.vision.tracking.VideoTimeline;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Bounded DEV mux of a source video, an exactly source-bound dub and its captions. */
final class MediaDevDubVideoMuxer {
    static final long MAX_VIDEO_BYTES = 64L * 1024 * 1024;
    static final long MAX_OUTPUT_BYTES = 96L * 1024 * 1024;
    private static final Duration TOOL_BUDGET = Duration.ofMinutes(2);
    private final Path ffmpeg;
    private final Path ffprobe;
    private final String ffmpegPin;
    private final String ffprobePin;

    MediaDevDubVideoMuxer(Path ffmpeg, Path ffprobe, String ffmpegPin, String ffprobePin) {
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
        this.ffmpegPin = ffmpegPin;
        this.ffprobePin = ffprobePin;
    }

    Map<String, Object> toolPins() {
        return Map.of("ffmpegSha256", ffmpegPin == null ? "" : ffmpegPin,
                "ffprobeSha256", ffprobePin == null ? "" : ffprobePin);
    }

    Map<String, Object> mux(Path video, Path sourceWav, Path dubbedWav, Path captions, Path output,
                            String provenance, Runnable authorize) throws IOException {
        var tools = ProtectedRecorderToolchain.prove(ffmpeg, ffprobe, ffmpegPin, ffprobePin);
        return muxVerified(tools.ffmpeg(), tools.ffprobe(), video, sourceWav, dubbedWav, captions, output, provenance, authorize);
    }

    Map<String, Object> animate(Path sourceVideo, Path baseline, Path dub, tools.jackson.databind.JsonNode timing,
                                Path output, Runnable authorize, String provenance) throws IOException {
        var tools = ProtectedRecorderToolchain.prove(ffmpeg, ffprobe, ffmpegPin, ffprobePin);
        return MediaDevDubFaceRenderer.renderVerified(tools.ffmpeg(), tools.ffprobe(), sourceVideo, baseline, dub,
                timing, output, authorize, provenance);
    }

    // Package visible for exercising real decode and mux with test tools. Production always proves the toolchain above.
    static Map<String, Object> muxVerified(Path ffmpeg, Path ffprobe, Path video, Path sourceWav, Path dubbedWav,
                                            Path captions, Path output, String provenance, Runnable authorize) throws IOException {
        if (provenance == null || !provenance.matches("[0-9a-f]{64}")) throw invalid("invalid request provenance");
        Path work = output.getParent();
        Map<String, Object> source = probe(ffprobe, video, "mov", work, authorize);
        Map<String, Object> sourceAudio = probe(ffprobe, sourceWav, "wav", work, authorize);
        Map<String, Object> dubAudio = probe(ffprobe, dubbedWav, "wav", work, authorize);
        Map<?, ?> sourceVideoStream = stream(source, "video");
        Map<?, ?> sourceAudioStream = stream(source, "audio");
        Map<?, ?> wavStream = stream(sourceAudio, "audio");
        Map<?, ?> dubStream = stream(dubAudio, "audio");
        requireZeroStart(sourceVideoStream);
        requireZeroStart(sourceAudioStream);
        // WAV has a sample-zero origin and ffprobe commonly omits start_time for this format.
        double videoDuration = duration(sourceVideoStream);
        double sourceDuration = duration(wavStream);
        double dubDuration = duration(dubStream);
        if (videoDuration > 180 || sourceDuration > videoDuration || Math.abs(dubDuration - sourceDuration) > 1.0 / 24000) {
            throw invalid("the source and dubbed clocks must fit the bounded source video");
        }
        VideoTimeline sourceTimeline = timeline(ffprobe, video, work, authorize);
        Path videoPcm = work.resolve("video.pcm");
        Path sourcePcm = work.resolve("source.pcm");
        Path dubPcm = work.resolve("dub.pcm");
        Path outputPcm = work.resolve("output.pcm");
        decodeAudio(ffmpeg, video, "mov", videoPcm, work, authorize);
        decodeAudio(ffmpeg, sourceWav, "wav", sourcePcm, work, authorize);
        decodeAudio(ffmpeg, dubbedWav, "wav", dubPcm, work, authorize);
        if (Files.mismatch(videoPcm, sourcePcm) != -1) {
            throw invalid("the video audio does not match the exact decoded source PCM clock");
        }
        if (Files.size(dubPcm) != Files.size(sourcePcm)) {
            throw invalid("the dubbed PCM does not occupy the exact source clock");
        }
        run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe", "-f", "mov",
                "-i", video.toString(), "-f", "wav", "-i", dubbedWav.toString(), "-f", "webvtt", "-i", captions.toString(),
                "-map", "0:v:0", "-map", "1:a:0", "-map", "2:s:0", "-map_metadata", "-1", "-map_chapters", "-1",
                "-c:v", "copy", "-c:a", "alac", "-c:s", "mov_text", "-metadata", "comment=media.dev.dub.video:" + provenance,
                "-movflags", "+faststart", "-f", "mp4",
                "-y", output.toString()), work, authorize, output, MAX_OUTPUT_BYTES, 1024);
        Map<String, Object> result = probe(ffprobe, output, "mov", work, authorize);
        Map<?, ?> outVideo = stream(result, "video");
        Map<?, ?> outAudio = stream(result, "audio");
        stream(result, "subtitle");
        requireZeroStart(outVideo);
        requireZeroStart(outAudio);
        if (Math.abs(duration(outVideo) - videoDuration) > 0.001) throw invalid("video duration changed during mux");
        decodeAudio(ffmpeg, output, "mov", outputPcm, work, authorize);
        if (Files.mismatch(dubPcm, outputPcm) != -1) throw invalid("muxed audio differs from the dubbed PCM");
        String sourceHash = videoHash(ffmpeg, video, work, authorize);
        String outputHash = videoHash(ffmpeg, output, work, authorize);
        if (!sourceHash.equals(outputHash)) throw invalid("decoded video changed during mux");
        VideoTimeline outputTimeline = timeline(ffprobe, output, work, authorize);
        requireSameTimeline(sourceTimeline, outputTimeline);
        Path extracted = work.resolve("extracted.vtt");
        run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe", "-f", "mov", "-i",
                output.toString(), "-map", "0:s:0", "-c:s", "webvtt", "-f", "webvtt", "-y", extracted.toString()),
                work, authorize, extracted, MediaDevWebVtt.MAX_BYTES, 1024);
        if (!MediaDevWebVtt.parse(Files.readAllBytes(captions)).equals(MediaDevWebVtt.parse(Files.readAllBytes(extracted)))) {
            throw invalid("muxed captions differ from the registered source captions");
        }
        return Map.of("videoDecodedHash", sourceHash, "sourcePcmBytes", Files.size(sourcePcm),
                "sampleRate", 24000, "videoDurationSeconds", videoDuration, "audioDurationSeconds", dubDuration,
                "captionReadback", "MATCHED", "audioReadback", "MATCHED", "videoReadback", "MATCHED",
                "videoTimelineReadback", "MATCHED", "videoFrameCount", sourceTimeline.frames().size());
    }

    static VideoTimeline timeline(Path ffprobe, Path input, Path work, Runnable authorize) throws IOException {
        byte[] bytes = run(List.of(ffprobe.toString(), "-v", "error", "-protocol_whitelist", "file,pipe", "-f", "mov",
                "-select_streams", "v:0", "-show_entries",
                "frame=pts,best_effort_timestamp:stream=width,height,time_base:stream_side_data=rotation",
                "-of", "json", input.toString()), work, authorize, null, 0, 24 * 1024 * 1024);
        try {
            return VideoTimeline.parse(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        } catch (VideoTimeline.TimelineException malformed) {
            throw invalid("the decoded video timeline could not be verified");
        }
    }

    /** Compare every presentation instant using exact rational arithmetic, including variable-rate video. */
    static void requireSameTimeline(VideoTimeline source, VideoTimeline output) throws IOException {
        if (source.width() != output.width() || source.height() != output.height()
                || source.frames().size() != output.frames().size()) {
            throw invalid("the decoded video geometry or frame count changed during mux");
        }
        BigInteger leftScale = BigInteger.valueOf(source.timeBaseNum()).multiply(BigInteger.valueOf(output.timeBaseDen()));
        BigInteger rightScale = BigInteger.valueOf(output.timeBaseNum()).multiply(BigInteger.valueOf(source.timeBaseDen()));
        for (int i = 0; i < source.frames().size(); i++) {
            BigInteger left = BigInteger.valueOf(source.frames().get(i).pts()).multiply(leftScale);
            BigInteger right = BigInteger.valueOf(output.frames().get(i).pts()).multiply(rightScale);
            if (!left.equals(right)) throw invalid("a decoded video presentation timestamp changed during mux");
        }
    }

    private static Map<String, Object> probe(Path ffprobe, Path input, String format, Path work, Runnable authorize) throws IOException {
        byte[] bytes = run(List.of(ffprobe.toString(), "-v", "error", "-protocol_whitelist", "file,pipe", "-show_streams",
                "-f", format, "-of", "json", input.toString()), work, authorize, null, 0, 64 * 1024);
        try {
            return MediaDevDubSupport.JSON.readValue(bytes, new TypeReference<Map<String, Object>>() { });
        } catch (RuntimeException malformed) {
            throw invalid("media stream metadata could not be read");
        }
    }

    private static Map<?, ?> stream(Map<String, Object> probe, String kind) throws IOException {
        if (!(probe.get("streams") instanceof List<?> streams)) throw invalid("media streams are unavailable");
        List<Map<?, ?>> matches = new ArrayList<>();
        for (Object item : streams) if (item instanceof Map<?, ?> map && kind.equals(map.get("codec_type"))) matches.add(map);
        if (matches.size() != 1) throw invalid("exactly one " + kind + " stream is required");
        return matches.get(0);
    }

    private static void requireZeroStart(Map<?, ?> stream) throws IOException {
        if (number(stream.get("start_time")) != 0) throw invalid("stream start must be zero on the source clock");
    }

    private static double duration(Map<?, ?> stream) throws IOException {
        double seconds = number(stream.get("duration"));
        if (seconds <= 0 || seconds > 180) throw invalid("stream duration is outside the DEV limit");
        return seconds;
    }

    private static double number(Object value) throws IOException {
        try {
            double number = Double.parseDouble(String.valueOf(value));
            if (!Double.isFinite(number)) throw invalid("invalid media timestamp");
            return number;
        } catch (NumberFormatException malformed) { throw invalid("media timestamp is unavailable"); }
    }

    static void decodeAudio(Path ffmpeg, Path input, String format, Path output, Path work, Runnable authorize) throws IOException {
        run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe", "-f", format, "-i", input.toString(),
                "-map", "0:a:0", "-vn", "-ac", "1", "-ar", "24000", "-c:a", "pcm_s16le", "-f", "s16le", "-y",
                output.toString()), work, authorize, output, 180L * 24000 * 2 + 2, 1024);
    }

    private static String videoHash(Path ffmpeg, Path input, Path work, Runnable authorize) throws IOException {
        byte[] hash = run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe", "-f", "mov", "-i",
                input.toString(), "-map", "0:v:0", "-an", "-sn", "-f", "hash", "-hash", "sha256", "-"),
                work, authorize, null, 0, 256);
        String value = new String(hash, java.nio.charset.StandardCharsets.US_ASCII).trim();
        if (!value.matches("SHA256=[0-9a-f]{64}")) throw invalid("decoded video hash unavailable");
        return value.substring(7);
    }

    static byte[] run(List<String> command, Path work, Runnable authorize, Path watched, long max, int stdout)
            throws IOException {
        authorize.run();
        var result = BoundedProcessRunner.run(command, work, Map.of(), TOOL_BUDGET, stdout, 8192,
                BoundedProcessRunner.CancellationToken.NEVER, watched, max);
        authorize.run();
        if (!result.succeeded() || (watched != null && (!Files.isRegularFile(watched) || Files.size(watched) > max))) {
            throw invalid("the protected media tool could not complete the bounded mux");
        }
        return result.stdout();
    }

    private static IOException invalid(String message) { return new IOException(message); }
}
