package com.ghatana.audio.video.vision.video;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class DevFrameExtractionClientTest {
    @TempDir Path root;

    @Test void refusesProductionAndRequiredBroker() {
        for (String profile : new String[]{"production", "dev"}) {
            assertThatThrownBy(() -> DevFrameExtractionClient.configured(Map.of(
                    "MEDIA_RUNTIME_ENVIRONMENT", profile, "MEDIA_PROFILE", profile,
                    "MEDIA_DEV_FRAME_SOCKET", "/run/media/frames/extract.sock",
                    "GHATANA_MEDIA_VISION_OCI_BROKER_REQUIRED", Boolean.toString(profile.equals("dev")))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void requiresExactSourceOrdinalClockAndContentBeforePublication() throws Exception {
        byte[] source = new byte[32];
        byte[] bmp = new byte[54];
        bmp[0] = 'B';
        bmp[1] = 'M';
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(0x4d464531);
            out.writeInt(47);
            out.write(source);
            out.writeLong(1958);
            out.writeLong(1);
            out.writeLong(1000);
            out.writeInt(bmp.length);
            out.write(MessageDigest.getInstance("SHA-256").digest(bmp));
            out.write(bmp);
        }
        Path target = root.resolve("frames");
        for (int index : new int[]{0, 7, 8, 55, 64, 68, bytes.size() - 1}) {
            byte[] changed = bytes.toByteArray();
            changed[index] ^= 1;
            assertThatThrownBy(() -> DevFrameExtractionClient.readFrame(
                    new DataInputStream(new ByteArrayInputStream(changed)), 47, source, target))
                    .isInstanceOf(IOException.class);
            assertThat(target).doesNotExist();
        }
        var frame = DevFrameExtractionClient.readFrame(
                new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())), 47, source, target);
        assertThat(frame.getFrameNumber()).isEqualTo(47);
        assertThat(frame.getTimestampMs()).isEqualTo(1958);
        assertThat(java.nio.file.Files.readAllBytes(frame.getPath())).isEqualTo(bmp);
    }
}
