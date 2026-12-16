package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.audio.video.vision.tracking.VideoTimeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MediaDevDubVideoMuxerTest {
    @TempDir Path work;

    @Test void muxesAndIndependentlyDecodesTheExactSourceAndDub() throws Exception {
        Path ffmpeg = Path.of("/usr/bin/ffmpeg"), ffprobe = Path.of("/usr/bin/ffprobe");
        assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe));
        Path source = work.resolve("source.wav"), dub = work.resolve("dub.wav"), video = work.resolve("source.mp4");
        short[] original = new short[24000], translated = new short[24000];
        for (int i = 0; i < original.length; i++) {
            original[i] = (short) (3000 * Math.sin(i * .08));
            translated[i] = (short) (2000 * Math.sin(i * .13));
        }
        Files.write(source, MediaDevDubTiming.encodeWav(original));
        Files.write(dub, MediaDevDubTiming.encodeWav(translated));
        Path captions = work.resolve("captions.vtt");
        Files.writeString(captions, "WEBVTT\n\n00:00:00.000 --> 00:00:00.800\nBonjour\n\n", StandardCharsets.UTF_8);
        var generated = BoundedProcessRunner.run(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=c=blue:s=32x32:r=25:d=1", "-i", source.toString(), "-c:v", "mpeg4", "-c:a", "alac", "-shortest",
                "-y", video.toString()), work, Map.of(), Duration.ofSeconds(20), 1024, 8192,
                BoundedProcessRunner.CancellationToken.NEVER, video, 1024 * 1024);
        assertTrue(generated.succeeded());
        var measured = MediaDevDubVideoMuxer.muxVerified(ffmpeg, ffprobe, video, source, dub, captions,
                work.resolve("result.mp4"), "0".repeat(64), () -> { });
        assertEquals("MATCHED", measured.get("audioReadback"));
        assertEquals("MATCHED", measured.get("videoReadback"));
        assertEquals("MATCHED", measured.get("captionReadback"));
        assertEquals("MATCHED", measured.get("videoTimelineReadback"));
        assertEquals(25, measured.get("videoFrameCount"));
        MediaDevDubVideoMuxer.muxVerified(ffmpeg, ffprobe, video, source, dub, captions,
                work.resolve("other.mp4"), "1".repeat(64), () -> { });
        assertNotEquals(-1L, Files.mismatch(work.resolve("result.mp4"), work.resolve("other.mp4")));
        Files.write(source, MediaDevDubTiming.encodeWav(translated));
        assertThrows(IOException.class, () -> MediaDevDubVideoMuxer.muxVerified(ffmpeg, ffprobe, video, source, dub,
                captions, work.resolve("rejected.mp4"), "0".repeat(64), () -> { }));
    }

    @Test void comparesEveryPresentationInstantAcrossRationalTimeBases() throws Exception {
        var source = new VideoTimeline(32, 32, 1, 1000, List.of(
                new VideoTimeline.FrameTime(0, 0), new VideoTimeline.FrameTime(1, 40),
                new VideoTimeline.FrameTime(2, 95)), true);
        var equivalent = new VideoTimeline(32, 32, 1, 90000, List.of(
                new VideoTimeline.FrameTime(0, 0), new VideoTimeline.FrameTime(1, 3600),
                new VideoTimeline.FrameTime(2, 8550)), true);
        var shifted = new VideoTimeline(32, 32, 1, 90000, List.of(
                new VideoTimeline.FrameTime(0, 0), new VideoTimeline.FrameTime(1, 3601),
                new VideoTimeline.FrameTime(2, 8550)), true);
        MediaDevDubVideoMuxer.requireSameTimeline(source, equivalent);
        assertThrows(IOException.class, () -> MediaDevDubVideoMuxer.requireSameTimeline(source, shifted));
    }

    @Test void muxesThePinnedJ16SourceOnItsCompleteAudioClock() throws Exception {
        Path ffmpeg = Path.of("/usr/bin/ffmpeg"), ffprobe = Path.of("/usr/bin/ffprobe");
        assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe));
        Path root = Path.of("").toAbsolutePath();
        Path relative = Path.of("examples/media-reference-pack/j16-generated-stock-v2");
        while (root != null && !Files.isDirectory(root.resolve(relative))) root = root.getParent();
        assertNotNull(root, "J16 source root");
        Path source = root.resolve(relative);
        Path captions = work.resolve("captions.vtt");
        Files.writeString(captions, "WEBVTT\n\n00:00:00.000 --> 00:00:06.000\nStock narration\n\n");
        var measured = MediaDevDubVideoMuxer.muxVerified(ffmpeg, ffprobe, source.resolve("source.mp4"),
                source.resolve("stock-speech.wav"), source.resolve("stock-speech.wav"), captions,
                work.resolve("result.mp4"), "0".repeat(64), () -> { });
        assertEquals("MATCHED", measured.get("videoTimelineReadback"));
        assertEquals("MATCHED", measured.get("audioReadback"));
        assertEquals("MATCHED", measured.get("captionReadback"));
        assertEquals(65, measured.get("videoFrameCount"));
    }

    @Test void protectedDeploymentToolsMuxThePinnedJ16Source() throws Exception {
        String ffmpeg = System.getenv("MEDIA_DEV_RECORDER_FFMPEG");
        String ffprobe = System.getenv("MEDIA_DEV_RECORDER_FFPROBE");
        String ffmpegPin = System.getenv("MEDIA_DEV_RECORDER_FFMPEG_SHA256");
        String ffprobePin = System.getenv("MEDIA_DEV_RECORDER_FFPROBE_SHA256");
        assumeTrue(ffmpeg != null && ffprobe != null && ffmpegPin != null && ffprobePin != null,
                "protected deployment toolchain is not configured on this test host");
        Path root = Path.of("").toAbsolutePath();
        Path relative = Path.of("examples/media-reference-pack/j16-generated-stock-v2");
        while (root != null && !Files.isDirectory(root.resolve(relative))) root = root.getParent();
        assertNotNull(root, "J16 source root");
        Path source = root.resolve(relative);
        Path captions = work.resolve("captions.vtt");
        Files.writeString(captions, "WEBVTT\n\n00:00:00.000 --> 00:00:06.000\nStock narration\n\n");
        var muxer = new MediaDevDubVideoMuxer(Path.of(ffmpeg), Path.of(ffprobe), ffmpegPin, ffprobePin);
        var measured = muxer.mux(source.resolve("source.mp4"), source.resolve("stock-speech.wav"),
                source.resolve("stock-speech.wav"), captions, work.resolve("result.mp4"), "0".repeat(64), () -> { });
        assertEquals("MATCHED", measured.get("videoTimelineReadback"));
        assertEquals("MATCHED", measured.get("videoReadback"));
        assertEquals("MATCHED", measured.get("audioReadback"));
        assertEquals("MATCHED", measured.get("captionReadback"));
        assertEquals(65, measured.get("videoFrameCount"));
        var wrongPin = new MediaDevDubVideoMuxer(Path.of(ffmpeg), Path.of(ffprobe), "0".repeat(64), ffprobePin);
        assertThrows(IOException.class, () -> wrongPin.mux(source.resolve("source.mp4"), source.resolve("stock-speech.wav"),
                source.resolve("stock-speech.wav"), captions, work.resolve("rejected.mp4"), "0".repeat(64), () -> { }));
    }

    @Test void productionMuxRejectsUnpinnedTools() {
        var muxer = new MediaDevDubVideoMuxer(Path.of("/usr/bin/ffmpeg"), Path.of("/usr/bin/ffprobe"), null, null);
        assertThrows(IOException.class, () -> muxer.mux(work.resolve("video"), work.resolve("source"),
                work.resolve("dub"), work.resolve("captions"), work.resolve("output"), "0".repeat(64), () -> { }));
    }
}
