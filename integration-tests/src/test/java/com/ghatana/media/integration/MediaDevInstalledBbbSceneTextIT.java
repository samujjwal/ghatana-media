package com.ghatana.media.integration;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/** Real DI processing of licensed silent frames. Model observations do not establish accuracy or a J-06 answer. */
@Tag("integration")
@EnabledIfEnvironmentVariable(named = "MEDIA_A6_CONTAINER", matches = "[a-f0-9]{64}")
class MediaDevInstalledBbbSceneTextIT {
    private static final String DRIVER = "apps/media-experience-explorer/test/dev-installed-bbb-scene-text.mjs";
    private static final String SOURCE = "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/"
            + "prepared/big-buck-bunny-02401-02448-24fps-h264-crf32.mp4";
    private static final String SHA = "f8130cdbccae06da5267122719ad1a919fbbcb461f1334bd396c4599f4bf7e43";

    @Test
    void installedDocumentIntelligenceRecognizesExactLicensedCrops(@TempDir Path scratch) throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve(DRIVER))) root = root.getParent();
        assertThat(root).isNotNull();
        Path source = root.resolve(SOURCE);
        assertThat(sha(Files.readAllBytes(source))).isEqualTo(SHA);
        var driver = new ProcessBuilder("node", DRIVER).directory(root.toFile());
        driver.environment().put("MEDIA_A6_SOURCE_SHA", SHA);
        // Independent local digest check only. These pixels are never sent to Media or the DI worker.
        for (int ordinal : List.of(0, 24, 47)) {
            Path bmp = scratch.resolve("frame-" + ordinal + ".bmp");
            run(new ProcessBuilder(System.getenv("MEDIA_DEV_RENDER_FFMPEG"), "-nostdin", "-v", "error",
                    "-threads", "2", "-filter_threads", "1", "-i", source.toString(), "-map", "0:v:0",
                    "-vf", "select=eq(n\\," + ordinal + ")", "-frames:v", "1", bmp.toString())
                    .redirectError(ProcessBuilder.Redirect.INHERIT), 60);
            byte[] bytes = Files.readAllBytes(bmp);
            var image = ImageIO.read(new ByteArrayInputStream(bytes));
            assertThat(image.getWidth()).isEqualTo(640);
            assertThat(image.getHeight()).isEqualTo(360);
            var png = new ByteArrayOutputStream();
            assertThat(ImageIO.write(image.getSubimage(0, 0, 640, 360), "png", png)).isTrue();
            driver.environment().put("MEDIA_A6_FRAME_" + ordinal, sha(bytes) + ":" + sha(png.toByteArray()));
        }
        run(driver, 1500);
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void run(ProcessBuilder builder, int timeoutSeconds) throws Exception {
        var process = builder.start();
        try {
            assertThat(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)).as("bounded A6 check").isTrue();
            if (process.exitValue() == 0) {
                String summary = new String(process.getInputStream().readNBytes(512), java.nio.charset.StandardCharsets.UTF_8).strip();
                if (!summary.isEmpty()) System.out.println(summary);
            }
            String diagnostic = new String(process.getErrorStream().readNBytes(512), java.nio.charset.StandardCharsets.UTF_8).strip();
            assertThat(process.exitValue()).as(diagnostic.matches("Installed BBB scene-text check failed at [A-Za-z0-9 _,.\\-]+")
                    ? diagnostic : "Installed A6 driver or frame extraction").isZero();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
