package com.ghatana.media.integration;

import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Creates an intentionally historical, workspace-less artifact for fail-closed source-lookup tests. */
final class MediaDevUnscopedArtifactFixture {
    private static final String RESULT_PREFIX = "MEDIA_FIXTURE_JSON:";

    private MediaDevUnscopedArtifactFixture() { }

    static Artifact create(String classpath, Map<String, String> environment, Path work,
                           String tenant, String principal, String fileName, String contentType,
                           byte[] bytes) throws Exception {
        Path input = Files.createTempFile(work, "unscoped-source-", ".bin");
        Path output = Files.createTempFile(work, "unscoped-fixture-", ".log");
        try {
            Files.write(input, bytes);
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath,
                    "com.ghatana.media.launcher.MediaDevUnscopedArtifactFixtureHarness",
                    tenant, principal, fileName, contentType, input.toString());
            builder.directory(work.toFile());
            builder.redirectErrorStream(true);
            builder.redirectOutput(output.toFile());
            builder.environment().putAll(environment);
            Process process = builder.start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("unscoped artifact fixture process did not terminate");
                }
                throw new AssertionError("unscoped artifact fixture process timed out");
            }
            String text = Files.readString(output);
            if (process.exitValue() != 0) {
                throw new AssertionError("unscoped artifact fixture failed: " + text);
            }
            String result = text.lines().filter(line -> line.startsWith(RESULT_PREFIX)).findFirst()
                    .orElseThrow(() -> new AssertionError("unscoped artifact fixture returned no result: " + text));
            JsonNode json = MediaDevLiveFixtures.JSON.readTree(result.substring(RESULT_PREFIX.length()));
            return new Artifact(json.path("artifactId").asString(), json.path("artifactVersionId").asString());
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(output);
        }
    }

    record Artifact(String artifactId, String artifactVersionId) { }
}
