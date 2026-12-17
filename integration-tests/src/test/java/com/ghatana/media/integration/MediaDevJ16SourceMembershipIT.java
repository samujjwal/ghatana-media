package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Path;

/** Checks the isolated J16 owner's live Shared membership without loading models. */
@Tag("integration")
@Testcontainers
class MediaDevJ16SourceMembershipIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Test
    void ownerHasCurrentTranslationAndUploadScopes(@TempDir Path services) throws Exception {
        try (var fixture = new MediaDevJ16SourceFixture(POSTGRES, services)) {
            // The constructor checks each exact scope through the live Shared gateway.
        }
    }
}
