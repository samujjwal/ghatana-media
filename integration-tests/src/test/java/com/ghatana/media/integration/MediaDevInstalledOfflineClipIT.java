package com.ghatana.media.integration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;

/** Installed J-23 clip journey on an explicitly selected owner project and source. */
@Tag("integration")
@EnabledIfEnvironmentVariable(named = "MEDIA_J23_CONTAINER", matches = "[a-f0-9]{64}")
class MediaDevInstalledOfflineClipIT {
    @Test
    void ownerReauthorizesExactSourceClipAcrossOfflineConflictAndLostReceipt() throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        String script = "apps/media-experience-explorer/test/dev-installed-offline-edit.mjs";
        while (root != null && !Files.isRegularFile(root.resolve(script))) root = root.getParent();
        assertThat(root).as("installed journey driver root").isNotNull();
        Process process = new ProcessBuilder("node", script, "--source-clip").directory(root.toFile())
                .redirectErrorStream(true).start();
        var diagnostic = CompletableFuture.supplyAsync(() -> {
            try (var output = process.getInputStream()) {
                String captured = new String(output.readNBytes(16384), StandardCharsets.UTF_8);
                output.transferTo(java.io.OutputStream.nullOutputStream());
                return captured.lines().filter(line -> line.startsWith("Installed offline edit failed at ")
                        || line.startsWith("J-23 clip preparation failed:")
                        || line.startsWith("OIDC control unavailable at ")
                        || line.startsWith("Track option unavailable: ")
                        || line.startsWith("Live workspace unavailable: "))
                        .map(line -> line.substring(0, Math.min(line.length(), 300))).findFirst().orElse("no stage diagnostic");
            } catch (java.io.IOException failure) {
                return "diagnostic stream unavailable";
            }
        });
        try {
            int minutes = "1".equals(System.getenv("MEDIA_J23_MANAGED_POLICY")) ? 25 : 4;
            assertThat(process.waitFor(minutes, TimeUnit.MINUTES)).as("bounded installed J-23 clip").isTrue();
            assertThat(process.exitValue()).as("source-bound offline replay and receipt: %s", diagnostic.get()).isZero();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
