package com.ghatana.media.provider.aws;

import java.util.Map;
import java.util.function.UnaryOperator;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Test bridge exposing {@link MediaAwsPostgresqlRuntimeState#installForTesting} to
 * launcher-level end-to-end tests that live outside the provider package's module.
 * The runtime's ServiceLoader-discovered stores acquire this shared state, so the
 * installed environment is the same wiring a deployed {@code MediaRuntime.compose}
 * would resolve from process environment.
 */
public final class TestAwsStateInstall {

    private TestAwsStateInstall() { }

    public static AutoCloseable install(Map<String, String> environment) {
        return install(environment, null);
    }

    /** Test-only S3 client decoration for focused metadata-store integrations without an object-store container. */
    public static AutoCloseable install(
            Map<String, String> environment, UnaryOperator<S3Client> s3Decorator) {
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment, s3Decorator);
        MediaAwsPostgresqlRuntimeState lease = MediaAwsPostgresqlRuntimeState.acquire();
        return () -> {
            try {
                lease.release();
            } finally {
                installed.close();
            }
        };
    }
}
