package com.ghatana.media.production.rendering;

import com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationToken;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.MappedFrame;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Modality;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Plan;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Time;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Bounded FFmpeg-backed renderer for the supported subset of a {@link MultitrackRenderPlanner.Plan}.
 *
 * <h2>Supported scope</h2>
 * <ul>
 *   <li>VIDEO clips whose sources are PNG stills (one PNG per planned source frame), contiguous on the
 *       timeline from 0, each first frame at the clip's source start, all PNGs one even-sized geometry,
 *       every frame boundary an exact multiple of one microsecond. Each frame is shown from its mapped
 *       timeline PTS until the next frame (or the clip end); variable frame durations are preserved.</li>
 *   <li>One AUDIO clip, or multiple clips that form a contiguous, non-overlapping sequence from timeline 0:
 *       16-bit PCM mono/stereo WAVs at one common accepted rate, with sample-aligned source ranges.</li>
 *   <li>Non-overlapping captions with millisecond-exact times, emitted as embedded mov_text and a
 *       sidecar WebVTT file.</li>
 *   <li>CROSSFADE transitions between two adjacent VIDEO clips, with these exact semantics. The planner's
 *       Transition record only requires the interval to lie inside both clips; this renderer additionally
 *       requires the interval to equal the clips' overlap exactly: {@code start == right.timelineStart} and
 *       {@code end == left.timelineEnd}. The output is then {@code left} alone before {@code start}, a
 *       blend over {@code [start, end)}, and {@code right} alone from {@code end} (output length is the
 *       planner's duration, i.e. the left and right clips share the transition interval). Inside the
 *       interval, output frames are emitted at {@code start + n * 40 ms} (n = 0, 1, ...) and additionally
 *       at every source frame PTS of either clip inside the interval; each shows the picture on screen
 *       from both clips at that instant with {@code alpha = (t - start) / duration} (alpha 0 at the first
 *       frame, which is therefore the pure left picture; the pure right picture starts at {@code end}).
 *       Each 8-bit sRGB channel is {@code floor(((D - a) * L + a * R + D / 2) / D)} with integer micro-second
 *       {@code a} and {@code D}, computed in Java before encoding; the later H.264/yuv420p conversion is
 *       lossy and is not claimed to be bit-exact. Source frames used in a blend must be 8-bit RGB or RGBA
 *       PNGs with every alpha 255. Transitions must not overlap, each must join consecutive clips, and all
 *       times must be whole microseconds; the blended frame count is bounded.</li>
 * </ul>
 * WIPE transitions, GRAPHIC clips, any other overlapping/gapped video, audio gaps/overlaps, mismatched audio
 * formats, and sub-resolution times return a typed {@link Outcome#UNSUPPORTED} result; nothing is approximated.
 *
 * <p>Source binding: for a VIDEO clip {@code sourceSha256} is the SHA-256 of the concatenated PNG bytes
 * in frame order; for an AUDIO clip it is the SHA-256 of the WAV file. The host {@link SourceProvider}
 * owns authorization; this class verifies digests, structure and counts.
 */
public final class FfmpegMultitrackRenderer implements MultitrackRenderPlanner.CodecPipeline {
    public static final int MAX_STDOUT_BYTES = 8 * 1024 * 1024;
    public static final int MAX_STDERR_BYTES = 16 * 1024;
    public static final long MAX_TOTAL_SOURCE_BYTES = 256L * 1024 * 1024;
    public static final long DEFAULT_MAX_STAGING_BYTES = 1024L * 1024 * 1024;
    public static final long MAX_STAGING_BYTES = 2L * 1024 * 1024 * 1024;
    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final Set<Integer> AAC_RATES = Set.of(8000, 11025, 16000, 22050, 24000, 32000, 44100,
            48000, 64000, 88200, 96000);

    public enum Outcome { COMPLETED, NOT_ADMITTED, UNSUPPORTED, UNAVAILABLE, CANCELLED, FAILED }

    public enum Reason {
        PIPELINE_NOT_ADMITTED,
        TOOL_UNAVAILABLE, ENCODER_UNAVAILABLE,
        UNSUPPORTED_TRANSITION, UNSUPPORTED_GRAPHIC_CLIP, UNSUPPORTED_AUDIO_LAYOUT, UNSUPPORTED_VIDEO_TIMELINE,
        UNSUPPORTED_TIME_PRECISION, UNSUPPORTED_FRAME_GEOMETRY, UNSUPPORTED_CAPTIONS, UNSUPPORTED_AUDIO_FORMAT,
        NO_VIDEO,
        SOURCE_UNAVAILABLE, SOURCE_DIGEST_MISMATCH, SOURCE_INVALID,
        TIMEOUT, OUTPUT_BUDGET_EXCEEDED, STAGING_BUDGET_EXCEEDED, CANCELLED, PROCESS_FAILED, VERIFICATION_FAILED,
        OUTPUT_EXISTS, IO_ERROR
    }

    /**
     * @param ffmpeg absolute path of the ffmpeg executable (never resolved through PATH)
     * @param ffprobe absolute path of the ffprobe executable
     * @param tempRoot existing directory under which a private per-render directory is created
     * @param environment explicit environment for the tools (the process environment is otherwise empty)
     * @param admitted host admission decision for this pipeline
     */
    public record Config(Path ffmpeg, Path ffprobe, Path tempRoot, Map<String, String> environment,
            Duration probeTimeout, Duration renderTimeout, boolean admitted, long maxStagingBytes) {
        public Config {
            Objects.requireNonNull(ffmpeg, "ffmpeg");
            Objects.requireNonNull(ffprobe, "ffprobe");
            Objects.requireNonNull(tempRoot, "tempRoot");
            environment = Map.copyOf(Objects.requireNonNull(environment, "environment"));
            Objects.requireNonNull(probeTimeout, "probeTimeout");
            Objects.requireNonNull(renderTimeout, "renderTimeout");
            if (!ffmpeg.isAbsolute() || !ffprobe.isAbsolute() || !tempRoot.isAbsolute()) {
                throw new IllegalArgumentException("ffmpeg, ffprobe and tempRoot must be absolute paths");
            }
            if (probeTimeout.isZero() || probeTimeout.isNegative() || renderTimeout.isZero()
                    || renderTimeout.isNegative()) {
                throw new IllegalArgumentException("timeouts must be positive");
            }
            if (maxStagingBytes < 1 || maxStagingBytes > MAX_STAGING_BYTES) {
                throw new IllegalArgumentException("maxStagingBytes must be between 1 and " + MAX_STAGING_BYTES);
            }
        }

        /** Compatibility constructor preserving the original renderer config shape. */
        public Config(Path ffmpeg, Path ffprobe, Path tempRoot, Map<String, String> environment,
                Duration probeTimeout, Duration renderTimeout, boolean admitted) {
            this(ffmpeg, ffprobe, tempRoot, environment, probeTimeout, renderTimeout, admitted,
                    DEFAULT_MAX_STAGING_BYTES);
        }
    }

    /** Identity of one clip's source as recorded in the plan. */
    public record ClipSource(String clipId, String artifactId, String version, String sha256, int frameCount) { }

    /** Host adapter that returns exact source bytes; failures must throw {@link IOException}. */
    public interface SourceProvider {
        /** One PNG per planned frame, in frame order. */
        List<byte[]> readVideoFrames(ClipSource clip) throws IOException;

        /** The complete WAV file. */
        byte[] readAudio(ClipSource clip) throws IOException;
    }

    public record Verification(int streamCount, String videoCodec, String audioCodec, String subtitleCodec,
            int videoFrameCount, int width, int height, int captionCueCount, double containerDurationSeconds,
            double expectedDurationSeconds, double toleranceSeconds, boolean videoPtsExact) { }

    public record Result(Outcome outcome, Reason reason, String detail, Path outputPath, Path captionsSidecarPath,
            String outputSha256, long outputBytes, String ffmpegVersion, String ffprobeVersion,
            Verification verification, long toolStderrBytes, String toolStderrSha256) {
        boolean completed() { return outcome == Outcome.COMPLETED; }
    }

    private final Config config;
    private volatile String ffmpegVersion;
    private volatile String ffprobeVersion;
    private volatile boolean capabilitiesChecked;

    public FfmpegMultitrackRenderer(Config config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    /** The configured local toolchain used by the host source adapter. */
    public Config config() { return config; }

    @Override public boolean admitted() { return config.admitted(); }

    @Override public boolean available() { return probeTools() == null; }

    // ------------------------------------------------------------------------------------------ render

    public Result render(Plan plan, SourceProvider sources, Path outputDirectory, CancellationToken cancellation) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(sources, "sources");
        Objects.requireNonNull(outputDirectory, "outputDirectory");
        CancellationToken token = cancellation == null ? CancellationToken.NEVER : cancellation;
        if (!config.admitted()) return refuse(Outcome.NOT_ADMITTED, Reason.PIPELINE_NOT_ADMITTED, "pipeline not admitted");

        Analysis analysis;
        try {
            analysis = analyze(plan);
        } catch (Unsupported u) {
            return refuse(Outcome.UNSUPPORTED, u.reason, u.getMessage());
        }
        // AUDIO source seconds are offsets into the exact WAV bytes supplied by the source provider.
        // Reject intervals before probing or invoking FFmpeg when they precede the file origin.
        if (analysis.audioClips.stream().anyMatch(clip -> clip.sourceStart.numerator() < 0)) {
            return fail(Reason.SOURCE_INVALID, "audio source interval precedes the WAV file origin");
        }

        Result unavailable = probeTools();
        if (unavailable != null) return unavailable;
        if (token.isCancelled()) return refuse(Outcome.CANCELLED, Reason.CANCELLED, "cancelled before start");

        String base = plan.manifestSha256();
        Path finalVideo = outputDirectory.resolve(base + ".mp4");
        Path finalCaptions = outputDirectory.resolve(base + ".vtt");
        if (!Files.isDirectory(outputDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return fail(Reason.IO_ERROR, "output directory is not a directory");
        }
        if (Files.exists(finalVideo, LinkOption.NOFOLLOW_LINKS)
                || (analysis.captions.size() > 0 && Files.exists(finalCaptions, LinkOption.NOFOLLOW_LINKS))) {
            return fail(Reason.OUTPUT_EXISTS, "output already exists");
        }

        Path temp = null;
        try {
            temp = Files.createTempDirectory(config.tempRoot(), "mux-");
            return renderIn(temp, analysis, plan, sources, token, finalVideo, finalCaptions);
        } catch (Unsupported u) {
            return refuse(Outcome.UNSUPPORTED, u.reason, u.getMessage());
        } catch (StagingBudgetExceeded exceeded) {
            return fail(Reason.STAGING_BUDGET_EXCEEDED, "Java staging bytes exceed configured bound");
        } catch (IOException e) {
            return fail(Reason.IO_ERROR, "temporary storage failure");
        } finally {
            if (temp != null) deleteTree(temp);
        }
    }

    private Result renderIn(Path temp, Analysis a, Plan plan, SourceProvider sources, CancellationToken token,
            Path finalVideo, Path finalCaptions) throws IOException {
        // 1. Source acquisition and validation.
        StagingBudget staging = new StagingBudget(config.maxStagingBytes());
        long totalBytes = 0;
        // The image2 demuxer inside concat otherwise quantizes PTS to 1/25 s; a 1 MHz frame rate keeps the
        // microsecond-exact durations. "option" directives require -safe 0, which is acceptable because the
        // list contains only generated relative names inside the private temp directory.
        List<String> concat = new ArrayList<>(List.of("ffconcat version 1.0"));
        int frameNo = 0;
        int width = -1, height = -1;
        List<VideoClip> videoClips = a.videoClips;
        List<List<byte[]>> clipPngs = new ArrayList<>();
        List<int[]> frameBase = new ArrayList<>();
        for (int c = 0; c < videoClips.size(); c++) {
            VideoClip clip = videoClips.get(c);
            ClipSource ref = new ClipSource(clip.line.id, clip.line.artifact, clip.line.version, clip.line.sha,
                    clip.frames.size());
            List<byte[]> pngs;
            try {
                pngs = sources.readVideoFrames(ref);
            } catch (IOException | RuntimeException e) {
                return fail(Reason.SOURCE_UNAVAILABLE, "video source unavailable");
            }
            if (pngs == null || pngs.size() != clip.frames.size()) {
                return fail(Reason.SOURCE_INVALID, "video source frame count differs from plan");
            }
            MessageDigest digest = sha256Digest();
            for (byte[] png : pngs) {
                if (png == null) return fail(Reason.SOURCE_INVALID, "video source frame missing");
                digest.update(png);
                totalBytes += png.length;
            }
            if (totalBytes > MAX_TOTAL_SOURCE_BYTES) return fail(Reason.SOURCE_INVALID, "source bytes exceed bound");
            if (!HexFormat.of().formatHex(digest.digest()).equals(clip.line.sha)) {
                return fail(Reason.SOURCE_DIGEST_MISMATCH, "video source digest differs from plan");
            }
            frameBase.add(new int[] {frameNo});
            for (int i = 0; i < pngs.size(); i++) {
                int[] dims;
                try {
                    dims = validatePng(pngs.get(i), frameNo);
                } catch (IllegalArgumentException invalid) {
                    return fail(Reason.SOURCE_INVALID, "video source frame is not a valid PNG");
                }
                if (dims[0] % 2 != 0 || dims[1] % 2 != 0) {
                    return refuse(Outcome.UNSUPPORTED, Reason.UNSUPPORTED_FRAME_GEOMETRY, "frame dimensions must be even");
                }
                if (width < 0) { width = dims[0]; height = dims[1]; }
                else if (width != dims[0] || height != dims[1]) {
                    return refuse(Outcome.UNSUPPORTED, Reason.UNSUPPORTED_FRAME_GEOMETRY, "frame dimensions differ");
                }
                staging.write(temp.resolve("f" + frameNo + ".png"), pngs.get(i));
                frameNo++;
            }
            clipPngs.add(pngs);
        }
        // Output schedule: pure frames reference the written source files; blends are synthesised exactly.
        Map<Long, int[]> decoded = new java.util.HashMap<>();
        String lastName = null;
        int blendNo = 0;
        for (OutFrame of : a.out) {
            String name;
            if (of.alphaDen() == 0 || of.alphaNum() == 0) {
                name = "f" + (frameBase.get(of.clip())[0] + of.frame()) + ".png";
            } else {
                int[] left = decodeRgb(clipPngs.get(of.clip()).get(of.frame()), of.clip(), of.frame(), decoded);
                int[] right = decodeRgb(clipPngs.get(of.otherClip()).get(of.otherFrame()), of.otherClip(),
                        of.otherFrame(), decoded);
                if (left == null || right == null) {
                    return refuse(Outcome.UNSUPPORTED, Reason.UNSUPPORTED_TRANSITION,
                            "blended frames must be 8-bit opaque RGB PNGs");
                }
                byte[] blended = encodeBlend(left, right, of.alphaNum(), of.alphaDen(), width, height);
                name = "x" + (blendNo++) + ".png";
                staging.write(temp.resolve(name), blended);
            }
            concat.add("file '" + name + "'");
            concat.add("option framerate " + MICROS_PER_SECOND);
            concat.add("duration " + micros(of.duration()));
            lastName = name;
        }
        // Repeat the last file so its duration is honoured; -t trims the repeated frame.
        concat.add("file '" + lastName + "'");
        concat.add("option framerate " + MICROS_PER_SECOND);
        byte[] concatBytes = (String.join(System.lineSeparator(), concat) + System.lineSeparator())
                .getBytes(StandardCharsets.UTF_8);
        staging.write(temp.resolve("video.ffconcat"), concatBytes);

        WavInfo wav = null;
        if (!a.audioClips.isEmpty()) {
            List<byte[]> audioSources = new ArrayList<>(a.audioClips.size());
            for (ClipLine audioClip : a.audioClips) {
                ClipSource ref = new ClipSource(audioClip.id, audioClip.artifact, audioClip.version, audioClip.sha, 1);
                byte[] wavBytes;
                try {
                    wavBytes = sources.readAudio(ref);
                } catch (IOException | RuntimeException e) {
                    return fail(Reason.SOURCE_UNAVAILABLE, "audio source unavailable");
                }
                if (wavBytes == null) return fail(Reason.SOURCE_INVALID, "audio source missing");
                totalBytes += wavBytes.length;
                if (totalBytes > MAX_TOTAL_SOURCE_BYTES) return fail(Reason.SOURCE_INVALID, "source bytes exceed bound");
                if (!HexFormat.of().formatHex(sha256Digest().digest(wavBytes)).equals(audioClip.sha)) {
                    return fail(Reason.SOURCE_DIGEST_MISMATCH, "audio source digest differs from plan");
                }
                WavInfo sourceWav;
                try {
                    sourceWav = parseWav(wavBytes);
                } catch (IllegalArgumentException invalid) {
                    return fail(Reason.SOURCE_INVALID, "audio source is not valid PCM WAV");
                }
                if (!AAC_RATES.contains(sourceWav.rate)) {
                    return refuse(Outcome.UNSUPPORTED, Reason.UNSUPPORTED_AUDIO_FORMAT, "unsupported sample rate");
                }
                if (wav != null && (sourceWav.rate != wav.rate || sourceWav.channels != wav.channels)) {
                    return refuse(Outcome.UNSUPPORTED, Reason.UNSUPPORTED_AUDIO_FORMAT,
                            "audio clips must use one PCM rate and channel layout");
                }
                // sourceEnd must lie inside the WAV: sourceEnd * rate <= frames
                if (BigInteger.valueOf(audioClip.sourceEnd.numerator()).multiply(BigInteger.valueOf(sourceWav.rate))
                        .compareTo(BigInteger.valueOf(sourceWav.frames)
                                .multiply(BigInteger.valueOf(audioClip.sourceEnd.denominator()))) > 0) {
                    return fail(Reason.SOURCE_INVALID, "audio source shorter than the selected interval");
                }
                if (wav == null) wav = sourceWav;
                if (a.audioClips.size() > 1) {
                    try {
                        long startFrame = sampleFrame(audioClip.sourceStart, sourceWav.rate);
                        long endFrame = sampleFrame(audioClip.sourceEnd, sourceWav.rate);
                        if (endFrame <= startFrame || endFrame > sourceWav.frames) {
                            return fail(Reason.SOURCE_INVALID, "audio source interval is outside the WAV samples");
                        }
                    } catch (IllegalArgumentException unaligned) {
                        return fail(Reason.SOURCE_INVALID, "audio source interval is not sample aligned");
                    }
                }
                audioSources.add(wavBytes);
            }
            for (int i = 0; i < audioSources.size(); i++) {
                staging.write(temp.resolve(audioFileName(i, audioSources.size())), audioSources.get(i));
            }
        }
        if (!a.captions.isEmpty()) {
            staging.write(temp.resolve("captions.vtt"), webVtt(a.captions).getBytes(StandardCharsets.UTF_8));
        }

        // 2. Encode.
        Path out = temp.resolve("out.mp4");
        long budget = plan.declaredOutputBudgetBytes();
        long sidecarBytes = a.captions.isEmpty() ? 0 : Files.size(temp.resolve("captions.vtt"));
        if (sidecarBytes >= budget) return fail(Reason.OUTPUT_BUDGET_EXCEEDED, "output budget exceeded");
        long videoBudget = budget - sidecarBytes;
        List<String> cmd = new ArrayList<>(List.of(config.ffmpeg().toString(), "-nostdin", "-hide_banner",
                "-loglevel", "error", "-nostats", "-f", "concat", "-safe", "0", "-protocol_whitelist", "file", "-i", "video.ffconcat"));
        int next = 1;
        int subIdx = -1;
        List<Integer> audioInputIndexes = new ArrayList<>(a.audioClips.size());
        for (int i = 0; i < a.audioClips.size(); i++) {
            cmd.addAll(List.of("-i", audioFileName(i, a.audioClips.size())));
            audioInputIndexes.add(next++);
        }
        if (!a.captions.isEmpty()) { cmd.addAll(List.of("-f", "webvtt", "-i", "captions.vtt")); subIdx = next++; }
        cmd.addAll(List.of("-map", "0:v:0"));
        if (audioInputIndexes.size() == 1) {
            cmd.addAll(List.of("-map", audioInputIndexes.get(0) + ":a:0"));
        } else if (audioInputIndexes.size() > 1) {
            cmd.addAll(List.of("-filter_complex", audioConcatFilter(a.audioClips, audioInputIndexes),
                    "-map", "[audioout]"));
        }
        if (subIdx >= 0) cmd.addAll(List.of("-map", subIdx + ":s:0"));
        // The default swscale RGB-to-YUV conversion can vary between identical processes.
        // Bit-exact conversion is required because render uploads bind the resulting bytes on replay.
        cmd.addAll(List.of("-vf", "scale=out_color_matrix=bt709:out_range=tv:flags=bitexact,format=yuv420p",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-bf", "0", "-g", "250",
                "-fps_mode", "passthrough", "-video_track_timescale", String.valueOf(MICROS_PER_SECOND)));
        if (audioInputIndexes.size() == 1) {
            cmd.addAll(List.of("-c:a", "aac", "-b:a", "128k", "-af",
                    "atrim=start=" + nanos(a.audioClips.get(0).sourceStart) + ":end="
                            + nanos(a.audioClips.get(0).sourceEnd)
                            + ",asetpts=PTS-STARTPTS"));
        } else if (audioInputIndexes.size() > 1) {
            cmd.addAll(List.of("-c:a", "aac", "-b:a", "128k"));
        }
        if (subIdx >= 0) cmd.addAll(List.of("-c:s", "mov_text"));
        cmd.addAll(List.of("-t", nanos(plan.duration()), "-fs", String.valueOf(videoBudget + 1),
                "-movflags", "+faststart", "-f", "mp4", out.toString()));

        BoundedProcessRunner.Result run;
        try {
            run = BoundedProcessRunner.run(cmd, temp, config.environment(), config.renderTimeout(),
                    0, MAX_STDERR_BYTES, token, out, videoBudget);
        } catch (IOException e) {
            return refuse(Outcome.UNAVAILABLE, Reason.TOOL_UNAVAILABLE, "ffmpeg could not be started");
        }
        switch (run.end()) {
            case TIMED_OUT: return withStderr(fail(Reason.TIMEOUT, "render exceeded wall-clock limit"), run);
            case CANCELLED: return withStderr(refuse(Outcome.CANCELLED, Reason.CANCELLED, "render cancelled"), run);
            case WATCHED_FILE_TOO_LARGE:
                return withStderr(fail(Reason.OUTPUT_BUDGET_EXCEEDED, "output budget exceeded"), run);
            case STDOUT_OVERFLOW: return withStderr(fail(Reason.PROCESS_FAILED, "tool output exceeded bound"), run);
            default: break;
        }
        if (run.exitCode() != 0 || !Files.isRegularFile(out, LinkOption.NOFOLLOW_LINKS)) {
            return withStderr(fail(Reason.PROCESS_FAILED, "ffmpeg exited unsuccessfully"), run);
        }
        long outBytes = Files.size(out);
        if (outBytes > videoBudget) return withStderr(fail(Reason.OUTPUT_BUDGET_EXCEEDED, "output budget exceeded"), run);

        // 3. Independent verification with ffprobe.
        Verification v;
        try {
            v = verify(out, a, wav, width, height, token);
        } catch (VerificationFailure f) {
            return withStderr(fail(f.reason, f.getMessage()), run);
        }

        // 4. Hash and publish (no overwrite).
        String sha = sha256File(out);
        boolean videoPublished = false;
        Object publishedVideoFileKey = null;
        try {
            Files.move(out, finalVideo);
            videoPublished = true;
            publishedVideoFileKey = Files.readAttributes(finalVideo, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).fileKey();
            if (!a.captions.isEmpty()) Files.move(temp.resolve("captions.vtt"), finalCaptions);
        } catch (java.nio.file.FileAlreadyExistsException exists) {
            if (!rollbackPublishedVideo(finalVideo, videoPublished, publishedVideoFileKey)) {
                return fail(Reason.IO_ERROR, "partial output rollback could not be confirmed");
            }
            return fail(Reason.OUTPUT_EXISTS, "output already exists");
        } catch (IOException publicationFailure) {
            if (!rollbackPublishedVideo(finalVideo, videoPublished, publishedVideoFileKey)) {
                return fail(Reason.IO_ERROR, "partial output rollback could not be confirmed");
            }
            return fail(Reason.IO_ERROR, "output publication failed");
        }
        return new Result(Outcome.COMPLETED, null, "rendered and verified", finalVideo,
                a.captions.isEmpty() ? null : finalCaptions, sha, outBytes, ffmpegVersion, ffprobeVersion, v,
                run.stderrBytes(), run.stderrSha256());
    }

    /** Remove only the video this render successfully moved when the paired publish fails. */
    static boolean rollbackPublishedVideo(Path finalVideo, boolean videoPublished, Object expectedFileKey) {
        if (!videoPublished) return true;
        try {
            BasicFileAttributes attributes = Files.readAttributes(finalVideo, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || expectedFileKey == null
                    || !expectedFileKey.equals(attributes.fileKey())) return false;
            Files.deleteIfExists(finalVideo);
            return true;
        } catch (IOException rollbackFailure) {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------- verification

    private static final class VerificationFailure extends Exception {
        final Reason reason;
        VerificationFailure(String message) { super(message); this.reason = Reason.VERIFICATION_FAILED; }
    }

    private record SubtitlePacketTiming(BigInteger pts, BigInteger duration) { }

    private Verification verify(Path file, Analysis a, WavInfo wav, int width, int height, CancellationToken token)
            throws VerificationFailure, IOException {
        BoundedProcessRunner.Result probe = BoundedProcessRunner.run(List.of(config.ffprobe().toString(), "-v", "error",
                "-of", "compact", "-show_entries",
                "stream=index,codec_name,codec_type,width,height,pix_fmt,sample_rate,channels,duration,time_base,start_time"
                        + ":packet=stream_index,pts,duration,size:format=format_name,duration,size,nb_streams",
                file.toString()), file.getParent(), config.environment(), config.probeTimeout(), MAX_STDOUT_BYTES,
                MAX_STDERR_BYTES, token, null, 0);
        if (!probe.succeeded()) throw new VerificationFailure("ffprobe could not decode the output");
        Map<Integer, Map<String, String>> streams = new TreeMap<>();
        List<long[]> videoPts = new ArrayList<>();
        Map<Integer, Integer> packets = new TreeMap<>();
        int subtitleCues = 0;
        List<SubtitlePacketTiming> subtitleTimings = new ArrayList<>();
        Map<String, String> format = Map.of();
        Map<Integer, String> types = new TreeMap<>();
        List<Object[]> rawPackets = new ArrayList<>();
        for (String line : new String(probe.stdout(), StandardCharsets.UTF_8).split("\n")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\\|");
            Map<String, String> kv = new java.util.HashMap<>();
            for (int i = 1; i < parts.length; i++) {
                int eq = parts[i].indexOf('=');
                if (eq > 0) kv.put(parts[i].substring(0, eq), parts[i].substring(eq + 1));
            }
            switch (parts[0]) {
                case "stream" -> {
                    int idx = Integer.parseInt(kv.get("index"));
                    streams.put(idx, kv);
                    types.put(idx, kv.get("codec_type"));
                }
                case "packet" -> rawPackets.add(new Object[] {Integer.parseInt(kv.get("stream_index")),
                        kv.get("pts"), kv.get("duration"), kv.get("size")});
                case "format" -> format = kv;
                default -> { }
            }
        }
        int expectedStreams = 1 + (wav != null ? 1 : 0) + (a.captions.isEmpty() ? 0 : 1);
        if (streams.size() != expectedStreams || !String.valueOf(expectedStreams).equals(format.get("nb_streams"))) {
            throw new VerificationFailure("stream count differs from the plan");
        }
        Map<String, String> video = null, audio = null, sub = null;
        for (Map<String, String> s : streams.values()) {
            switch (String.valueOf(s.get("codec_type"))) {
                case "video" -> video = video == null ? s : null;
                case "audio" -> audio = audio == null ? s : null;
                case "subtitle" -> sub = sub == null ? s : null;
                default -> throw new VerificationFailure("unexpected stream type");
            }
        }
        if (video == null || !"h264".equals(video.get("codec_name"))) throw new VerificationFailure("video codec mismatch");
        if (!"yuv420p".equals(video.get("pix_fmt"))
                || !String.valueOf(width).equals(video.get("width")) || !String.valueOf(height).equals(video.get("height"))) {
            throw new VerificationFailure("video geometry or pixel format mismatch");
        }
        if ((wav != null) != (audio != null) || (wav != null && !"aac".equals(audio.get("codec_name")))) {
            throw new VerificationFailure("audio stream mismatch");
        }
        if (wav != null && (!String.valueOf(wav.rate).equals(audio.get("sample_rate"))
                || !String.valueOf(wav.channels).equals(audio.get("channels")))) {
            throw new VerificationFailure("audio format mismatch");
        }
        if ((!a.captions.isEmpty()) != (sub != null) || (sub != null && !"mov_text".equals(sub.get("codec_name")))) {
            throw new VerificationFailure("caption stream mismatch");
        }
        int videoIdx = Integer.parseInt(video.get("index"));
        int subIdx = sub == null ? -1 : Integer.parseInt(sub.get("index"));
        String[] tb = video.get("time_base").split("/");
        BigInteger tbN = new BigInteger(tb[0]), tbD = new BigInteger(tb[1]);
        for (Object[] p : rawPackets) {
            int si = (Integer) p[0];
            if (si == videoIdx) {
                if ("N/A".equals(p[1]) || p[1] == null) throw new VerificationFailure("video packet without PTS");
                videoPts.add(new long[] {Long.parseLong((String) p[1])});
            } else if (si == subIdx && p[3] != null && Integer.parseInt((String) p[3]) > 2) {
                subtitleCues++;
                if (p[1] == null || p[2] == null || "N/A".equals(p[1]) || "N/A".equals(p[2])) {
                    throw new VerificationFailure("subtitle packet timing unavailable");
                }
                try {
                    subtitleTimings.add(new SubtitlePacketTiming(new BigInteger((String) p[1]),
                            new BigInteger((String) p[2])));
                } catch (NumberFormatException invalidTiming) {
                    throw new VerificationFailure("subtitle packet timing invalid");
                }
            }
        }
        videoPts.sort(Comparator.comparingLong(x -> x[0]));
        if (videoPts.size() != a.out.size()) throw new VerificationFailure("video frame count differs from the plan");
        boolean exact = true;
        for (int i = 0; i < videoPts.size(); i++) {
            Time expected = a.out.get(i).pts();
            // pts * tbN / tbD == expected.n / expected.d
            BigInteger lhs = BigInteger.valueOf(videoPts.get(i)[0]).multiply(tbN)
                    .multiply(BigInteger.valueOf(expected.denominator()));
            BigInteger rhs = BigInteger.valueOf(expected.numerator()).multiply(tbD);
            if (!lhs.equals(rhs)) { exact = false; break; }
        }
        if (!exact) throw new VerificationFailure("video frame PTS differs from the plan");
        if (subtitleCues != a.captions.size()) throw new VerificationFailure("caption cue count differs from the plan");
        if (sub != null) {
            String subtitleTimeBase = sub.get("time_base");
            if (subtitleTimeBase == null) throw new VerificationFailure("subtitle time base unavailable");
            String[] subtitleTb = subtitleTimeBase.split("/");
            if (subtitleTb.length != 2) throw new VerificationFailure("subtitle time base unavailable");
            BigInteger subtitleTbN;
            BigInteger subtitleTbD;
            try {
                subtitleTbN = new BigInteger(subtitleTb[0]);
                subtitleTbD = new BigInteger(subtitleTb[1]);
                if (subtitleTbN.signum() <= 0 || subtitleTbD.signum() <= 0) {
                    throw new NumberFormatException("non-positive time base");
                }
            } catch (NumberFormatException invalidTimeBase) {
                throw new VerificationFailure("subtitle time base invalid");
            }
            subtitleTimings.sort(Comparator.comparing(SubtitlePacketTiming::pts));
            for (int i = 0; i < subtitleTimings.size(); i++) {
                SubtitlePacketTiming actual = subtitleTimings.get(i);
                CaptionCue expected = a.captions.get(i);
                if (!exactPacketTime(actual.pts(), subtitleTbN, subtitleTbD, expected.start())
                        || !exactPacketTime(actual.duration(), subtitleTbN, subtitleTbD,
                                expected.end().minus(expected.start()))) {
                    throw new VerificationFailure("subtitle cue timing differs from the plan");
                }
            }
        }

        double expectedDuration = toDouble(a.duration);
        double longestFrame = a.out.stream().map(OutFrame::duration).mapToDouble(FfmpegMultitrackRenderer::toDouble).max().orElse(0);
        double aacFrame = wav == null ? 0 : 1024.0 / wav.rate;
        double tolerance = Math.max(longestFrame, aacFrame);
        double videoDuration = finiteProbeNumber(video.get("duration"), "video duration");
        double videoStart = finiteProbeNumber(video.get("start_time"), "video start offset");
        if (Math.abs(videoStart) > 1.0 / MICROS_PER_SECOND
                || Math.abs(videoDuration - expectedDuration) > tolerance) {
            throw new VerificationFailure("video timing differs from the plan");
        }
        double containerDuration = finiteProbeNumber(format.get("duration"), "container duration");
        if (Math.abs(containerDuration - expectedDuration) > tolerance) {
            throw new VerificationFailure("container duration differs from the plan beyond one frame");
        }
        if (audio != null) {
            double audioDuration = finiteProbeNumber(audio.get("duration"), "audio duration");
            double expectedAudio = toDouble(a.audioDuration);
            if (!(Math.abs(audioDuration - expectedAudio) <= tolerance)) {
                throw new VerificationFailure("audio duration differs from the plan beyond one frame");
            }
            if (Math.abs(finiteProbeNumber(audio.get("start_time"), "audio start offset")) > tolerance) {
                throw new VerificationFailure("audio start offset exceeds one frame");
            }
        }
        return new Verification(streams.size(), video.get("codec_name"), audio == null ? null : audio.get("codec_name"),
                sub == null ? null : sub.get("codec_name"), videoPts.size(), width, height, subtitleCues,
                containerDuration, expectedDuration, tolerance, true);
    }

    private static double finiteProbeNumber(String value, String field) throws VerificationFailure {
        try {
            double parsed = Double.parseDouble(value);
            if (Double.isFinite(parsed)) return parsed;
        } catch (RuntimeException invalid) {
            // Missing, N/A and malformed values cannot establish the output timing.
        }
        throw new VerificationFailure(field + " unavailable");
    }

    private static boolean exactPacketTime(BigInteger ticks, BigInteger timeBaseNumerator,
            BigInteger timeBaseDenominator, Time expected) {
        BigInteger lhs = ticks.multiply(timeBaseNumerator).multiply(BigInteger.valueOf(expected.denominator()));
        BigInteger rhs = BigInteger.valueOf(expected.numerator()).multiply(timeBaseDenominator);
        return lhs.equals(rhs);
    }

    // ------------------------------------------------------------------------------- tool probing

    /** Returns null when ffmpeg/ffprobe are usable, else a typed UNAVAILABLE result. */
    private Result probeTools() {
        try {
            if (ffmpegVersion == null || ffprobeVersion == null) {
                ffmpegVersion = versionOf(config.ffmpeg(), "ffmpeg");
                ffprobeVersion = versionOf(config.ffprobe(), "ffprobe");
            }
            if (!capabilitiesChecked) {
                String encoders = capture(config.ffmpeg(), "-hide_banner", "-encoders");
                for (String enc : List.of("libx264", "aac", "mov_text")) {
                    if (!Pattern.compile("(?m)^\\s*[VAS][.A-Z]{5}\\s+" + enc + "\\s").matcher(encoders).find()) {
                        return refuse(Outcome.UNAVAILABLE, Reason.ENCODER_UNAVAILABLE, "required encoder missing");
                    }
                }
                String muxers = capture(config.ffmpeg(), "-hide_banner", "-muxers");
                if (!Pattern.compile("(?m)^\\s*\\S*E\\S*\\s+mp4\\s").matcher(muxers).find()) {
                    return refuse(Outcome.UNAVAILABLE, Reason.ENCODER_UNAVAILABLE, "mp4 muxer missing");
                }
                capabilitiesChecked = true;
            }
            return null;
        } catch (IOException | RuntimeException e) {
            return refuse(Outcome.UNAVAILABLE, Reason.TOOL_UNAVAILABLE, "ffmpeg/ffprobe unavailable");
        }
    }

    private String versionOf(Path exe, String name) throws IOException {
        String first = capture(exe, "-version").lines().findFirst().orElse("");
        if (!first.startsWith(name + " version ")) throw new IOException("not " + name);
        return first.length() > 200 ? first.substring(0, 200) : first;
    }

    private String capture(Path exe, String... args) throws IOException {
        if (!Files.isRegularFile(exe) || !Files.isExecutable(exe)) throw new IOException("not executable");
        List<String> cmd = new ArrayList<>();
        cmd.add(exe.toString());
        cmd.addAll(List.of(args));
        BoundedProcessRunner.Result r = BoundedProcessRunner.run(cmd, config.tempRoot(), config.environment(),
                config.probeTimeout(), MAX_STDOUT_BYTES, MAX_STDERR_BYTES, null, null, 0);
        if (!r.succeeded()) throw new IOException("tool probe failed");
        return new String(r.stdout(), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------------------------- analysis

    private static final class Unsupported extends RuntimeException {
        final Reason reason;
        Unsupported(Reason reason, String message) { super(message); this.reason = reason; }
    }

    private static final class StagingBudgetExceeded extends RuntimeException { }

    /** Counts bytes passed to Java-created staging-file writes for one render. */
    private static final class StagingBudget {
        private final long maximumBytes;
        private long usedBytes;

        StagingBudget(long maximumBytes) { this.maximumBytes = maximumBytes; }

        void write(Path path, byte[] bytes) throws IOException {
            if (bytes.length > maximumBytes - usedBytes) throw new StagingBudgetExceeded();
            usedBytes += bytes.length;
            Files.write(path, bytes);
        }
    }

    private record ClipLine(String id, Modality modality, String artifact, String version, String sha,
            Time timelineStart, Time sourceStart, Time sourceEnd) {
        Time timelineEnd() { return timelineStart.plus(sourceEnd.minus(sourceStart)); }
    }

    private record TransitionLine(String left, String right, Time start, Time duration) {
        Time end() { return start.plus(duration); }
    }

    private record VideoClip(ClipLine line, List<MappedFrame> frames, List<Time> durations) { }

    private record CaptionCue(Time start, Time end, String text) { }

    /** One output picture. alphaDen == 0 means the pure frame (clip, frame); otherwise a blend. */
    private record OutFrame(Time pts, Time duration, int clip, int frame, int otherClip, int otherFrame,
            long alphaNum, long alphaDen) { }

    private static final long TRANSITION_CADENCE_MICROS = 40_000L;
    private static final int MAX_BLENDED_FRAMES = 2_500;

    private static final class Analysis {
        List<VideoClip> videoClips = new ArrayList<>();
        List<OutFrame> out = new ArrayList<>();         // timeline order
        List<ClipLine> audioClips = new ArrayList<>();
        Time audioDuration;
        List<CaptionCue> captions = new ArrayList<>();
        Time duration;
    }

    private static Analysis analyze(Plan plan) {
        Analysis a = new Analysis();
        a.duration = plan.duration();
        List<ClipLine> clips = new ArrayList<>();
        List<TransitionLine> transitions = new ArrayList<>();
        for (String line : plan.canonicalManifest().split("\n")) {
            if (line.startsWith("transition=")) {
                String[] f = line.substring(11).split("\\|", -1);
                if (!"CROSSFADE".equals(f[3])) {
                    throw new Unsupported(Reason.UNSUPPORTED_TRANSITION, f[3] + " transitions cannot be rendered exactly");
                }
                transitions.add(new TransitionLine(f[1], f[2], time(f[4]), time(f[5])));
            }
            if (line.startsWith("clip=")) {
                String[] f = line.substring(5).split("\\|", -1);
                clips.add(new ClipLine(f[0], Modality.valueOf(f[1]), f[2], f[3], f[4], time(f[5]), time(f[6]), time(f[7])));
            } else if (line.startsWith("caption=")) {
                String[] f = line.substring(8).split("\\|", -1);
                String text = new String(Base64.getUrlDecoder().decode(f[3]), StandardCharsets.UTF_8);
                a.captions.add(new CaptionCue(time(f[1]), time(f[2]), text));
            }
        }
        for (ClipLine c : clips) {
            if (c.modality == Modality.GRAPHIC) {
                throw new Unsupported(Reason.UNSUPPORTED_GRAPHIC_CLIP, "graphic clips are not rendered");
            }
        }
        List<ClipLine> audioClips = clips.stream().filter(c -> c.modality == Modality.AUDIO)
                .sorted(Comparator.comparing(ClipLine::timelineStart).thenComparing(ClipLine::id)).toList();
        if (!audioClips.isEmpty()) {
            Time audioCursor = new Time(0, 1);
            for (ClipLine audio : audioClips) {
                if (audio.timelineStart.compareTo(audioCursor) != 0) {
                    throw new Unsupported(Reason.UNSUPPORTED_AUDIO_LAYOUT,
                            "audio clips must form one contiguous sequence from timeline zero");
                }
                nanos(audio.sourceStart);
                nanos(audio.sourceEnd);
                audioCursor = audio.timelineEnd();
            }
            a.audioClips = audioClips;
            a.audioDuration = audioCursor;
        }
        List<ClipLine> videos = clips.stream().filter(c -> c.modality == Modality.VIDEO)
                .sorted(Comparator.comparing(ClipLine::timelineStart)).toList();
        if (videos.isEmpty()) throw new Unsupported(Reason.NO_VIDEO, "plan has no video clip");
        Map<String, List<MappedFrame>> byClip = new TreeMap<>();
        for (MappedFrame f : plan.frameMap()) byClip.computeIfAbsent(f.clipId(), k -> new ArrayList<>()).add(f);
        // Transition i joins videos[i] and videos[i+1]; null when the pair is simply contiguous.
        TransitionLine[] joins = new TransitionLine[videos.size()];
        for (TransitionLine t : transitions) {
            int li = -1;
            for (int i = 0; i + 1 < videos.size(); i++) {
                if (videos.get(i).id.equals(t.left) && videos.get(i + 1).id.equals(t.right)) li = i;
            }
            if (li < 0 || joins[li] != null) {
                throw new Unsupported(Reason.UNSUPPORTED_TRANSITION,
                        "a transition must join two consecutive video clips, once");
            }
            ClipLine l = videos.get(li), r = videos.get(li + 1);
            if (t.start.compareTo(r.timelineStart) != 0 || t.end().compareTo(l.timelineEnd()) != 0) {
                throw new Unsupported(Reason.UNSUPPORTED_TRANSITION,
                        "transition interval must equal the overlap of its two clips");
            }
            micros(t.start);
            micros(t.end());
            joins[li] = t;
        }
        Time cursor = new Time(0, 1);
        for (int vi = 0; vi < videos.size(); vi++) {
            ClipLine v = videos.get(vi);
            if (v.timelineStart.compareTo(cursor) != 0) {
                throw new Unsupported(Reason.UNSUPPORTED_VIDEO_TIMELINE, "video clips must be contiguous from zero");
            }
            List<MappedFrame> frames = byClip.getOrDefault(v.id, List.of());
            if (frames.isEmpty() || frames.get(0).sourcePts().compareTo(v.sourceStart) != 0) {
                throw new Unsupported(Reason.UNSUPPORTED_VIDEO_TIMELINE, "first frame must start at the clip source start");
            }
            List<Time> durations = new ArrayList<>();
            for (int i = 0; i < frames.size(); i++) {
                Time end = i + 1 < frames.size() ? frames.get(i + 1).timelinePts() : v.timelineEnd();
                Time d = end.minus(frames.get(i).timelinePts());
                micros(frames.get(i).timelinePts());
                micros(d);
                durations.add(d);
            }
            a.videoClips.add(new VideoClip(v, frames, durations));
            cursor = joins[vi] != null ? joins[vi].start : v.timelineEnd();
            if (vi > 0 && joins[vi - 1] != null && joins[vi - 1].end().compareTo(
                    joins[vi] != null ? joins[vi].start : v.timelineEnd()) > 0) {
                throw new Unsupported(Reason.UNSUPPORTED_TRANSITION, "transitions must not overlap");
            }
        }
        if (videos.get(videos.size() - 1).timelineEnd().compareTo(plan.duration()) != 0) {
            throw new Unsupported(Reason.UNSUPPORTED_VIDEO_TIMELINE, "video must cover the full plan duration");
        }
        buildSchedule(a, joins);
        nanos(plan.duration());
        // Captions.
        a.captions.sort(Comparator.comparing(CaptionCue::start));
        Time prevEnd = null;
        for (CaptionCue c : a.captions) {
            if (millis(c.start) == null || millis(c.end) == null) {
                throw new Unsupported(Reason.UNSUPPORTED_TIME_PRECISION, "caption times must be whole milliseconds");
            }
            if (prevEnd != null && c.start.compareTo(prevEnd) < 0) {
                throw new Unsupported(Reason.UNSUPPORTED_CAPTIONS, "overlapping captions are not supported");
            }
            if (c.text.contains("-->") || c.text.contains("\r") || Pattern.compile("\n\\s*\n").matcher(c.text).find()
                    || c.text.startsWith("\n") || c.text.endsWith("\n")) {
                throw new Unsupported(Reason.UNSUPPORTED_CAPTIONS, "caption text cannot be represented as a WebVTT cue");
            }
            prevEnd = c.end;
        }
        return a;
    }


    /** Builds the output picture list: pure clip pieces plus sampled crossfade windows. */
    private static void buildSchedule(Analysis a, TransitionLine[] joins) {
        int n = a.videoClips.size();
        int blended = 0;
        for (int ci = 0; ci < n; ci++) {
            VideoClip vc = a.videoClips.get(ci);
            Time from = ci > 0 && joins[ci - 1] != null ? joins[ci - 1].end() : vc.line.timelineStart;
            Time to = joins[ci] != null ? joins[ci].start : vc.line.timelineEnd();
            for (int j = 0; j < vc.frames.size() && from.compareTo(to) < 0; j++) {
                Time fs = vc.frames.get(j).timelinePts();
                Time fe = j + 1 < vc.frames.size() ? vc.frames.get(j + 1).timelinePts() : vc.line.timelineEnd();
                Time s2 = fs.compareTo(from) > 0 ? fs : from;
                Time e2 = fe.compareTo(to) < 0 ? fe : to;
                if (s2.compareTo(e2) < 0) {
                    a.out.add(new OutFrame(s2, e2.minus(s2), ci, j, -1, -1, 0, 0));
                }
            }
            if (joins[ci] == null) continue;
            VideoClip rc = a.videoClips.get(ci + 1);
            long sU = scaled(joins[ci].start, MICROS_PER_SECOND).longValueExact();
            long eU = scaled(joins[ci].end(), MICROS_PER_SECOND).longValueExact();
            long d = eU - sU;
            if (d / TRANSITION_CADENCE_MICROS + vc.frames.size() + rc.frames.size() + 1 > MAX_BLENDED_FRAMES) {
                throw new Unsupported(Reason.UNSUPPORTED_TRANSITION, "transition blended frame count exceeds bound");
            }
            java.util.TreeSet<Long> samples = new java.util.TreeSet<>();
            for (long t = sU; t < eU; t += TRANSITION_CADENCE_MICROS) samples.add(t);
            for (MappedFrame f : vc.frames) addInside(samples, f.timelinePts(), sU, eU);
            for (MappedFrame f : rc.frames) addInside(samples, f.timelinePts(), sU, eU);
            blended += samples.size();
            if (blended > MAX_BLENDED_FRAMES) {
                throw new Unsupported(Reason.UNSUPPORTED_TRANSITION, "transition blended frame count exceeds bound");
            }
            Long[] ts = samples.toArray(new Long[0]);
            for (int k = 0; k < ts.length; k++) {
                long t = ts[k];
                long next = k + 1 < ts.length ? ts[k + 1] : eU;
                a.out.add(new OutFrame(new Time(t, MICROS_PER_SECOND), new Time(next - t, MICROS_PER_SECOND), ci,
                        currentFrame(vc, t), ci + 1, currentFrame(rc, t), t - sU, d));
            }
        }
    }

    private static void addInside(java.util.TreeSet<Long> samples, Time pts, long sU, long eU) {
        long u = scaled(pts, MICROS_PER_SECOND).longValueExact();
        if (u > sU && u < eU) samples.add(u);
    }

    private static int currentFrame(VideoClip c, long micros) {
        int idx = 0;
        for (int i = 0; i < c.frames.size(); i++) {
            if (scaled(c.frames.get(i).timelinePts(), MICROS_PER_SECOND).longValueExact() <= micros) idx = i;
        }
        return idx;
    }

    // ------------------------------------------------------------------------------------- helpers

    private static Time time(String s) {
        int slash = s.indexOf('/');
        return new Time(Long.parseLong(s.substring(0, slash)), Long.parseLong(s.substring(slash + 1)));
    }

    private static double toDouble(Time t) {
        return new BigDecimal(t.numerator()).divide(new BigDecimal(t.denominator()), 12, java.math.RoundingMode.HALF_EVEN)
                .doubleValue();
    }

    private static BigInteger scaled(Time t, long unitsPerSecond) {
        BigInteger u = BigInteger.valueOf(unitsPerSecond);
        BigInteger[] qr = BigInteger.valueOf(t.numerator()).multiply(u).divideAndRemainder(BigInteger.valueOf(t.denominator()));
        return qr[1].signum() == 0 ? qr[0] : null;
    }

    private static Time requireExact(Time t, long unitsPerSecond, String unit) {
        if (scaled(t, unitsPerSecond) == null) {
            throw new Unsupported(Reason.UNSUPPORTED_TIME_PRECISION, "time " + t + " is not a whole number of " + unit);
        }
        return t;
    }

    private static BigInteger millis(Time t) { return scaled(t, 1000); }

    private static String micros(Time t) {
        requireExact(t, MICROS_PER_SECOND, "microseconds");
        return decimal(scaled(t, MICROS_PER_SECOND), 6);
    }

    private static String nanos(Time t) {
        requireExact(t, 1_000_000_000L, "nanoseconds");
        return decimal(scaled(t, 1_000_000_000L), 9);
    }

    private static String decimal(BigInteger units, int fraction) {
        return new BigDecimal(units, fraction).toPlainString();
    }

    private static String webVtt(List<CaptionCue> cues) {
        StringBuilder sb = new StringBuilder("WEBVTT\n\n");
        int n = 1;
        for (CaptionCue c : cues) {
            sb.append(n++).append('\n').append(stamp(c.start)).append(" --> ").append(stamp(c.end)).append('\n')
                    .append(c.text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("\n\n");
        }
        return sb.toString();
    }

    private static String stamp(Time t) {
        long ms = millis(t).longValueExact();
        return String.format("%02d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000);
    }


    /** Decodes an 8-bit RGB/RGBA PNG to packed 0xRRGGBB, or returns null when it is not exactly representable. */
    private static int[] decodeRgb(byte[] png, int clip, int frame, Map<Long, int[]> cache) {
        long key = ((long) clip << 32) | frame;
        if (cache.containsKey(key)) return cache.get(key);
        int[] result = null;
        if (png.length > 26 && png[24] == 8 && (png[25] == 2 || png[25] == 6)) {
            try {
                java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
                if (img != null) {
                    int w = img.getWidth(), h = img.getHeight();
                    int[] px = new int[w * h];
                    boolean opaque = true;
                    for (int y = 0; y < h && opaque; y++) {
                        for (int x = 0; x < w; x++) {
                            int argb = img.getRGB(x, y);
                            if ((argb >>> 24) != 255) { opaque = false; break; }
                            px[y * w + x] = argb & 0xFFFFFF;
                        }
                    }
                    if (opaque) result = px;
                }
            } catch (IOException | RuntimeException e) {
                result = null;
            }
        }
        cache.put(key, result);
        return result;
    }

    private static byte[] encodeBlend(int[] left, int[] right, long num, long den, int width, int height)
            throws IOException {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(width, height,
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        long half = den / 2;
        for (int i = 0; i < left.length; i++) {
            int l = left[i], r = right[i], out = 0;
            for (int shift = 16; shift >= 0; shift -= 8) {
                long lc = (l >> shift) & 255, rc = (r >> shift) & 255;
                out |= (int) (((den - num) * lc + num * rc + half) / den) << shift;
            }
            img.setRGB(i % width, i / width, out);
        }
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        if (!javax.imageio.ImageIO.write(img, "png", bytes)) throw new IOException("png writer unavailable");
        return bytes.toByteArray();
    }

    private static final byte[] PNG_SIG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

    /** Validates the PNG through the module codec and returns {width, height}. */
    private static int[] validatePng(byte[] png, int index) {
        if (png.length < 33 || !java.util.Arrays.equals(java.util.Arrays.copyOf(png, 8), PNG_SIG)) {
            throw new IllegalArgumentException("not a PNG");
        }
        ByteBuffer b = ByteBuffer.wrap(png).order(ByteOrder.BIG_ENDIAN);
        int width = b.getInt(16);
        int height = b.getInt(20);
        if (width < 1 || height < 1 || width > TemporalVideoRestoration.MAX_FRAME_DIMENSION
                || height > TemporalVideoRestoration.MAX_FRAME_DIMENSION) {
            throw new IllegalArgumentException("PNG geometry out of bounds");
        }
        PngFrameCodec.decode(png, new PngFrameCodec.FrameMetadata(Math.min(index, TemporalVideoRestoration.MAX_FRAMES - 1),
                0, width, height, new TemporalVideoRestoration.Roi(0, 0, width, height)));
        return new int[] {width, height};
    }

    private record WavInfo(int rate, int channels, long frames) { }

    private static String audioFileName(int index, int count) {
        return count == 1 ? "audio.wav" : "audio" + index + ".wav";
    }

    /** Trims and serially concatenates clips. No gap filling, overlap, resampling, or mixing is performed. */
    private static String audioConcatFilter(List<ClipLine> clips, List<Integer> inputIndexes) {
        if (clips.size() < 2 || clips.size() != inputIndexes.size()) {
            throw new IllegalArgumentException("audio concat requires matching multi-clip inputs");
        }
        List<String> filters = new ArrayList<>(clips.size() + 1);
        StringBuilder concatInputs = new StringBuilder();
        for (int i = 0; i < clips.size(); i++) {
            ClipLine clip = clips.get(i);
            filters.add("[" + inputIndexes.get(i) + ":a:0]atrim=start=" + nanos(clip.sourceStart)
                    + ":end=" + nanos(clip.sourceEnd) + ",asetpts=PTS-STARTPTS[aseg" + i + "]");
            concatInputs.append("[aseg").append(i).append(']');
        }
        filters.add(concatInputs + "concat=n=" + clips.size() + ":v=0:a=1[audioout]");
        return String.join(";", filters);
    }

    private static long sampleFrame(Time time, int rate) {
        BigInteger[] samplePosition = BigInteger.valueOf(time.numerator()).multiply(BigInteger.valueOf(rate))
                .divideAndRemainder(BigInteger.valueOf(time.denominator()));
        if (samplePosition[1].signum() != 0 || samplePosition[0].signum() < 0
                || samplePosition[0].bitLength() > 63) {
            throw new IllegalArgumentException("time is not an exact non-negative audio sample position");
        }
        return samplePosition[0].longValueExact();
    }

    private static WavInfo parseWav(byte[] data) {
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (data.length < 44 || b.getInt(0) != 0x46464952 || b.getInt(8) != 0x45564157) {
            throw new IllegalArgumentException("not RIFF/WAVE");
        }
        int pos = 12;
        int rate = -1, channels = -1;
        while (pos <= data.length - 8) {
            int id = b.getInt(pos);
            long size = b.getInt(pos + 4) & 0xFFFFFFFFL;
            int body = pos + 8;
            if (id == 0x20746d66) { // "fmt "
                if (size < 16 || body + 16 > data.length) throw new IllegalArgumentException("bad fmt");
                int tag = b.getShort(body) & 0xFFFF;
                channels = b.getShort(body + 2) & 0xFFFF;
                rate = b.getInt(body + 4);
                long byteRate = b.getInt(body + 8) & 0xFFFFFFFFL;
                int blockAlign = b.getShort(body + 12) & 0xFFFF;
                int bits = b.getShort(body + 14) & 0xFFFF;
                if (tag != 1 || bits != 16 || channels < 1 || channels > 2 || rate < 8000) {
                    throw new IllegalArgumentException("only 16-bit PCM mono/stereo is supported");
                }
                int expectedBlockAlign = channels * Short.BYTES;
                long expectedByteRate = (long) rate * expectedBlockAlign;
                if (blockAlign != expectedBlockAlign || expectedByteRate > 0xFFFFFFFFL
                        || byteRate != expectedByteRate) {
                    throw new IllegalArgumentException("inconsistent PCM byte rate or block alignment");
                }
            } else if (id == 0x61746164) { // "data"
                if (rate < 0) throw new IllegalArgumentException("data before fmt");
                if (body + size > data.length) throw new IllegalArgumentException("truncated data chunk");
                long blockAlign = 2L * channels;
                if (size % blockAlign != 0) throw new IllegalArgumentException("partial PCM sample frame");
                long frames = size / blockAlign;
                if (frames == 0) throw new IllegalArgumentException("empty audio");
                return new WavInfo(rate, channels, frames);
            }
            pos = (int) Math.min(Integer.MAX_VALUE, body + size + (size & 1));
        }
        throw new IllegalArgumentException("no data chunk");
    }

    private Result refuse(Outcome outcome, Reason reason, String detail) {
        return new Result(outcome, reason, detail, null, null, null, 0, ffmpegVersion, ffprobeVersion, null, 0, null);
    }

    private Result fail(Reason reason, String detail) {
        return refuse(Outcome.FAILED, reason, detail);
    }

    private static Result withStderr(Result r, BoundedProcessRunner.Result run) {
        return new Result(r.outcome, r.reason, r.detail, null, null, null, 0, r.ffmpegVersion, r.ffprobeVersion, null,
                run.stderrBytes(), run.stderrSha256());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256File(Path file) throws IOException {
        MessageDigest d = sha256Digest();
        try (var in = Files.newInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) d.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(d.digest());
    }

    private static void deleteTree(Path root) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes at) throws IOException {
                    Files.deleteIfExists(f);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // best effort; the directory is private to this render
        }
    }
}
