package com.ghatana.audio.video.vision.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class DevFrameExtractionHostTest {
    @Test
    @Timeout(5)
    void shutdownClosesPeerAndWaitsForCleanupBeforeReturning() throws Exception {
        var worker = new DevFrameExtractionHost.Worker();
        var ready = new CountDownLatch(1);
        var closed = new AtomicBoolean();
        var cleaned = new AtomicBoolean();
        Thread thread = worker.start(() -> closed.set(true), () -> {
            ready.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException interrupted) {
                cleaned.set(closed.get());
            }
        });
        assertThat(ready.await(1, TimeUnit.SECONDS)).isTrue();
        worker.stop(Duration.ofSeconds(1));
        assertThat(thread.isAlive()).isFalse();
        assertThat(cleaned.get()).isTrue();
        assertThatThrownBy(() -> worker.start(() -> {}, () -> {})).isInstanceOf(IOException.class);
    }

    @Test
    @Timeout(5)
    void stuckWorkerCannotOverlapOrKeepHostAlive() throws Exception {
        var worker = new DevFrameExtractionHost.Worker();
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread thread = worker.start(() -> {}, () -> {
            ready.countDown();
            while (release.getCount() > 0) {
                try { release.await(); } catch (InterruptedException ignored) { /* stuck worker */ }
            }
        });
        try {
            assertThat(ready.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(thread.isDaemon()).isTrue();
            assertThatThrownBy(() -> worker.start(() -> {}, () -> {})).isInstanceOf(IOException.class);
            assertThat(worker.cancel(Duration.ofMillis(20))).isFalse();
            assertThatThrownBy(() -> worker.start(() -> {}, () -> {})).isInstanceOf(IOException.class);
        } finally {
            release.countDown();
            assertThat(thread.join(Duration.ofSeconds(1))).isTrue();
        }
        assertThatThrownBy(() -> worker.start(() -> {}, () -> {})).isInstanceOf(IOException.class);
    }

    @Test
    void requiresExplicitDevPinAndPrivateNewSocket(@TempDir Path root) throws Exception {
        Path dir = root.toRealPath();
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        Path socket = dir.resolve("frame.sock");
        String user = Files.getOwner(dir).getName();
        var env = new HashMap<String, String>();
        env.put("MEDIA_DEV_FRAME_SOCKET", socket.toString());
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        env.put("GHATANA_MEDIA_VISION_WORKER_IMAGE", "latest");
        assertThatThrownBy(() -> DevFrameExtractionHost.socketPath(env, user)).isInstanceOf(IOException.class);
        env.put("GHATANA_MEDIA_VISION_WORKER_IMAGE", "sha256:" + "a".repeat(64));
        assertThat(DevFrameExtractionHost.socketPath(env, user)).isEqualTo(socket);
        assertThatThrownBy(() -> DevFrameExtractionHost.socketPath(env, "other-" + user)).isInstanceOf(IOException.class);
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "production");
        assertThatThrownBy(() -> DevFrameExtractionHost.socketPath(env, user)).isInstanceOf(IOException.class);
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-x---"));
        assertThatThrownBy(() -> DevFrameExtractionHost.socketPath(env, user)).isInstanceOf(IOException.class);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        Files.createFile(socket);
        assertThatThrownBy(() -> DevFrameExtractionHost.socketPath(env, user)).isInstanceOf(IOException.class);
    }

    @Test
    void validatesSourceBeforeDispatchAndBindsExactFrameTimeAndDigest() throws Exception {
        byte[] source = {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] bmp = {'B', 'M', 42};
        var sha = MessageDigest.getInstance("SHA-256");
        var extractor = new VideoFrameExtractor() {
            int calls;
            Path workspace;
            @Override public List<ExtractedFrame> extractFrames(Path video, Path output, ExtractionConfig config)
                    throws IOException {
                calls++;
                workspace = video.getParent();
                assertThat(Files.readAllBytes(video)).isEqualTo(source);
                assertThat(config.getSourceFrameNumber()).isEqualTo(19);
                assertThat(config.getMaxFrames()).isOne();
                assertThat(config.getFormat()).isEqualTo("bmp");
                return List.of(new ExtractedFrame(Files.write(output.resolve("frame_0001.bmp"), bmp),
                        SourceMediaTimestamp.fromPts("3003", "1/90000"), 19));
            }
        };
        var bytes = new ByteArrayOutputStream();
        var input = new DataOutputStream(bytes);
        input.writeInt(0x4d464531);
        input.writeInt(19);
        input.writeInt(source.length);
        input.write(sha.digest(source));
        input.write(source);
        byte[] corrupt = bytes.toByteArray();
        corrupt[12] ^= 1;
        byte[] oversized = bytes.toByteArray();
        oversized[8] = 5;
        var result = new ByteArrayOutputStream();
        for (byte[] rejected : List.of(corrupt, oversized, java.util.Arrays.copyOf(corrupt, 16),
                java.util.Arrays.copyOf(bytes.toByteArray(), bytes.size() + 1))) {
            assertThatThrownBy(() -> DevFrameExtractionHost.exchange(new DataInputStream(new ByteArrayInputStream(rejected)),
                    new DataOutputStream(result), extractor)).isInstanceOf(IOException.class);
            assertThat(result.size()).isZero();
            assertThat(extractor.calls).isZero();
        }
        DevFrameExtractionHost.exchange(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())),
                new DataOutputStream(result), extractor);
        assertThat(extractor.calls).isOne();
        assertThat(extractor.workspace).doesNotExist();
        var response = new DataInputStream(new ByteArrayInputStream(result.toByteArray()));
        assertThat(response.readInt()).isEqualTo(0x4d464531);
        assertThat(response.readInt()).isEqualTo(19);
        assertThat(response.readNBytes(32)).isEqualTo(sha.digest(source));
        assertThat(response.readLong()).isEqualTo(3003L);
        assertThat(response.readLong()).isOne();
        assertThat(response.readLong()).isEqualTo(90000L);
        assertThat(response.readInt()).isEqualTo(bmp.length);
        assertThat(response.readNBytes(32)).isEqualTo(sha.digest(bmp));
        assertThat(response.readAllBytes()).isEqualTo(bmp);
    }
}
