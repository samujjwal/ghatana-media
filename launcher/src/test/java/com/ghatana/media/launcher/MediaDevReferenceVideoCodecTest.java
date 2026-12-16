package com.ghatana.media.launcher;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevReferenceVideoCodecTest {
    private static byte[] scene(Color background, Color subject, int x) throws Exception {
        var image = new BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(background);
        graphics.fillRect(0, 0, 320, 180);
        graphics.setColor(subject);
        graphics.fillRect(x, 40, 80, 90);
        graphics.dispose();
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    @Test
    void encodesRealDeterministicVideoAndMeasuresTheExactDecodedFrames() throws Exception {
        var codec = new MediaDevReferenceVideoCodec(
                Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFMPEG", "/usr/bin/ffmpeg")),
                Path.of(System.getenv().getOrDefault("MEDIA_DEV_RENDER_FFPROBE", "/usr/bin/ffprobe")));
        var scenes = List.of(scene(Color.BLACK, Color.YELLOW, 40), scene(Color.BLUE, Color.WHITE, 180));
        byte[] video = codec.encode(scenes);
        assertThat(video).isNotEmpty().isEqualTo(codec.encode(scenes));
        assertThat(codec.measure(video, scenes)).containsEntry("frameCount", 24).containsEntry("passed", true);
        assertThat(codec.measure(video, List.of(scenes.getLast(), scenes.getFirst()))).containsEntry("passed", false);
        assertThatThrownBy(() -> codec.measure(new byte[] {1, 2, 3}, scenes))
                .isInstanceOf(MediaDevReferenceSceneRuntime.RefSceneRefusedException.class);
        assertThatThrownBy(() -> codec.encode(List.of(scenes.getFirst())))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
