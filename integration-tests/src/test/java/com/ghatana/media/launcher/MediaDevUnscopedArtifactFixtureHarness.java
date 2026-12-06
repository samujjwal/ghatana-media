package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.function.Predicate;

/** Test-only writer for a legacy artifact version that has no persisted workspace owner. */
public final class MediaDevUnscopedArtifactFixtureHarness {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private MediaDevUnscopedArtifactFixtureHarness() { }

    public static void main(String[] args) {
        try {
            if (args.length != 5) throw new IllegalArgumentException("UNSCOPED_FIXTURE_ARGUMENTS_REQUIRED");
            String tenant = args[0];
            String principalId = args[1];
            String fileName = args[2];
            String contentType = args[3];
            byte[] bytes = Files.readAllBytes(Path.of(args[4]));
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            String idempotencyKey = "fixture-unscoped-" + UUID.randomUUID();
            MediaArtifactStore artifacts = exactlyOneReady(ServiceLoader.load(MediaArtifactStore.class).stream()
                    .map(ServiceLoader.Provider::get).toList(), MediaArtifactStore::ready, "ARTIFACT_STORE");
            try (artifacts) {
                UploadRequest request = new UploadRequest(tenant, principalId, fileName, contentType, bytes.length,
                        sha256, "INTERNAL", Duration.ofDays(30), Map.of("fixture", "historical-unscoped-source"));
                var session = artifacts.beginWithDisposition(request, idempotencyKey).session();
                artifacts.append(tenant, principalId, session.uploadId(), 0, bytes);
                var artifact = artifacts.complete(tenant, principalId, session.uploadId());
                System.out.println("MEDIA_FIXTURE_JSON:" + JSON.writeValueAsString(Map.of(
                        "artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId())));
            }
        } catch (Exception failure) {
            System.err.println(failure.getMessage() == null ? "UNSCOPED_FIXTURE_FAILED" : failure.getMessage());
            System.exit(1);
        }
    }

    private static <T> T exactlyOneReady(List<T> values, Predicate<T> ready, String name) {
        List<T> accepted = values.stream().filter(ready).toList();
        if (accepted.size() != 1) throw new IllegalStateException("UNIQUE_READY_" + name + "_REQUIRED");
        return accepted.getFirst();
    }
}
