package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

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
    void productionTargetCannotBeParsedAsDevelopmentBinding() {
        Map<String, Object> production = new HashMap<>(target());
        production.put("environment", "production");

        assertThatThrownBy(() -> MediaDevSourceRightsTargetAllowlist.parseTarget(production))
                .isInstanceOf(MediaDevSourceRightsTargetAllowlist.TargetGuardException.class)
                .hasMessage("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
    }
}
