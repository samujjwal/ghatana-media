package com.ghatana.media.production.rendering;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static com.ghatana.media.production.rendering.QualityComparisonAndOptimization.optimize;
import static com.ghatana.media.production.rendering.QualityComparisonAndOptimization.undo;

import com.ghatana.media.production.rendering.BoundedProcessRunner.CancellationSource;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer.ClipSource;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer.Config;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer.Outcome;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer.Reason;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer.SourceProvider;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Caption;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Clip;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Graph;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.MappedFrame;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Modality;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Plan;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Time;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Transition;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.TransitionKind;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.AuthorityDecision;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.AuthorityStatus;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.Budget;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.CandidatePort;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.OptimizationAttempt;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.QualityDisposition;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.ReferenceRequest;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.Revision;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.RevisionId;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.RightsAuthority;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.RgbFrame;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.Run;
import com.ghatana.media.production.rendering.QualityComparisonAndOptimization.TimeBase;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real-FFmpeg tests. The executables come from -Dghatana.media.ffmpeg / GHATANA_MEDIA_FFMPEG (and the matching
 * ...ffprobe variables), falling back to ~/.local/bin; tests are skipped with a reason when no working tool exists.
 */
class FfmpegMultitrackRendererTest {
    private static final Map<String, String> ENV = Map.of("PATH", "/usr/bin:/bin");
    private static Path ffmpeg;
    private static Path ffprobe;

    @TempDir Path tmp;

    @BeforeAll
    static void locateTools() {
        ffmpeg = locate("ghatana.media.ffmpeg", "GHATANA_MEDIA_FFMPEG", "ffmpeg");
        ffprobe = locate("ghatana.media.ffprobe", "GHATANA_MEDIA_FFPROBE", "ffprobe");
    }

    private static Path locate(String prop, String env, String name) {
        List<String> candidates = new ArrayList<>();
        if (System.getProperty(prop) != null) candidates.add(System.getProperty(prop));
        if (System.getenv(env) != null) candidates.add(System.getenv(env));
        candidates.add(System.getProperty("user.home") + "/.local/bin/" + name);
        for (String c : candidates) {
            Path p = Path.of(c);
            if (!p.isAbsolute() || !Files.isExecutable(p)) continue;
            try {
                Process proc = new ProcessBuilder(p.toString(), "-version").redirectErrorStream(true).start();
                proc.getInputStream().readAllBytes();
                if (proc.waitFor() == 0) return p;
            } catch (IOException | InterruptedException ignored) {
                // try next candidate
            }
        }
        return null;
    }

    private static void requireTools() {
        assumeTrue(ffmpeg != null && ffprobe != null,
                "SKIPPED: no working ffmpeg/ffprobe (set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE)");
    }

    // ------------------------------------------------------------------------------- fixtures

    private static final int[] RED = {255, 0, 0}, GREEN = {0, 255, 0}, BLUE = {0, 0, 255}, WHITE = {255, 255, 255};

    private static byte[] png(int w, int h, int[] rgb) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int v = (rgb[0] << 16) | (rgb[1] << 8) | rgb[2];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, v);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** 48 kHz mono 16-bit: silence until 0.4 s, 1 kHz tone afterwards, 1.0 s total. */
    private static byte[] wav() {
        int rate = 48000, n = rate;
        ByteBuffer b = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + n * 2).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2).putShort((short) 2)
                .putShort((short) 16).put("data".getBytes()).putInt(n * 2);
        for (int i = 0; i < n; i++) {
            b.putShort((short) (i < rate * 4 / 10 ? 0 : Math.round(16000 * Math.sin(2 * Math.PI * 1000.0 * i / rate))));
        }
        return b.array();
    }

    private static byte[] silentWav(int rate, int channels, int frames) {
        int dataBytes = frames * channels * Short.BYTES;
        ByteBuffer b = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        int blockAlign = channels * Short.BYTES;
        b.put("RIFF".getBytes()).putInt(36 + dataBytes).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16)
                .putShort((short) 1).putShort((short) channels).putInt(rate).putInt(rate * blockAlign)
                .putShort((short) blockAlign).putShort((short) 16).put("data".getBytes()).putInt(dataBytes);
        while (b.hasRemaining()) b.put((byte) 0);
        return b.array();
    }

    private static String sha(byte[]... parts) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) d.update(p);
            return HexFormat.of().formatHex(d.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Time t(long n, long d) { return new Time(n, d); }

    private static final class Fixture implements SourceProvider {
        final Map<String, List<byte[]>> video = new HashMap<>();
        final Map<String, byte[]> audio = new HashMap<>();
        final List<Clip> clips = new ArrayList<>();
        final List<Caption> captions = new ArrayList<>();
        final List<Transition> transitions = new ArrayList<>();
        long budget = 50L * 1024 * 1024;

        Fixture video(String id, Time tl, Time ss, Time se, List<Time> pts, List<byte[]> pngs) {
            video.put(id, pngs);
            clips.add(new Clip(id, Modality.VIDEO, "art-" + id, "v1", sha(pngs.toArray(new byte[0][])), tl, ss, se, pts));
            return this;
        }

        Fixture audio(String id, Time ss, Time se, byte[] wav) {
            return audio(id, t(0, 1), ss, se, wav);
        }

        Fixture audio(String id, Time timelineStart, Time ss, Time se, byte[] wav) {
            audio.put(id, wav);
            clips.add(new Clip(id, Modality.AUDIO, "art-" + id, "v1", sha(wav), timelineStart, ss, se, List.of(ss)));
            return this;
        }

        Plan plan() {
            return MultitrackRenderPlanner.plan(new Graph(clips, captions, transitions, budget)).plan();
        }

        @Override public List<byte[]> readVideoFrames(ClipSource clip) { return video.get(clip.clipId()); }
        @Override public byte[] readAudio(ClipSource clip) { return audio.get(clip.clipId()); }
    }

    /** red 0-0.2, green 0.2-0.3 | blue 0.3-0.4, white 0.4-0.6 (second clip's source clock starts at 10 s). */
    private static Fixture standard(boolean withAudio, boolean withCaptions) throws IOException {
        Fixture f = new Fixture();
        f.video("a", t(0, 1), t(0, 1), t(3, 10), List.of(t(0, 1), t(1, 5)),
                List.of(png(64, 48, RED), png(64, 48, GREEN)));
        f.video("b", t(3, 10), t(10, 1), t(103, 10), List.of(t(10, 1), t(101, 10)),
                List.of(png(64, 48, BLUE), png(64, 48, WHITE)));
        if (withAudio) f.audio("m", t(1, 10), t(7, 10), wav());
        if (withCaptions) {
            f.captions.add(new Caption("c1", t(1, 10), t(1, 4), "Hello"));
            f.captions.add(new Caption("c2", t(7, 20), t(11, 20), "A & B"));
        }
        return f;
    }

    private Path root() throws IOException {
        Path r = Files.createDirectories(tmp.resolve("tmp-root"));
        return r;
    }

    private Config config(Duration renderTimeout) throws IOException {
        return new Config(ffmpeg, ffprobe, root(), ENV, Duration.ofSeconds(30), renderTimeout, true);
    }

    private FfmpegMultitrackRenderer renderer() throws IOException {
        return new FfmpegMultitrackRenderer(config(Duration.ofSeconds(120)));
    }

    private Path out() throws IOException { return Files.createDirectories(tmp.resolve("out")); }

    private void assertTempEmpty() throws IOException {
        try (var s = Files.list(tmp.resolve("tmp-root"))) {
            assertThat(s.toList()).as("per-render temp directory is cleaned up").isEmpty();
        }
    }

    private static int[] colourAt(Path mp4, double seconds, Path scratch) throws Exception {
        Path png = scratch.resolve("frame-" + seconds + ".png");
        // Resample to a 100 fps constant rate (previous frame is held), so output frame n shows the picture on
        // screen at t = (n - 1) / 100. -ss would instead return the first frame whose PTS is >= the seek time.
        int n = (int) Math.round(seconds * 100) + 1;
        Process p = new ProcessBuilder(ffmpeg.toString(), "-v", "error", "-i", mp4.toString(), "-map", "0:v:0",
                "-r", "100", "-fps_mode", "cfr", "-frames:v", String.valueOf(n), "-f", "image2", "-update", "1",
                png.toString()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertThat(p.waitFor()).isZero();
        BufferedImage img = ImageIO.read(png.toFile());
        int rgb = img.getRGB(img.getWidth() / 2, img.getHeight() / 2);
        return new int[] {(rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255};
    }

    private static void assertColour(int[] actual, int[] expected) {
        for (int i = 0; i < 3; i++) assertThat(Math.abs(actual[i] - expected[i])).as("channel " + i + " of " + List.of(actual[0], actual[1], actual[2])).isLessThanOrEqualTo(16);
    }

    private static double[] audioRms(Path mp4, double from, double to) throws Exception {
        Process p = new ProcessBuilder(ffmpeg.toString(), "-v", "error", "-i", mp4.toString(), "-map", "0:a:0", "-f", "s16le",
                "-ac", "1", "-ar", "48000", "-").start();
        byte[] pcm = p.getInputStream().readAllBytes();
        assertThat(p.waitFor()).isZero();
        ByteBuffer b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        int a = (int) (from * 48000), z = Math.min((int) (to * 48000), pcm.length / 2);
        double sum = 0;
        for (int i = a; i < z; i++) { double s = b.getShort(i * 2); sum += s * s; }
        return new double[] {Math.sqrt(sum / Math.max(1, z - a)), pcm.length / 2.0 / 48000};
    }

    private static long qualityTicks(Time timelinePts) {
        long tenths = Math.multiplyExact(timelinePts.numerator(), 10);
        if (tenths % timelinePts.denominator() != 0) throw new IllegalArgumentException("fixture PTS is not exact at 10 Hz");
        return tenths / timelinePts.denominator();
    }

    private static byte[] rgb(BufferedImage image) {
        byte[] pixels = new byte[image.getWidth() * image.getHeight() * 3];
        int offset = 0;
        for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
            int value = image.getRGB(x, y);
            pixels[offset++] = (byte) (value >> 16);
            pixels[offset++] = (byte) (value >> 8);
            pixels[offset++] = (byte) value;
        }
        return pixels;
    }

    private static byte[] solidRgb(int width, int height, int[] colour) {
        byte[] pixels = new byte[width * height * 3];
        for (int i = 0; i < width * height; i++) {
            pixels[i * 3] = (byte) colour[0];
            pixels[i * 3 + 1] = (byte) colour[1];
            pixels[i * 3 + 2] = (byte) colour[2];
        }
        return pixels;
    }

    private static List<RgbFrame> qualityFrames(List<byte[]> pixels, List<MappedFrame> mappedFrames,
            int width, int height) {
        if (pixels.size() != mappedFrames.size()) throw new IllegalArgumentException("pixel/PTS count mismatch");
        List<RgbFrame> frames = new ArrayList<>();
        for (int i = 0; i < pixels.size(); i++) {
            frames.add(new RgbFrame(i, width, height, qualityTicks(mappedFrames.get(i).timelinePts()), pixels.get(i)));
        }
        return List.copyOf(frames);
    }

    private static List<RgbFrame> sourceQualityFrames(Fixture fixture, List<MappedFrame> mappedFrames) throws IOException {
        List<byte[]> pixels = new ArrayList<>();
        for (MappedFrame mapped : mappedFrames) {
            byte[] encoded = fixture.video.get(mapped.clipId()).get(mapped.frameIndex());
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(encoded));
            pixels.add(rgb(image));
        }
        return qualityFrames(pixels, mappedFrames, 64, 48);
    }

    private List<RgbFrame> decodeQualityFrames(Path mp4, List<MappedFrame> mappedFrames) throws Exception {
        Path stderr = tmp.resolve("quality-decode.stderr");
        Process process = new ProcessBuilder(ffmpeg.toString(), "-v", "error", "-i", mp4.toString(),
                "-map", "0:v:0", "-fps_mode", "passthrough", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1")
                .redirectError(stderr.toFile()).start();
        byte[] decoded = process.getInputStream().readAllBytes();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("FFmpeg RGB decode exceeded 30 seconds");
        }
        assertThat(process.exitValue()).as(Files.readString(stderr)).isZero();
        int frameBytes = 64 * 48 * 3;
        assertThat(decoded.length).isEqualTo(mappedFrames.size() * frameBytes);
        List<byte[]> pixels = new ArrayList<>();
        for (int offset = 0; offset < decoded.length; offset += frameBytes) {
            pixels.add(Arrays.copyOfRange(decoded, offset, offset + frameBytes));
        }
        return qualityFrames(pixels, mappedFrames, 64, 48);
    }

    private String ffprobeText(Path mp4, String entries) throws Exception {
        Process p = new ProcessBuilder(ffprobe.toString(), "-v", "error", "-of", "compact", "-show_entries", entries, mp4.toString()).start();
        String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).isZero();
        return s;
    }

    // ----------------------------------------------------------------------------------- positive

    @Test
    void repeatedMultitrackRendersProduceIdenticalBytes() throws Exception {
        requireTools();
        // Nonuniform RGB frames exercise the color conversion used by the MP4 replay path.
        List<byte[]> patterns = new ArrayList<>();
        for (int frame = 0; frame < 13; frame++) {
            BufferedImage image = new BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int rgb = (((x + frame * 7) & 255) << 16)
                            | (((y * 2 + frame * 11) & 255) << 8) | ((x + y + frame * 3) & 255);
                    image.setRGB(x, y, rgb);
                }
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            assertThat(ImageIO.write(image, "png", bytes)).isTrue();
            patterns.add(bytes.toByteArray());
        }
        List<byte[]> frames = new ArrayList<>();
        List<Time> pts = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            frames.add(patterns.get(i % patterns.size()));
            pts.add(t(i, 10));
        }
        Fixture fixture = new Fixture().video("v", t(0, 1), t(0, 1), t(65, 10), pts, frames)
                .audio("a", t(0, 1), t(65, 10), silentWav(24_000, 1, 156_000));
        fixture.captions.add(new Caption("c1", t(0, 1), t(7, 2), "Fundación"));
        fixture.captions.add(new Caption("c2", t(7, 2), t(65, 10), "Música"));
        Plan plan = fixture.plan();
        FfmpegMultitrackRenderer renderer = renderer();
        String first = null;
        for (int i = 0; i < 4; i++) {
            Path output = Files.createDirectory(tmp.resolve("repeat-" + i));
            var result = renderer.render(plan, fixture, output, null);
            assertThat(result.outcome()).as(result.toString()).isEqualTo(Outcome.COMPLETED);
            String digest = sha(Files.readAllBytes(result.outputPath()));
            if (first == null) first = digest;
            else assertThat(digest).as("identical render bytes on attempt %s", i).isEqualTo(first);
        }
        assertTempEmpty();
    }

    @Test
    void rendersPlayableMp4WithVariableFrameTimesAudioAndCaptionsAndVerifiesIt() throws Exception {
        requireTools();
        Fixture f = standard(true, true);
        Plan plan = f.plan();
        var r = renderer().render(plan, f, out(), null);

        assertThat(r.outcome()).as(r.toString()).isEqualTo(Outcome.COMPLETED);
        assertThat(r.ffmpegVersion()).startsWith("ffmpeg version ");
        assertThat(r.ffprobeVersion()).startsWith("ffprobe version ");
        var v = r.verification();
        assertThat(v.streamCount()).isEqualTo(3);
        assertThat(v.videoCodec()).isEqualTo("h264");
        assertThat(v.audioCodec()).isEqualTo("aac");
        assertThat(v.subtitleCodec()).isEqualTo("mov_text");
        assertThat(v.videoFrameCount()).isEqualTo(4);
        assertThat(v.captionCueCount()).isEqualTo(2);
        assertThat(v.videoPtsExact()).isTrue();
        assertThat(v.containerDurationSeconds()).isBetween(0.6 - v.toleranceSeconds(), 0.6 + v.toleranceSeconds());
        assertThat(r.outputSha256()).isEqualTo(sha(Files.readAllBytes(r.outputPath())));
        assertThat(r.outputBytes()).isEqualTo(Files.size(r.outputPath())).isGreaterThan(0);
        assertThat(r.outputPath().getFileName().toString()).isEqualTo(plan.manifestSha256() + ".mp4");
        assertTempEmpty();

        // video frames land on the planned PTS with the planned colours
        assertColour(colourAt(r.outputPath(), 0.1, tmp), RED);
        assertColour(colourAt(r.outputPath(), 0.24, tmp), GREEN);
        assertColour(colourAt(r.outputPath(), 0.35, tmp), BLUE);
        assertColour(colourAt(r.outputPath(), 0.5, tmp), WHITE);

        // audio: silence for the first 0.3 s (source 0.1..0.4), tone afterwards (source 0.4..0.7 -> timeline 0.3..0.6)
        assertThat(audioRms(r.outputPath(), 0.05, 0.25)[0]).isLessThan(300);
        assertThat(audioRms(r.outputPath(), 0.36, 0.55)[0]).isGreaterThan(6000);

        // captions: sidecar and embedded cues share timing
        String vtt = Files.readString(r.captionsSidecarPath());
        assertThat(vtt).contains("00:00:00.100 --> 00:00:00.250\nHello", "00:00:00.350 --> 00:00:00.550\nA &amp; B");
        String subs = ffprobeText(r.outputPath(), "stream=index,codec_type:packet=stream_index,pts_time,duration_time,size");
        List<String> cuePackets = subs.lines().filter(l -> l.startsWith("packet|stream_index=2|"))
                .filter(l -> !l.endsWith("size=2")).toList();
        assertThat(cuePackets).hasSize(2);
        List<String> cueStarts = cuePackets.stream().map(l -> l.split("pts_time=")[1].split("\\|")[0]).toList();
        assertThat(Double.parseDouble(cueStarts.get(0))).isEqualTo(0.1, org.assertj.core.data.Offset.offset(0.002));
        assertThat(Double.parseDouble(cueStarts.get(1))).isEqualTo(0.35, org.assertj.core.data.Offset.offset(0.002));
        List<String> cueDurations = cuePackets.stream().map(l -> l.split("duration_time=")[1].split("\\|")[0]).toList();
        assertThat(Double.parseDouble(cueDurations.get(0))).isEqualTo(0.15, org.assertj.core.data.Offset.offset(0.002));
        assertThat(Double.parseDouble(cueDurations.get(1))).isEqualTo(0.20, org.assertj.core.data.Offset.offset(0.002));
    }

    @Test
    void rejectsSubtitleCueDurationMismatchBeforePublication() throws Exception {
        requireTools();
        Fixture f = standard(false, true);
        Path corruptedPacketMarker = tmp.resolve("subtitle-cue-duration-corrupted");
        Path corruptingProbe = corruptSubtitleDurationFfprobe(corruptedPacketMarker);
        FfmpegMultitrackRenderer renderer = new FfmpegMultitrackRenderer(new Config(ffmpeg, corruptingProbe, root(), ENV,
                Duration.ofSeconds(30), Duration.ofSeconds(120), true));

        var result = renderer.render(f.plan(), f, out(), null);

        assertThat(Files.exists(corruptedPacketMarker)).as("the probe wrapper altered a subtitle cue packet").isTrue();
        assertThat(result.outcome()).as(result.toString()).isEqualTo(Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(Reason.VERIFICATION_FAILED);
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void rejectsUnavailableProbeTimingBeforePublication() throws Exception {
        requireTools();
        Fixture valid = standard(true, false);
        var accepted = renderer().render(valid.plan(), valid, out(), null);
        assertThat(accepted.outcome()).as(accepted.toString()).isEqualTo(Outcome.COMPLETED);
        Files.delete(accepted.outputPath());
        for (String field : List.of("container", "video-duration", "video-start", "audio-duration", "audio-start")) {
            Path script = tmp.resolve("invalid-probe-" + field + ".sh");
            String condition = field.equals("container") ? "/^format[|]/"
                    : field.startsWith("video") ? "/^stream[|].*codec_type=video[|]/" : "/^stream[|].*codec_type=audio[|]/";
            String key = field.endsWith("start") ? "start_time" : "duration";
            Files.writeString(script, "#!/bin/sh\n"
                    + "if [ \"$1\" = \"-version\" ]; then exec \"" + ffprobe + "\" \"$@\"; fi\n"
                    + "output=$(\"" + ffprobe + "\" \"$@\") || exit $?\n"
                    + "printf '%s\\n' \"$output\" | awk '" + condition
                    + " { sub(/[|]" + key + "=[^|]*/, \"|" + key + "=NaN\") } { print }'\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
            Fixture f = standard(true, false);
            var renderer = new FfmpegMultitrackRenderer(new Config(ffmpeg, script, root(), ENV,
                    Duration.ofSeconds(30), Duration.ofSeconds(120), true));
            var result = renderer.render(f.plan(), f, out(), null);
            assertThat(result.reason()).as(field + ": " + result).isEqualTo(Reason.VERIFICATION_FAILED);
            assertThat(out()).isEmptyDirectory();
            assertTempEmpty();
        }
    }

    @Test
    void rendersVideoOnlyAsSingleStream() throws Exception {
        requireTools();
        Fixture f = standard(false, false);
        var r = renderer().render(f.plan(), f, out(), null);
        assertThat(r.outcome()).as(r.toString()).isEqualTo(Outcome.COMPLETED);
        assertThat(r.verification().streamCount()).isEqualTo(1);
        assertThat(r.captionsSidecarPath()).isNull();
        assertTempEmpty();
    }

    @Test
    void realRenderedMp4CanBeMeasuredAndUndoneWithoutClaimingImprovement() throws Exception {
        requireTools();
        Fixture fixture = standard(false, false);
        Plan plan = fixture.plan();
        var rendered = renderer().render(plan, fixture, out(), null);

        assertThat(rendered.outcome()).as(rendered.toString()).isEqualTo(Outcome.COMPLETED);
        assertThat(rendered.verification().videoFrameCount()).isEqualTo(4);
        assertThat(rendered.verification().videoPtsExact()).isTrue();
        List<MappedFrame> mappedFrames = plan.frameMap().stream()
                .sorted(Comparator.comparing(MappedFrame::timelinePts)).toList();
        assertThat(mappedFrames.stream().map(frame -> qualityTicks(frame.timelinePts())).toList())
                .containsExactly(0L, 2L, 3L, 4L);

        List<RgbFrame> sourceFrames = sourceQualityFrames(fixture, mappedFrames);
        List<RgbFrame> candidateFrames = decodeQualityFrames(rendered.outputPath(), mappedFrames);
        List<byte[]> goldenPixels = List.of(solidRgb(64, 48, RED), solidRgb(64, 48, GREEN),
                solidRgb(64, 48, BLUE), solidRgb(64, 48, WHITE));
        List<RgbFrame> referenceFrames = qualityFrames(goldenPixels, mappedFrames, 64, 48);

        List<byte[]> encodedSourceFrames = mappedFrames.stream()
                .map(frame -> fixture.video.get(frame.clipId()).get(frame.frameIndex())).toList();
        String qualityOperation = "media.operation.capability.media-quality-bounded-optimize";
        RevisionId sourceId = new RevisionId("fixture-tenant", "fixture-owner", "source-graph", "v1",
                sha(encodedSourceFrames.toArray(new byte[0][])));
        Revision source = new Revision(sourceId, new TimeBase(1, 10), sourceFrames);
        RevisionId candidateId = new RevisionId("fixture-tenant", "fixture-owner", "rendered-mp4", "v1",
                rendered.outputSha256());
        Revision candidate = new Revision(candidateId, new TimeBase(1, 10), candidateFrames);
        RevisionId referenceId = new RevisionId("fixture-tenant", "fixture-owner", "hard-coded-golden", "v1",
                sha(goldenPixels.toArray(new byte[0][])));
        Revision reference = new Revision(referenceId, new TimeBase(1, 10), referenceFrames);
        CandidatePort outputObservation = new CandidatePort() {
            @Override public boolean supports(String operationId) { return qualityOperation.equals(operationId); }
            @Override public OptimizationAttempt optimize(String operationId, Revision input, int attempt, Budget bounds) {
                return OptimizationAttempt.available(candidate);
            }
        };
        Budget bounds = new Budget(100_000, 1_000_000, 1);
        RightsAuthority sourceRights = (id, purpose) -> sourceId.equals(id) && qualityOperation.equals(purpose)
                ? new AuthorityDecision(AuthorityStatus.ALLOWED, "source-rights-v1")
                : new AuthorityDecision(AuthorityStatus.DENIED, "");
        RightsAuthority referenceRights = (id, purpose) -> referenceId.equals(id) && "fixture-golden-reference".equals(purpose)
                ? new AuthorityDecision(AuthorityStatus.ALLOWED, "fixture-reference-rights-v1")
                : new AuthorityDecision(AuthorityStatus.DENIED, "");
        Optional<ReferenceRequest> referenceRequest = Optional.of(new ReferenceRequest(referenceId, "fixture-golden-reference"));

        Run run = optimize(qualityOperation, source, sourceRights, outputObservation, 1, bounds,
                referenceRequest, referenceRights, id -> reference);
        Run replay = optimize(qualityOperation, source, sourceRights, outputObservation, 1, bounds,
                referenceRequest, referenceRights, id -> reference);

        assertThat(run.status()).isEqualTo(QualityComparisonAndOptimization.RunStatus.COMPLETED);
        var report = run.report().orElseThrow();
        assertThat(report.reference()).contains(referenceId);
        assertThat(report.budget()).isEqualTo(bounds);
        assertThat(report.reportSha256()).isEqualTo(replay.report().orElseThrow().reportSha256());
        var comparison = report.comparisons().getFirst();
        assertThat(comparison.sourcePsnr().status()).isEqualTo(QualityComparisonAndOptimization.MetricStatus.EXACT_MATCH);
        assertThat(comparison.sourceSsim().value()).hasValue(1.0);
        assertThat(comparison.psnr().status()).isNotEqualTo(QualityComparisonAndOptimization.MetricStatus.UNAVAILABLE);
        assertThat(comparison.ssim().status()).isNotEqualTo(QualityComparisonAndOptimization.MetricStatus.UNAVAILABLE);
        assertThat(comparison.disposition()).isEqualTo(QualityDisposition.NOT_IMPROVED);
        assertThat(undo(run, sourceId)).isSameAs(source);
    }

    @Test
    void pipelineReportsAdmissionAndAvailabilityToThePlanner() throws Exception {
        requireTools();
        var pipeline = renderer();
        assertThat(pipeline.admitted()).isTrue();
        assertThat(pipeline.available()).isTrue();
        var missing = new FfmpegMultitrackRenderer(new Config(Path.of("/nonexistent/ffmpeg"), ffprobe, root(), ENV,
                Duration.ofSeconds(5), Duration.ofSeconds(5), true));
        assertThat(missing.available()).isFalse();
    }

    // ----------------------------------------------------------------------------------- negatives

    @Test
    void missingExecutableIsUnavailable() throws Exception {
        Fixture f = standard(false, false);
        var r = new FfmpegMultitrackRenderer(new Config(Path.of("/nonexistent/ffmpeg"), Path.of("/nonexistent/ffprobe"),
                root(), ENV, Duration.ofSeconds(5), Duration.ofSeconds(5), true)).render(f.plan(), f, out(), null);
        assertThat(r.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(r.reason()).isEqualTo(Reason.TOOL_UNAVAILABLE);
        assertThat(r.outputPath()).isNull();
        assertTempEmpty();
    }

    @Test
    void notAdmittedPipelineRendersNothing() throws Exception {
        Fixture f = standard(false, false);
        var r = new FfmpegMultitrackRenderer(new Config(Path.of("/nonexistent/ffmpeg"), Path.of("/nonexistent/ffprobe"),
                root(), ENV, Duration.ofSeconds(5), Duration.ofSeconds(5), false)).render(f.plan(), f, out(), null);
        assertThat(r.outcome()).isEqualTo(Outcome.NOT_ADMITTED);
        assertThat(r.reason()).isEqualTo(Reason.PIPELINE_NOT_ADMITTED);
    }

    /** A fake ffmpeg that answers capability probes with the real tool and then behaves as given. */
    private Path fakeFfmpeg(String renderBehaviour) throws IOException {
        Path script = tmp.resolve("fake-ffmpeg-" + System.nanoTime() + ".sh");
        Files.writeString(script, "#!/bin/sh\ncase \"$1\" in -version|-hide_banner) exec " + ffmpeg + " \"$@\";; esac\n"
                + renderBehaviour + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    /** A real ffprobe wrapper that pauses verification so publication races can be controlled. */
    private Path gatedFfprobe(Path reached, Path release) throws IOException {
        Path script = tmp.resolve("gated-ffprobe-" + System.nanoTime() + ".sh");
        Files.writeString(script, "#!/bin/sh\n"
                + "if [ \"$1\" = \"-version\" ]; then exec \"" + ffprobe + "\" \"$@\"; fi\n"
                + ": > \"" + reached + "\"\n"
                + "while [ ! -e \"" + release + "\" ]; do sleep 0.01; done\n"
                + "exec \"" + ffprobe + "\" \"$@\"\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    /** Changes one embedded caption packet duration in verification output while preserving real ffprobe data. */
    private Path corruptSubtitleDurationFfprobe(Path corruptedPacketMarker) throws IOException {
        Path script = tmp.resolve("corrupt-subtitle-duration-ffprobe-" + System.nanoTime() + ".sh");
        Files.writeString(script, "#!/bin/sh\n"
                + "if [ \"$1\" = \"-version\" ]; then exec \"" + ffprobe + "\" \"$@\"; fi\n"
                + "output=$(\"" + ffprobe + "\" \"$@\") || exit $?\n"
                + "case \"$*\" in *packet=stream_index,pts,duration,size*)\n"
                + "  printf '%s\\n' \"$output\" | awk 'BEGIN { changed = 0 } "
                + "/^packet\\|stream_index=1\\|/ && $0 !~ /\\|size=2$/ && !changed { sub(/\\|duration=[^|]*/, \"|duration=999999\"); changed = 1 } "
                + "{ print } END { if (changed) system(\"touch " + corruptedPacketMarker + "\") }'\n"
                + "  ;;\n"
                + "*) printf '%s\\n' \"$output\" ;;\n"
                + "esac\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private static boolean alive(long pid) {
        try {
            String stat = Files.readString(Path.of("/proc/" + pid + "/stat"));
            return !stat.substring(stat.lastIndexOf(')') + 2).startsWith("Z");
        } catch (IOException gone) {
            return false;
        }
    }

    private static void assertEventuallyDead(Path pidFile) throws Exception {
        assertThat(pidFile).exists();
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (alive(pid) && System.nanoTime() < deadline) Thread.sleep(50);
        assertThat(alive(pid)).as("grandchild process was killed with the process tree").isFalse();
    }

    @Test
    void timeoutKillsTheWholeProcessTree() throws Exception {
        requireTools();
        Path pidFile = tmp.resolve("child.pid");
        Path fake = fakeFfmpeg("sleep 60 &\necho $! > " + pidFile + "\nwait");
        Fixture f = standard(false, false);
        var r = new FfmpegMultitrackRenderer(new Config(fake, ffprobe, root(), ENV, Duration.ofSeconds(30),
                Duration.ofMillis(700), true)).render(f.plan(), f, out(), null);
        assertThat(r.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(r.reason()).isEqualTo(Reason.TIMEOUT);
        assertEventuallyDead(pidFile);
        assertTempEmpty();
        assertThat(out()).isEmptyDirectory();
    }

    @Test
    void cancellationStopsTheRenderAndKillsTheTree() throws Exception {
        requireTools();
        Path pidFile = tmp.resolve("child2.pid");
        Path fake = fakeFfmpeg("sleep 60 &\necho $! > " + pidFile + "\nwait");
        Fixture f = standard(false, false);
        CancellationSource cancel = new CancellationSource();
        new Thread(() -> {
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!Files.exists(pidFile) && System.nanoTime() < deadline) Thread.sleep(20);
                Thread.sleep(200);
            } catch (InterruptedException ignored) { }
            cancel.cancel();
        }).start();
        long start = System.nanoTime();
        var r = new FfmpegMultitrackRenderer(new Config(fake, ffprobe, root(), ENV, Duration.ofSeconds(30),
                Duration.ofSeconds(60), true)).render(f.plan(), f, out(), cancel);
        assertThat(r.outcome()).isEqualTo(Outcome.CANCELLED);
        assertThat(r.reason()).isEqualTo(Reason.CANCELLED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
        assertEventuallyDead(pidFile);
        assertTempEmpty();
    }

    @Test
    void outputBudgetIsEnforced() throws Exception {
        requireTools();
        Fixture f = standard(true, true);
        f.budget = 1_000;
        var r = renderer().render(f.plan(), f, out(), null);
        assertThat(r.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(r.reason()).isEqualTo(Reason.OUTPUT_BUDGET_EXCEEDED);
        assertThat(r.outputPath()).isNull();
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void stagingBudgetCountsCumulativelyAndCleansPartialStagingWithoutPublishing() throws Exception {
        requireTools();
        Fixture f = standard(false, false);
        long budget = f.video.get("a").get(0).length;
        Config bounded = new Config(ffmpeg, ffprobe, root(), ENV, Duration.ofSeconds(30),
                Duration.ofSeconds(30), true, budget);

        var result = new FfmpegMultitrackRenderer(bounded).render(f.plan(), f, out(), null);

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(Reason.STAGING_BUDGET_EXCEEDED);
        assertThat(result.outputPath()).isNull();
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void toolStderrIsCountedAndDigestedButNeverSurfaced() throws Exception {
        requireTools();
        Path fake = fakeFfmpeg("echo SECRET-STDERR-MARKER-/home/someone/private >&2\nexit 1");
        Fixture f = standard(false, false);
        var r = new FfmpegMultitrackRenderer(new Config(fake, ffprobe, root(), ENV, Duration.ofSeconds(30),
                Duration.ofSeconds(30), true)).render(f.plan(), f, out(), null);
        assertThat(r.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(r.reason()).isEqualTo(Reason.PROCESS_FAILED);
        assertThat(r.toolStderrBytes()).isGreaterThan(0);
        assertThat(r.toolStderrSha256()).hasSize(64);
        assertThat(r.toString()).doesNotContain("SECRET-STDERR-MARKER").doesNotContain("/home/someone");
    }

    private static final int[] GREEN_BLUE_MID = {0, 128, 128};

    private static Fixture crossfadeFixture(TransitionKind kind, Time start, Time duration) throws IOException {
        Fixture f = new Fixture();
        f.video("a", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        f.video("b", t(1, 5), t(0, 1), t(2, 5), List.of(t(0, 1)), List.of(png(64, 48, BLUE)));
        f.transitions.add(new Transition("x", "a", "b", kind, start, duration));
        return f;
    }

    private FfmpegMultitrackRenderer.Result renderNoTools(Fixture f) throws Exception {
        return new FfmpegMultitrackRenderer(new Config(Path.of("/nonexistent/ffmpeg"), Path.of("/nonexistent/ffprobe"),
                root(), ENV, Duration.ofSeconds(5), Duration.ofSeconds(5), true)).render(f.plan(), f, out(), null);
    }

    @Test
    void crossfadeNotEqualToTheClipOverlapIsTypedUnsupported() throws Exception {
        // overlap is [0.2, 0.4); a transition over only [0.2, 0.3) would need an unrepresented tail
        var r = renderNoTools(crossfadeFixture(TransitionKind.CROSSFADE, t(1, 5), t(1, 10)));
        assertThat(r.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(r.reason()).isEqualTo(Reason.UNSUPPORTED_TRANSITION);
    }

    @Test
    void wipeIsTypedUnsupported() throws Exception {
        var r = renderNoTools(crossfadeFixture(TransitionKind.WIPE, t(1, 5), t(1, 5)));
        assertThat(r.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(r.reason()).isEqualTo(Reason.UNSUPPORTED_TRANSITION);
    }

    @Test
    void crossfadeBetweenNonConsecutiveOrSubMicrosecondClipsIsTypedUnsupported() throws Exception {
        Fixture f = new Fixture();
        f.video("a", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        f.video("b", t(1, 5), t(0, 1), t(2, 5), List.of(t(0, 1)), List.of(png(64, 48, BLUE)));
        // right/left reversed: not a join of consecutive clips in timeline order
        f.transitions.add(new Transition("x", "b", "a", TransitionKind.CROSSFADE, t(1, 5), t(1, 5)));
        assertThat(renderNoTools(f).reason()).isEqualTo(Reason.UNSUPPORTED_TRANSITION);
        Fixture g = new Fixture();
        g.video("a", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        g.video("b", t(1, 5), t(0, 1), t(2, 5), List.of(t(0, 1)), List.of(png(64, 48, BLUE)));
        g.transitions.add(new Transition("x", "a", "b", TransitionKind.CROSSFADE, t(1, 5), t(1, 5)));
        // sanity: same shape is accepted by analysis (fails later only because the tools are absent)
        assertThat(renderNoTools(g).reason()).isEqualTo(Reason.TOOL_UNAVAILABLE);
    }

    @Test
    void crossfadeRendersExactBlendFramesAndPurePicturesOutsideTheInterval() throws Exception {
        requireTools();
        Fixture f = crossfadeFixture(TransitionKind.CROSSFADE, t(1, 5), t(1, 5));
        Plan plan = f.plan();
        var r = renderer().render(plan, f, out(), null);
        assertThat(r.outcome()).as(r.toString()).isEqualTo(Outcome.COMPLETED);
        var v = r.verification();
        // pure A [0,0.2), blends at 0.20 0.24 0.28 0.32 0.36 (alpha 0..0.8), pure B [0.4,0.6)
        assertThat(v.videoFrameCount()).isEqualTo(7);
        assertThat(v.videoPtsExact()).isTrue();
        assertThat(v.expectedDurationSeconds()).isEqualTo(0.6);
        assertThat(v.containerDurationSeconds()).isBetween(0.6 - v.toleranceSeconds(), 0.6 + v.toleranceSeconds());
        assertTempEmpty();

        assertColour(colourAt(r.outputPath(), 0.1, tmp), RED);
        assertColour(colourAt(r.outputPath(), 0.19, tmp), RED);
        assertColour(colourAt(r.outputPath(), 0.21, tmp), RED);                 // alpha 0: the pure left picture
        assertColour(colourAt(r.outputPath(), 0.25, tmp), new int[] {204, 0, 51});   // alpha 0.2
        assertColour(colourAt(r.outputPath(), 0.29, tmp), new int[] {153, 0, 102});  // alpha 0.4
        assertColour(colourAt(r.outputPath(), 0.33, tmp), new int[] {102, 0, 153});  // alpha 0.6
        assertColour(colourAt(r.outputPath(), 0.37, tmp), new int[] {51, 0, 204});   // alpha 0.8
        assertColour(colourAt(r.outputPath(), 0.41, tmp), BLUE);
        assertColour(colourAt(r.outputPath(), 0.55, tmp), BLUE);
        // mid-transition pixel lies strictly between the two source colours
        int[] mid = colourAt(r.outputPath(), 0.295, tmp);
        assertThat(mid[0]).isBetween(30, 225);
        assertThat(mid[2]).isBetween(30, 225);

        // independent PTS check with ffprobe: exact multiples of 40 ms inside the transition
        String pts = ffprobeText(r.outputPath(), "packet=stream_index,pts_time");
        assertThat(pts).contains("pts_time=0.000000", "pts_time=0.200000", "pts_time=0.240000", "pts_time=0.360000",
                "pts_time=0.400000");
    }

    @Test
    void crossfadeHonoursSourceFramesInsideTheIntervalAndChainsTwoTransitions() throws Exception {
        requireTools();
        Fixture f = new Fixture();
        // a: red 0-0.3 then green 0.3-0.4; b: blue 0.2-0.6 (single frame); c: white 0.4 .. 0.7
        f.video("a", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1), t(3, 10)),
                List.of(png(64, 48, RED), png(64, 48, GREEN)));
        f.video("b", t(1, 5), t(0, 1), t(2, 5), List.of(t(0, 1)), List.of(png(64, 48, BLUE)));
        f.video("c", t(1, 2), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, WHITE)));
        f.transitions.add(new Transition("x", "a", "b", TransitionKind.CROSSFADE, t(1, 5), t(1, 5)));
        f.transitions.add(new Transition("y", "b", "c", TransitionKind.CROSSFADE, t(1, 2), t(1, 10)));
        // b spans 0.2-0.6 but c starts at 0.5 and must end b: fixture invariant check below
        Plan plan = f.plan();
        var r = renderer().render(plan, f, out(), null);
        assertThat(r.outcome()).as(r.toString()).isEqualTo(Outcome.COMPLETED);
        assertThat(r.verification().videoPtsExact()).isTrue();
        // at 0.30 the left picture has switched to green: blend(green, blue, 0.5)
        assertColour(colourAt(r.outputPath(), 0.31, tmp), GREEN_BLUE_MID);
        assertColour(colourAt(r.outputPath(), 0.45, tmp), BLUE);
        assertColour(colourAt(r.outputPath(), 0.65, tmp), WHITE);
        int[] second = colourAt(r.outputPath(), 0.55, tmp);
        assertThat(second[0]).isBetween(30, 225);
        assertThat(second[1]).isBetween(30, 225);
    }

    @Test
    void unsupportedGraphShapesAreRefusedWithTypedReasons() throws Exception {
        Config cfg = new Config(Path.of("/nonexistent/ffmpeg"), Path.of("/nonexistent/ffprobe"), root(), ENV,
                Duration.ofSeconds(5), Duration.ofSeconds(5), true);
        var r = new FfmpegMultitrackRenderer(cfg);

        // video gap: second clip starts after a hole
        Fixture gap = new Fixture();
        gap.video("a", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        gap.video("b", t(3, 10), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, BLUE)));
        assertThat(r.render(gap.plan(), gap, out(), null).reason()).isEqualTo(Reason.UNSUPPORTED_VIDEO_TIMELINE);

        // overlapping video clips
        Fixture overlap = new Fixture();
        overlap.video("a", t(0, 1), t(0, 1), t(3, 10), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        overlap.video("b", t(1, 10), t(0, 1), t(3, 10), List.of(t(0, 1)), List.of(png(64, 48, BLUE)));
        assertThat(r.render(overlap.plan(), overlap, out(), null).reason()).isEqualTo(Reason.UNSUPPORTED_VIDEO_TIMELINE);

        // VFR boundary that is not a whole number of microseconds
        Fixture vfr = new Fixture();
        vfr.video("a", t(0, 1), t(0, 1), t(1, 1), List.of(t(0, 1), t(1, 3)),
                List.of(png(64, 48, RED), png(64, 48, BLUE)));
        var vr = r.render(vfr.plan(), vfr, out(), null);
        assertThat(vr.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(vr.reason()).isEqualTo(Reason.UNSUPPORTED_TIME_PRECISION);

        // graphic layers
        Fixture graphic = new Fixture();
        graphic.video("a", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        graphic.clips.add(new Clip("g", Modality.GRAPHIC, "art-g", "v1", sha(new byte[] {1}), t(0, 1), t(0, 1), t(1, 5),
                List.of(t(0, 1))));
        assertThat(r.render(graphic.plan(), graphic, out(), null).reason()).isEqualTo(Reason.UNSUPPORTED_GRAPHIC_CLIP);

        // two audio clips
        Fixture audio2 = new Fixture();
        audio2.video("a", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        audio2.audio("m1", t(0, 1), t(1, 5), wav());
        audio2.audio("m2", t(0, 1), t(1, 5), wav());
        assertThat(r.render(audio2.plan(), audio2, out(), null).reason()).isEqualTo(Reason.UNSUPPORTED_AUDIO_LAYOUT);

        // audio gaps are not filled with implicit silence
        Fixture audioGap = new Fixture();
        audioGap.video("a", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1), t(1, 5)),
                List.of(png(64, 48, RED), png(64, 48, BLUE)));
        audioGap.audio("m1", t(0, 1), t(0, 1), t(1, 5), wav());
        audioGap.audio("m2", t(3, 10), t(0, 1), t(1, 10), wav());
        assertThat(r.render(audioGap.plan(), audioGap, out(), null).reason())
                .isEqualTo(Reason.UNSUPPORTED_AUDIO_LAYOUT);

        // audio overlap would require an undefined mix policy
        Fixture audioOverlap = new Fixture();
        audioOverlap.video("a", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1), t(1, 5)),
                List.of(png(64, 48, RED), png(64, 48, BLUE)));
        audioOverlap.audio("m1", t(0, 1), t(0, 1), t(1, 5), wav());
        audioOverlap.audio("m2", t(1, 10), t(0, 1), t(1, 10), wav());
        assertThat(r.render(audioOverlap.plan(), audioOverlap, out(), null).reason())
                .isEqualTo(Reason.UNSUPPORTED_AUDIO_LAYOUT);

        // overlapping captions
        Fixture caps = new Fixture();
        caps.video("a", t(0, 1), t(0, 1), t(1, 2), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        caps.captions.add(new Caption("c1", t(0, 1), t(1, 4), "one"));
        caps.captions.add(new Caption("c2", t(1, 8), t(1, 2), "two"));
        assertThat(r.render(caps.plan(), caps, out(), null).reason()).isEqualTo(Reason.UNSUPPORTED_CAPTIONS);
        assertThat(out()).isEmptyDirectory();
    }

    @Test
    void contiguousSampleAlignedAudioClipsAreConcatenatedWithoutMixing() throws Exception {
        requireTools();
        Fixture fixture = new Fixture();
        fixture.video("v", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1), t(1, 5)),
                List.of(png(64, 48, RED), png(64, 48, BLUE)));
        fixture.audio("tone", t(0, 1), t(2, 5), t(3, 5), wav());
        fixture.audio("silence", t(1, 5), t(0, 1), t(1, 5), wav());

        var result = renderer().render(fixture.plan(), fixture, out(), null);

        assertThat(result.outcome()).as(result.toString()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.verification().audioCodec()).isEqualTo("aac");
        assertThat(audioRms(result.outputPath(), 0.05, 0.15)[0]).isGreaterThan(1_000);
        assertThat(audioRms(result.outputPath(), 0.25, 0.35)[0]).isLessThan(200);
        assertTempEmpty();
    }

    @Test
    void rejectsMisalignedAndMismatchedAudioSlicesBeforeEncoding() throws Exception {
        requireTools();
        Fixture misaligned = new Fixture();
        misaligned.video("v", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1), t(1, 5)),
                List.of(png(64, 48, RED), png(64, 48, BLUE)));
        misaligned.audio("first", t(0, 1), t(1, 100_000), t(1, 5), wav());
        misaligned.audio("second", t(19_999, 100_000), t(0, 1), t(1, 5), wav());
        var invalid = renderer().render(misaligned.plan(), misaligned, out(), null);
        assertThat(invalid.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(invalid.reason()).isEqualTo(Reason.SOURCE_INVALID);
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();

        Fixture mismatched = new Fixture();
        mismatched.video("v", t(0, 1), t(0, 1), t(2, 5), List.of(t(0, 1), t(1, 5)),
                List.of(png(64, 48, RED), png(64, 48, BLUE)));
        mismatched.audio("first", t(0, 1), t(0, 1), t(1, 5), wav());
        mismatched.audio("second", t(1, 5), t(0, 1), t(1, 5), silentWav(44_100, 1, 44_100));
        var unsupported = renderer().render(mismatched.plan(), mismatched, out(), null);
        assertThat(unsupported.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(unsupported.reason()).isEqualTo(Reason.UNSUPPORTED_AUDIO_FORMAT);
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void oddFrameGeometryIsRefusedNotScaled() throws Exception {
        requireTools();
        Fixture f = new Fixture();
        f.video("a", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(63, 48, RED)));
        var r = renderer().render(f.plan(), f, out(), null);
        assertThat(r.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(r.reason()).isEqualTo(Reason.UNSUPPORTED_FRAME_GEOMETRY);
        assertTempEmpty();
    }

    @Test
    void corruptOrMismatchedSourcesAreRejected() throws Exception {
        requireTools();
        // PNG signature but garbage body, digest matches the plan
        byte[] bad = new byte[200];
        System.arraycopy(png(64, 48, RED), 0, bad, 0, 33);
        Fixture corrupt = new Fixture();
        corrupt.video("a", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(bad));
        var r1 = renderer().render(corrupt.plan(), corrupt, out(), null);
        assertThat(r1.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(r1.reason()).isEqualTo(Reason.SOURCE_INVALID);

        // digest differs from the plan
        Fixture mismatch = standard(false, false);
        Plan plan = mismatch.plan();
        mismatch.video.put("a", List.of(png(64, 48, BLUE), png(64, 48, GREEN)));
        var r2 = renderer().render(plan, mismatch, out(), null);
        assertThat(r2.reason()).isEqualTo(Reason.SOURCE_DIGEST_MISMATCH);

        // unreadable source
        Fixture gone = standard(false, false);
        SourceProvider failing = new SourceProvider() {
            @Override public List<byte[]> readVideoFrames(ClipSource c) throws IOException { throw new IOException("boom"); }
            @Override public byte[] readAudio(ClipSource c) throws IOException { throw new IOException("boom"); }
        };
        assertThat(renderer().render(gone.plan(), failing, out(), null).reason()).isEqualTo(Reason.SOURCE_UNAVAILABLE);

        // truncated WAV whose digest matches
        byte[] wav = wav();
        byte[] truncated = java.util.Arrays.copyOf(wav, 100);
        Fixture badWav = new Fixture();
        badWav.video("a", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        badWav.audio("m", t(0, 1), t(1, 5), truncated);
        assertThat(renderer().render(badWav.plan(), badWav, out(), null).reason()).isEqualTo(Reason.SOURCE_INVALID);

        // frame count differs from the plan
        Fixture count = standard(false, false);
        Plan countPlan = count.plan();
        count.video.put("a", List.of(png(64, 48, RED)));
        assertThat(renderer().render(countPlan, count, out(), null).reason()).isEqualTo(Reason.SOURCE_INVALID);

        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void rejectsPcmWavWithInconsistentFrameLayout() throws Exception {
        requireTools();
        List<byte[]> malformed = new ArrayList<>();

        byte[] incorrectByteRate = wav();
        ByteBuffer.wrap(incorrectByteRate).order(ByteOrder.LITTLE_ENDIAN).putInt(28, 96_001);
        malformed.add(incorrectByteRate);

        byte[] incorrectBlockAlign = wav();
        ByteBuffer.wrap(incorrectBlockAlign).order(ByteOrder.LITTLE_ENDIAN).putShort(32, (short) 4);
        malformed.add(incorrectBlockAlign);

        byte[] partialSampleFrame = Arrays.copyOf(wav(), 44 + 48_000 * 2 + 2);
        ByteBuffer.wrap(partialSampleFrame).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(4, partialSampleFrame.length - 8)
                .putInt(40, 48_000 * 2 + 1);
        malformed.add(partialSampleFrame);

        for (byte[] audio : malformed) {
            Fixture fixture = new Fixture();
            fixture.video("v", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
            fixture.audio("a", t(0, 1), t(1, 5), audio);

            var result = renderer().render(fixture.plan(), fixture, out(), null);

            assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
            assertThat(result.reason()).isEqualTo(Reason.SOURCE_INVALID);
            assertThat(out()).isEmptyDirectory();
            assertTempEmpty();
        }
    }

    @Test
    void rejectsWavWithOversizedUnknownChunkWithoutEscapingAsRuntimeError() throws Exception {
        requireTools();
        byte[] malformed = new byte[44];
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes()).putInt(36).put("WAVE".getBytes())
                .put("JUNK".getBytes()).putInt(-1);
        Fixture fixture = new Fixture();
        fixture.video("v", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        fixture.audio("a", t(0, 1), t(1, 5), malformed);

        var result = renderer().render(fixture.plan(), fixture, out(), null);

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(Reason.SOURCE_INVALID);
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void rejectsOutOfFileAudioSourceIntervalWithoutOverflowingRationalBounds() throws Exception {
        requireTools();
        Fixture fixture = new Fixture();
        fixture.video("v", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        Time sourceEnd = t(Long.MAX_VALUE, 1_000_000_000L);
        Time sourceStart = t(Long.MAX_VALUE - 200_000_000L, 1_000_000_000L);
        fixture.audio("a", sourceStart, sourceEnd, wav());

        Path renderInvoked = tmp.resolve("ffmpeg-render-invoked");
        Path fake = fakeFfmpeg("touch \"" + renderInvoked + "\"\nexit 0");
        var result = new FfmpegMultitrackRenderer(new Config(fake, ffprobe, root(), ENV,
                Duration.ofSeconds(30), Duration.ofSeconds(30), true))
                .render(fixture.plan(), fixture, out(), null);

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(Reason.SOURCE_INVALID);
        assertThat(result.outputPath()).isNull();
        assertThat(renderInvoked).doesNotExist();
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void rejectsAudioSourceIntervalBeforeWavOriginBeforeInvokingFfmpeg() throws Exception {
        Fixture fixture = new Fixture();
        fixture.video("v", t(0, 1), t(0, 1), t(1, 5), List.of(t(0, 1)), List.of(png(64, 48, RED)));
        fixture.audio("a", t(-1, 10), t(1, 10), wav());

        Path ffmpegInvoked = tmp.resolve("ffmpeg-invoked");
        Path fakeFfmpeg = tmp.resolve("ffmpeg-must-not-run.sh");
        Files.writeString(fakeFfmpeg, "#!/bin/sh\n: > \"" + ffmpegInvoked + "\"\nexit 0\n");
        Files.setPosixFilePermissions(fakeFfmpeg, PosixFilePermissions.fromString("rwx------"));
        var result = new FfmpegMultitrackRenderer(new Config(fakeFfmpeg, Path.of("/not-used/ffprobe"), root(), ENV,
                Duration.ofSeconds(30), Duration.ofSeconds(30), true))
                .render(fixture.plan(), fixture, out(), null);

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(Reason.SOURCE_INVALID);
        assertThat(ffmpegInvoked).doesNotExist();
        assertThat(out()).isEmptyDirectory();
        assertTempEmpty();
    }

    @Test
    void existingOutputIsNeverOverwritten() throws Exception {
        requireTools();
        Fixture f = standard(false, false);
        Plan plan = f.plan();
        Path dir = out();
        assertThat(renderer().render(plan, f, dir, null).outcome()).isEqualTo(Outcome.COMPLETED);
        var again = renderer().render(plan, f, dir, null);
        assertThat(again.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(again.reason()).isEqualTo(Reason.OUTPUT_EXISTS);
    }

    @Test
    void captionPublishCollisionRollsBackTheAlreadyPublishedVideo() throws Exception {
        requireTools();
        Fixture f = standard(false, true);
        Plan plan = f.plan();
        Path directory = out();
        Path reachedVerification = tmp.resolve("ffprobe-reached");
        Path releaseVerification = tmp.resolve("ffprobe-release");
        Path fakeProbe = gatedFfprobe(reachedVerification, releaseVerification);
        var config = new Config(ffmpeg, fakeProbe, root(), ENV,
                Duration.ofSeconds(30), Duration.ofSeconds(120), true);
        var task = new FutureTask<>(() -> new FfmpegMultitrackRenderer(config)
                .render(plan, f, directory, null));
        Thread renderThread = new Thread(task, "renderer-publication-race-fixture");
        renderThread.setDaemon(true);
        renderThread.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(reachedVerification) && System.nanoTime() < deadline) Thread.sleep(10);
        Path finalVideo = directory.resolve(plan.manifestSha256() + ".mp4");
        Path finalCaptions = directory.resolve(plan.manifestSha256() + ".vtt");
        try {
            assertThat(reachedVerification).exists();
            Files.writeString(finalCaptions, "pre-existing sidecar");
        } finally {
            if (!Files.exists(releaseVerification)) Files.createFile(releaseVerification);
        }

        var result = task.get(120, TimeUnit.SECONDS);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(Reason.OUTPUT_EXISTS);
        assertThat(result.outputPath()).isNull();
        assertThat(finalVideo).doesNotExist();
        assertThat(Files.readString(finalCaptions)).isEqualTo("pre-existing sidecar");
        assertTempEmpty();
    }

    @Test
    void rollbackDoesNotDeleteAReplacementAtTheFinalVideoPath() throws Exception {
        Path target = tmp.resolve("final.mp4");
        Path replacement = tmp.resolve("replacement.mp4");
        Files.writeString(target, "this render published this inode");
        Object ownedFileKey = Files.readAttributes(target, BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS).fileKey();
        assumeTrue(ownedFileKey != null, "SKIPPED: filesystem does not expose file identity");

        Files.writeString(replacement, "another writer replaced the path");
        Files.move(replacement, target, StandardCopyOption.REPLACE_EXISTING);

        assertThat(FfmpegMultitrackRenderer.rollbackPublishedVideo(target, true, ownedFileKey)).isFalse();
        assertThat(Files.readString(target)).isEqualTo("another writer replaced the path");
    }

    @SuppressWarnings("unused")
    private static final class Dummy { }
}
