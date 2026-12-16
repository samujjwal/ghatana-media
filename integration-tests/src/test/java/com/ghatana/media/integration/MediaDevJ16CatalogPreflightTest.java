package com.ghatana.media.integration;

import com.ghatana.media.launcher.MediaDevJ16CatalogPreflight;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("integration")
class MediaDevJ16CatalogPreflightTest {
    @TempDir Path temporary;

    @Test
    void frozenCatalogSurvivesSourceChangesAndUsesTheRuntimeResolver() throws Exception {
        Path repo = Path.of("").toAbsolutePath();
        while (repo != null && !Files.isRegularFile(repo.resolve("config/development/verified-source-license-catalog.json"))) {
            repo = repo.getParent();
        }
        if (repo == null) throw new IllegalStateException("Media repository not found");
        Path source = temporary.resolve("source.json"), snapshot = temporary.resolve("snapshot.json");
        Files.copy(repo.resolve("config/development/verified-source-license-catalog.json"), source);
        MediaDevJ16SourceFixture.snapshotCatalog(source, snapshot);
        var environment = Map.of("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", snapshot.toString(),
                "MEDIA_DEV_LICENSE_EVIDENCE_ROOT", repo.toString());
        MediaDevJ16CatalogPreflight.verify(environment);
        Files.writeString(source, "{}");
        MediaDevJ16CatalogPreflight.verify(environment);
        assertThat(Files.readString(snapshot)).isNotEqualTo("{}");
        assertThatThrownBy(() -> MediaDevJ16CatalogPreflight.verify(Map.of(
                "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", source.toString(),
                "MEDIA_DEV_LICENSE_EVIDENCE_ROOT", environment.get("MEDIA_DEV_LICENSE_EVIDENCE_ROOT"))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
