package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevSourceRightsTargetAllowlistTest {
    private static Map<String, String> environment() {
        return Map.of(
                "MEDIA_POSTGRES_JDBC_URL", "jdbc:postgresql://postgres.dev.example:5432/media_dev",
                "MEDIA_S3_ENDPOINT", "https://s3.dev.example",
                "MEDIA_S3_BUCKET", "media-dev-owned",
                "MEDIA_S3_PREFIX", "private/media");
    }

    private static Map<String, Object> target() {
        return Map.of(
                "environment", "development",
                "postgresHost", "postgres.dev.example",
                "postgresPort", 5432,
                "postgresDatabase", "media_dev",
                "s3Endpoint", "https://s3.dev.example/",
                "s3Bucket", "media-dev-owned",
                "s3Prefix", "private/media/");
    }

    @Test
    void exactPostgresAndS3TargetMatches() {
        assertThat(MediaDevSourceRightsTargetAllowlist.parseTarget(target()))
                .isEqualTo(MediaDevSourceRightsTargetAllowlist.activeTarget(environment()));
    }

    @Test
    void exactVerifiedTlsJdbcOptionsAreAccepted() {
        Map<String, String> environment = new HashMap<>(environment());
        environment.put("MEDIA_POSTGRES_JDBC_URL",
                "jdbc:postgresql://postgres.dev.example:5432/media_dev"
                        + "?sslmode=verify-full&sslrootcert=/run/media/ca.crt");

        assertThat(MediaDevSourceRightsTargetAllowlist.parseTarget(target()))
                .isEqualTo(MediaDevSourceRightsTargetAllowlist.activeTarget(environment));
    }

    @Test
    void insecureOrUnknownJdbcOptionsAreRejected() {
        for (String query : java.util.List.of(
                "sslmode=require&sslrootcert=/run/media/ca.crt",
                "sslmode=disable&sslrootcert=/run/media/ca.crt",
                "sslmode=verify-full",
                "sslmode=verify-full&sslrootcert=/tmp/other-ca.crt",
                "sslmode=verify-full&sslrootcert=/run/media/ca.crt&ApplicationName=other",
                "sslmode=verify-full&sslrootcert=/run/media/ca.crt&sslmode=disable",
                "sslmode=verify-full&sslrootcert=%2Frun%2Fmedia%2Fca.crt")) {
            Map<String, String> environment = new HashMap<>(environment());
            environment.put("MEDIA_POSTGRES_JDBC_URL",
                    "jdbc:postgresql://postgres.dev.example:5432/media_dev?" + query);

            assertThatThrownBy(() -> MediaDevSourceRightsTargetAllowlist.activeTarget(environment))
                    .as(query)
                    .isInstanceOf(MediaDevSourceRightsTargetAllowlist.TargetGuardException.class)
                    .hasMessage("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
    }

    @Test
    void anyPostgresOrS3TargetFieldMismatchDoesNotMatch() {
        Map<String, Object> declared = target();
        MediaDevSourceRightsTargetAllowlist.Target active =
                MediaDevSourceRightsTargetAllowlist.activeTarget(environment());

        for (Map.Entry<String, Object> mismatch : Map.<String, Object>of(
                "postgresHost", "other.dev.example",
                "postgresPort", 5433,
                "postgresDatabase", "other_dev",
                "s3Endpoint", "https://other-s3.dev.example",
                "s3Bucket", "other-bucket",
                "s3Prefix", "other-prefix").entrySet()) {
            Map<String, Object> changed = new HashMap<>(declared);
            changed.put(mismatch.getKey(), mismatch.getValue());
            assertThat(MediaDevSourceRightsTargetAllowlist.parseTarget(changed))
                    .as(mismatch.getKey())
                    .isNotEqualTo(active);
        }
    }

    @Test
    void s3EndpointRejectsReservedOrOutOfRangePorts() {
        for (String port : java.util.List.of("0", "65536")) {
            String endpoint = "https://s3.dev.example:" + port;
            Map<String, String> environment = new HashMap<>(environment());
            environment.put("MEDIA_S3_ENDPOINT", endpoint);
            assertThatThrownBy(() -> MediaDevSourceRightsTargetAllowlist.activeTarget(environment))
                    .as("active S3 endpoint port " + port)
                    .isInstanceOf(MediaDevSourceRightsTargetAllowlist.TargetGuardException.class)
                    .hasMessage("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");

            Map<String, Object> declared = new HashMap<>(target());
            declared.put("s3Endpoint", endpoint);
            assertThatThrownBy(() -> MediaDevSourceRightsTargetAllowlist.parseTarget(declared))
                    .as("allowlisted S3 endpoint port " + port)
                    .isInstanceOf(MediaDevSourceRightsTargetAllowlist.TargetGuardException.class)
                    .hasMessage("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        }
    }

    @Test
    void productionTargetCannotBeParsedAsDevelopmentBinding() {
        Map<String, Object> production = new HashMap<>(target());
        production.put("environment", "production");

        assertThatThrownBy(() -> MediaDevSourceRightsTargetAllowlist.parseTarget(production))
                .isInstanceOf(MediaDevSourceRightsTargetAllowlist.TargetGuardException.class)
                .hasMessage("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
    }

    @Test
    void writableAllowlistPathCannotAuthorizeTarget(@TempDir Path directory) throws Exception {
        Path allowlist = directory.resolve("source-rights-targets.json");
        Files.writeString(allowlist, """
                {"schema":"media.dev.source-rights-target-allowlist.v1","targets":[{
                  "environment":"development",
                  "postgresHost":"postgres.dev.example",
                  "postgresPort":5432,
                  "postgresDatabase":"media_dev",
                  "s3Endpoint":"https://s3.dev.example/",
                  "s3Bucket":"media-dev-owned",
                  "s3Prefix":"private/media/"
                }]}
                """);
        Map<String, String> environment = new HashMap<>(environment());
        environment.put(MediaDevSourceRightsTargetAllowlist.FILE_ENV, allowlist.toString());

        assertThatThrownBy(() -> MediaDevSourceRightsTargetAllowlist.requireExactDevTarget(environment))
                .isInstanceOf(MediaDevSourceRightsTargetAllowlist.TargetGuardException.class)
                .hasMessage("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
    }
}
