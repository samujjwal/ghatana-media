package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Source-free J-23 against the explicitly selected, running private Compose installation. */
@Tag("integration")
@EnabledIfEnvironmentVariable(named = "MEDIA_J23_CONTAINER", matches = "[a-f0-9]{64}")
class MediaDevInstalledOfflineEditIT {
    @Test
    void ownerReauthorizesOfflineSceneAndResolvesCompetingEdit(@TempDir Path work) throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        String script = "apps/media-experience-explorer/test/dev-installed-offline-edit.mjs";
        while (root != null && !Files.isRegularFile(root.resolve(script))) root = root.getParent();
        assertThat(root).as("installed journey driver root").isNotNull();
        MediaDevLiveFixtures.installPackedCli(root, work);
        var builder = new ProcessBuilder("node", script).directory(root.toFile()).inheritIO();
        builder.environment().put("MEDIA_J23_PACKED_CONSUMER", work.resolve("packed-cli/consumer/package.json").toString());
        Process process = builder.start();
        try {
            assertThat(process.waitFor(4, TimeUnit.MINUTES)).as("bounded installed J-23").isTrue();
            assertThat(process.exitValue()).as("installed offline replay, exact CAS and conflict readback").isZero();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
