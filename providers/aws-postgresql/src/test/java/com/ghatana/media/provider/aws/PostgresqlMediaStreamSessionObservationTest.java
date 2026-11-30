package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaRuntimeContracts.StreamKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamSession;
import com.ghatana.media.runtime.MediaRuntimeContracts.StreamState;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Lightweight H2 regression for the DEV_ONLY PostgreSQL row-receipt projection; not PostgreSQL qualification. */
class PostgresqlMediaStreamSessionObservationTest {
    private static final String TOKEN_HASH = "a".repeat(64);

    @Test
    void readsOneTenantSessionPrincipalVersionedSnapshotAndHidesForeignPrincipalRows() throws Exception {
        HttpServer readiness = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        readiness.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        readiness.start();
        Map<String, String> environment = environment(readiness.getAddress().getPort());
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             PostgresqlMediaStreamSessionStore store = new PostgresqlMediaStreamSessionStore()) {
            Instant createdAt = Instant.now();
            StreamSession opened = store.create(new StreamSession(
                    "tenant-stream-read", "session-stream-read", "principal-stream-read", StreamKind.AUDIO,
                    "provider-stream-read", StreamState.OPEN, -1, 0, 1024, 0,
                    createdAt.plusSeconds(60), createdAt, createdAt, null, Map.of(), 1), TOKEN_HASH);
            StreamSession connected = store.transition(opened, StreamState.CONNECTED);

            var receipt = store.readStateSnapshot(
                    "tenant-stream-read", "principal-stream-read", "session-stream-read").orElseThrow();
            assertThat(receipt.sessionId()).isEqualTo("session-stream-read");
            assertThat(receipt.storedState()).isEqualTo("CONNECTED");
            assertThat(receipt.version()).isEqualTo(connected.version());
            assertThat(receipt.observedAt()).isNotNull();
            assertThat(receipt.readVersion()).isEqualTo(
                    "postgresql-stream-session-row-v1:" + connected.version());
            assertThat(receipt.stateAuthorityRef())
                    .isEqualTo("media.authority.stream-session-store.postgresql.v1");
            assertThat(receipt.stateEvidenceRef()).isEqualTo(
                    "media.evidence.stream-session-row.v1:" + receipt.readVersion());

            assertThat(store.readStateSnapshot(
                    "tenant-stream-read", "foreign-principal", "session-stream-read")).isEmpty();
            assertThat(store.readStateSnapshot(
                    "tenant-stream-read", "principal-stream-read", "absent-session")).isEmpty();
            assertThat(store.readStateSnapshot(
                    "foreign-tenant", "principal-stream-read", "session-stream-read")).isEmpty();
        } finally {
            readiness.stop(0);
        }
    }

    private static Map<String, String> environment(int readinessPort) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:h2:mem:stream_observation_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        environment.put("MEDIA_POSTGRES_USER", "sa");
        environment.put("MEDIA_POSTGRES_DRIVER", "org.h2.Driver");
        environment.put("MEDIA_S3_BUCKET", "media-stream-observation-test");
        environment.put("MEDIA_S3_ENDPOINT", "http://127.0.0.1:" + readinessPort);
        environment.put("MEDIA_S3_REGION", "us-east-1");
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:STREAM_OBSERVATION_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:STREAM_OBSERVATION_SECRET");
        environment.put("STREAM_OBSERVATION_ACCESS", "test-access");
        environment.put("STREAM_OBSERVATION_SECRET", "test-secret");
        return environment;
    }
}
