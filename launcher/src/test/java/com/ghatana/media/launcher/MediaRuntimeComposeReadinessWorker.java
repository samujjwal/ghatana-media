package com.ghatana.media.launcher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Child-JVM assertion for provider ServiceLoader composition with its real process environment. */
public final class MediaRuntimeComposeReadinessWorker {
    private MediaRuntimeComposeReadinessWorker() { }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 1) throw new IllegalArgumentException("readiness marker path is required");
        Path marker = Path.of(arguments[0]);
        try (MediaRuntime runtime = MediaRuntime.compose(System.getenv())) {
            require(runtime.config().isolatedDevelopmentExecution(), "isolated development must be enabled");
            require(runtime.coreExecutionReady(), "core execution must be ready");
            require(!runtime.fullProductReady(), "full-product readiness must remain false");
            require(runtime.ready(), "isolated readiness must report core readiness");

            Map<String, Object> snapshot = runtime.readinessSnapshot();
            require(Boolean.TRUE.equals(snapshot.get("ready")), "readiness snapshot must report ready");
            require(Boolean.TRUE.equals(snapshot.get("coreExecutionReady")), "core readiness snapshot is false");
            require(Boolean.FALSE.equals(snapshot.get("fullProductReady")), "full-product snapshot is true");
            Map<String, Object> components = map(snapshot.get("components"));
            Map<String, Object> nativeLifecycle = map(components.get("nativeLifecycle"));
            require(Boolean.TRUE.equals(nativeLifecycle.get("required")), "native lifecycle must be required");
            require(Boolean.TRUE.equals(nativeLifecycle.get("writeCapabilitiesReady")),
                    "native lifecycle writes must be ready");
            require(Boolean.FALSE.equals(nativeLifecycle.get("feedStoreReady")), "feed store must remain unavailable");
            require(Boolean.FALSE.equals(nativeLifecycle.get("policyEngineReady")), "policy engine must remain unavailable");
            require(Boolean.FALSE.equals(nativeLifecycle.get("workspaceAuthorizationReady")),
                    "workspace authorization must remain unavailable");
            require(Boolean.FALSE.equals(nativeLifecycle.get("ready")), "full lifecycle readiness must remain false");

            Map<String, Object> health = runtime.healthSnapshot();
            require("s3-postgresql".equals(health.get("artifactStoreId")), "persistent S3 artifact store not selected");
            require("postgresql".equals(health.get("jobStoreId")), "persistent PostgreSQL job store not selected");
            require("postgresql".equals(health.get("streamStoreId")), "persistent PostgreSQL stream store not selected");

            Files.writeString(marker, "COMPOSE_READINESS_PASS\n"
                    + "coreExecutionReady=true\nfullProductReady=false\nisolatedDevelopmentExecution=true\n"
                    + "artifactStoreId=s3-postgresql\njobStoreId=postgresql\nstreamStoreId=postgresql\n"
                    + "feedStoreReady=false\npolicyEngineReady=false\nworkspaceAuthorizationReady=false\n");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new AssertionError("readiness component map is missing");
        return (Map<String, Object>) value;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
