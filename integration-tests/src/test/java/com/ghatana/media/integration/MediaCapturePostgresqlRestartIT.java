package com.ghatana.media.integration;

import com.ghatana.media.launcher.MediaCaptureRestartWorker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Disposable capture only. The parent receives no caller ACK or source cursor from the first JVM. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class MediaCapturePostgresqlRestartIT {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final LocalStackContainer STORAGE =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void lostCaptureAcknowledgementsResumeAcrossKilledJvmAtOneSixteenAndSixtyFourClients(@TempDir Path root)
            throws Exception {
        String bucket = "media-capture-" + UUID.randomUUID();
        try (var s3 = MediaDevLiveFixtures.s3(STORAGE)) {
            s3.createBucket(b -> b.bucket(bucket));
        }
        var env = MediaDevLiveFixtures.environment(DB, STORAGE, bucket, 8093, "capture_test");
        env.put("MEDIA_POSTGRES_POOL_SIZE", "12");
        for (String peer : new String[]{"server", "client"}) {
            var certificate = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", peer + ".key", "-out", peer + ".pem", "-days", "1", "-subj", "/CN=" + peer,
                    "-addext", "subjectAltName=IP:127.0.0.1").directory(root.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            assertThat(certificate.waitFor()).isZero();
        }
        run(root, env, "seed");
        verifyDatabase(false);
        run(root, env, "resume");
        verifyDatabase(true);
    }

    private static void run(Path root, Map<String, String> environment, String phase) throws Exception {
        String cp = System.getProperty("media.child.classpath");
        assertThat(cp).isNotBlank();
        Path log = root.resolve(phase + ".log");
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", cp, MediaCaptureRestartWorker.class.getName(), phase, root.toString());
        builder.environment().putAll(environment);
        Process child = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            if ("seed".equals(phase)) {
                long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
                while (child.isAlive() && !Files.exists(root.resolve("committed")) && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                if (child.isAlive() && Files.exists(root.resolve("committed"))) return;
            } else if (child.waitFor(3, TimeUnit.MINUTES) && child.exitValue() == 0) return;
            var diagnostics = Files.readAllLines(log).stream()
                    .filter(line -> line.contains("Exception") || line.contains("Error") || line.startsWith("\tat "))
                    .limit(12).toList();
            throw new AssertionError("Capture " + phase + " failed: " + diagnostics);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            assertThat(child.waitFor(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void verifyDatabase(boolean resumed) throws Exception {
        try (var db = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
             var query = db.createStatement();
             var rows = query.executeQuery("""
                     SELECT s.session_id, s.principal_id, s.workspace_id, s.stream_kind, s.last_sequence,
                            s.source_cursor, s.source_version, s.reconnect_count, s.state,
                            string_agg(f.outcome, ',' ORDER BY f.frame_sequence) outcomes,
                            array_agg(f.frame_sequence ORDER BY f.frame_sequence) sequences,
                            array_agg(f.source_cursor ORDER BY f.frame_sequence) cursors,
                            array_agg(f.source_pts_ticks ORDER BY f.frame_sequence) ticks,
                            count(f.capture_fingerprint) fingerprints, count(DISTINCT f.attempt_id) attempts
                     FROM media_stream_sessions s LEFT JOIN media_stream_frame_outcomes f USING(tenant_id,session_id)
                     WHERE s.tenant_id='capture-test' GROUP BY s.tenant_id,s.session_id
                     """)) {
            int complete = 0;
            var failed = new java.util.ArrayList<String>();
            while (rows.next()) {
                String owner = rows.getString("principal_id");
                assertThat(rows.getString("workspace_id")).isEqualTo("workspace-" + owner);
                if ("revoked".equals(owner) || "aborted".equals(owner)) {
                    assertThat(rows.getString("outcomes")).isEqualTo("UNKNOWN");
                    assertThat(rows.getString("state")).isEqualTo("FAILED");
                    assertThat(rows.getObject("source_cursor")).isNull();
                    assertThat(rows.getLong("last_sequence")).isEqualTo(7);
                    assertThat(rows.getString("sequences")).isEqualTo("{8}");
                    assertThat(rows.getInt("fingerprints")).isZero();
                    failed.add(owner);
                    continue;
                }
                long cursor = 1000L + Long.parseLong(owner.substring("owner-".length()));
                assertThat(rows.getLong("source_cursor")).isEqualTo(resumed ? cursor + 1 : cursor);
                assertThat(rows.getString("source_version")).isEqualTo("fixture-v1");
                assertThat(rows.getLong("last_sequence")).isEqualTo(resumed ? 10 : 8);
                assertThat(rows.getInt("reconnect_count")).isEqualTo(resumed ? 2 : 1);
                assertThat(rows.getString("outcomes")).isEqualTo(resumed ? "ACK,ACK,EOS" : "ACK");
                assertThat(rows.getString("sequences")).isEqualTo(resumed ? "{8,9,10}" : "{8}");
                assertThat(rows.getString("cursors")).isEqualTo(resumed
                        ? "{" + cursor + "," + (cursor + 1) + ",NULL}" : "{" + cursor + "}");
                assertThat(rows.getInt("fingerprints")).isEqualTo(resumed ? 2 : 1);
                assertThat(rows.getInt("attempts")).isEqualTo(resumed ? 3 : 1);
                if ("VIDEO".equals(rows.getString("stream_kind"))) {
                    assertThat(rows.getString("ticks")).isEqualTo(resumed ? "{3003,6006,NULL}" : "{3003}");
                }
                if (resumed) assertThat(rows.getString("state")).isEqualTo("DRAINING");
                complete++;
            }
            assertThat(complete).isEqualTo(81);
            assertThat(failed).containsExactlyInAnyOrder("revoked", "aborted");
        }
    }
}
