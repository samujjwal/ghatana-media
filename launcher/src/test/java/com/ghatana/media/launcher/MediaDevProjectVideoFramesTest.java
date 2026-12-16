package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.BoundedProcessRunner;
import com.ghatana.media.production.rendering.FfmpegMultitrackRenderer;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner;
import com.ghatana.media.production.rendering.MultitrackRenderPlanner.Time;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MediaDevProjectVideoFramesTest {
    @TempDir Path temp;

    private FfmpegMultitrackRenderer.Config tools() {
        Path ffmpeg = Path.of("/usr/bin/ffmpeg");
        Path ffprobe = Path.of("/usr/bin/ffprobe");
        assumeTrue(Files.isExecutable(ffmpeg) && Files.isExecutable(ffprobe), "local FFmpeg and FFprobe required");
        return new FfmpegMultitrackRenderer.Config(ffmpeg, ffprobe, temp, Map.of(),
                Duration.ofSeconds(15), Duration.ofSeconds(30), true);
    }

    @Test
    void samplesMovingVideoAtExactSourceOffsetAndRejectsUnavailableInterval() throws Exception {
        var config = tools();
        Path mp4 = temp.resolve("source.mp4");
        var generated = BoundedProcessRunner.run(List.of(config.ffmpeg().toString(), "-nostdin", "-v", "error",
                "-f", "lavfi", "-i", "color=c=red:s=64x48:r=2:d=1",
                "-f", "lavfi", "-i", "color=c=blue:s=64x48:r=2:d=1",
                "-filter_complex", "[0:v][1:v]concat=n=2:v=1:a=0[v]", "-map", "[v]",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-y", mp4.toString()), temp, Map.of(),
                Duration.ofSeconds(30), 1024, 8192, BoundedProcessRunner.CancellationToken.NEVER, null, 0);
        assertThat(generated.succeeded()).as("test source encoding").isTrue();
        byte[] source = Files.readAllBytes(mp4);
        var frames = MediaDevProjectVideoFrames.decode(config, source, new Time(1, 2), new Time(3, 2),
                new Time(1, 1), 4, 64, 48);
        assertThat(frames.pts()).containsExactly(new Time(0, 1), new Time(1, 4), new Time(1, 2), new Time(3, 4));
        assertThat(frames.sourcePts().get(0)).isEqualTo(frames.sourcePts().get(1));
        assertThat(frames.sourcePts().get(2)).isGreaterThan(frames.sourcePts().get(1));
        int red = ImageIO.read(new ByteArrayInputStream(frames.pngs().get(0))).getRGB(20, 20);
        int blue = ImageIO.read(new ByteArrayInputStream(frames.pngs().get(2))).getRGB(20, 20);
        assertThat((red >> 16) & 255).isGreaterThan(red & 255);
        assertThat(blue & 255).isGreaterThan((blue >> 16) & 255);
        var zero = new Time(0, 1);
        var clip = new MultitrackRenderPlanner.Clip("video", MultitrackRenderPlanner.Modality.VIDEO,
                "source", "version", frames.sha256(), zero, zero, new Time(1, 1), frames.pts());
        var planned = MultitrackRenderPlanner.plan(new MultitrackRenderPlanner.Graph(
                List.of(clip), List.of(), List.of(), 8 * 1024 * 1024));
        assertThat(planned.outcome()).isEqualTo(MultitrackRenderPlanner.Outcome.PLAN_READY);
        var rendered = new FfmpegMultitrackRenderer(config).render(planned.plan(),
                new FfmpegMultitrackRenderer.SourceProvider() {
                    @Override public List<byte[]> readVideoFrames(FfmpegMultitrackRenderer.ClipSource ref) {
                        return frames.pngs();
                    }
                    @Override public byte[] readAudio(FfmpegMultitrackRenderer.ClipSource ref) {
                        throw new AssertionError("no audio source");
                    }
                }, temp, null);
        assertThat(rendered.outcome()).as(rendered.detail()).isEqualTo(FfmpegMultitrackRenderer.Outcome.COMPLETED);
        assertThat(rendered.verification().videoFrameCount()).isEqualTo(4);
        assertThat(rendered.verification().videoPtsExact()).isTrue();
        assertThatThrownBy(() -> MediaDevProjectVideoFrames.decode(config, source, new Time(1, 1),
                new Time(3, 1), new Time(2, 1), 4, 64, 48))
                .isInstanceOf(MediaDevProjectRenderRuntime.RenderNotSupportedException.class);
    }

    @Test
    void refusesRetimingAndOversizedFrameAllocationBeforeDecoding() {
        var config = tools();
        byte[] invalid = {1};
        assertThatThrownBy(() -> MediaDevProjectVideoFrames.decode(config, invalid, new Time(0, 1),
                new Time(2, 1), new Time(1, 1), 4, 64, 48))
                .isInstanceOf(MediaDevProjectRenderRuntime.RenderNotSupportedException.class)
                .hasMessageContaining("retimed");
        assertThatThrownBy(() -> MediaDevProjectVideoFrames.decode(config, invalid, new Time(0, 1),
                new Time(60, 1), new Time(60, 1), 100, 2048, 2048))
                .isInstanceOf(MediaDevProjectRenderRuntime.RenderNotSupportedException.class)
                .hasMessageContaining("limit");
    }
}
