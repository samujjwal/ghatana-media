package com.ghatana.media.integration;

import java.nio.file.Files;
import java.nio.file.Path;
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
        Process process = new ProcessBuilder("node", script, "--source-clip").directory(root.toFile()).inheritIO().start();
        try {
            int minutes = "1".equals(System.getenv("MEDIA_J23_MANAGED_POLICY")) ? 25 : 4;
            assertThat(process.waitFor(minutes, TimeUnit.MINUTES)).as("bounded installed J-23 clip").isTrue();
            assertThat(process.exitValue()).as("source-bound offline replay and receipt").isZero();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
