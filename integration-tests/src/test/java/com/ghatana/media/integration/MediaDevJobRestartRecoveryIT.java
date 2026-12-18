package com.ghatana.media.integration;

import com.ghatana.audio.video.infrastructure.messaging.MediaLifecycleEventConsumer;
import com.ghatana.media.launcher.MediaDevProjectTimelineRuntime;
import com.ghatana.media.provider.aws.PostgresqlMediaLifecycleProjectionStore;
import com.ghatana.media.provider.aws.PostgresqlMediaNativeLifecycleStoreFactory;
import com.ghatana.media.provider.aws.TestAwsStateInstall;
import com.ghatana.media.runtime.HmacMediaLifecycleIdentifierRedactor;
import com.ghatana.media.runtime.MediaAttemptId;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaConsentAdministration;
import com.ghatana.media.runtime.MediaLifecycleProjection.LogicalJobStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaPublicLifecycleEvent;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.ghatana.messaging.EventEnvelope;
import com.ghatana.messaging.SimpleEventId;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.ghatana.media.integration.MediaLauncherProcessFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-20: a real {@code TRANSCODE} job (real FFmpeg decode and FLAC re-encode, CPU only) runs through the real launcher
 * process with PostgreSQL, the launcher process is SIGKILLed at three distinct effect boundaries, restarted, and each
 * job is reconciled to an honest, provider-proven state. Nothing is re-run: the committed output is the very file the
 * first process wrote. The Explorer job page watches the job in real Chromium across the kill and the restart.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevJobRestartRecoveryIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEV_SECRET = "media-dev-job-restart-recovery-secret";
    private static final String PROVIDER = "local-ffmpeg-transcode";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private record Fixture(String run, String tenant, String principal, String bucket, int port, Path spool,
                           Path gate, Path log, String classpath, Map<String, String> environment) { }

    private record Source(String artifactId, String versionId, String sha256, byte[] bytes) {
        private String legacyJobVersion() {
            return "sha256:" + sha256;
        }
    }

    private record ConsumedTerminalLifecycle(long checkpointVersion, long nativePosition) { }

    private record CompletedTranscodeLifecycleReadback(
            String aggregateRef, String attemptRef, String outputVersionAlias, String outputVersionRef,
            long checkpointVersion, String deliveryReceipt) { }

    private record EventPlaneOutboxSnapshot(
            String eventId, Long publishedAt, Long deadLetteredAt, String deadLetterReason,
            int attempts, String eventPlaneOffset, boolean claimed) { }

    @Test
    void captureReceiptSurvivesLauncherKillAndRevokedConsentCannotAdvance() throws Exception {
        Fixture f = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture gateway = null;
        Process launcher = null;
        String authSchema = null;
        Path provisionLog = Files.createTempFile("media-j29-provision-", ".log");
        try {
            String run = UUID.randomUUID().toString().replace("-", "");
            String tenant = "tenant-j29-" + run;
            String subject = "owner-j29-" + run;
            RSAKey key = new RSAKeyGenerator(2048).keyID("j29-" + run).generate();
            idp = oidcJwksServer(key);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwks = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            f = fixture(true, false, false, tenant, principal);
            f.environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            f.environment.put("MEDIA_OIDC_ISSUER", issuer);
            f.environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            f.environment.put("MEDIA_OIDC_JWKS_URI", jwks);
            f.environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            f.environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            f.environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            f.environment.put("MEDIA_OIDC_REQUIRED", "true");
            f.environment.put("MEDIA_DEV_SOURCE_RIGHTS_OPERATOR_PERMISSION", "media:source-rights:dev:provision");
            f.environment.put("MEDIA_STREAM_RECONNECT_BUDGET", "4");
            String workspace = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            authSchema = "auth_j20_" + run;
            createSchema(authSchema);
            String authJdbc = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbc, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant now = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(authJdbc, POSTGRES.getUsername(), POSTGRES.getPassword(),
                    tenant, principal, workspace, UUID.randomUUID().toString(), 1, "ACTIVE", now.minusSeconds(1),
                    now.plusSeconds(3600), null, java.util.Set.of("media.operation-slice.list-projects.v1",
                            "media.operation.stream-session.v1",
                            "media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1"));
            gateway = MediaSharedAuthGatewayFixture.start(f.gate.resolve("shared-auth"), authJdbc,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwks,
                    "ghatana-media", "workspace-membership");
            f.environment.put("AUTH_GATEWAY_URL", gateway.baseUrl());
            f.environment.put("JAVA_TOOL_OPTIONS", gateway.javaToolOptions());
            f.environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspace);
            List<String> permissions = List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:project:dev:write", "media:project:dev:read", "media:source-rights:dev:provision",
                    "media:stream:create", "media:stream:write", "media:stream:read", "media:stream:close",
                    "media:consent:create", "media:consent:revoke");
            Instant consentExpiry = installJ29ConsentPolicy(f, null);
            String owner = issueOidcToken(key, issuer, tenant, subject, permissions);
            launcher = start(f, false);
            var selected = http(f, tenant, owner, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selected.statusCode()).as("selection %s, continuation statuses %s, membership calls %s",
                    selected.body(), gateway.continuationStatusCounts(), gateway.membershipResolveCount()).isEqualTo(204);
            var consent = grantJ29Consent(f, owner, consentExpiry);
            JsonNode master = coreProvisionerResult(runCoreProvisioner(f.classpath, f.environment, owner,
                    provisionLog, "master", List.of(f.run)), "scope");
            JsonNode wav = master.path("wav");
            String artifactId = wav.path("artifactId").asString();
            String version = wav.path("artifactVersionId").asString();
            JsonNode clock = master.path("report").path("sourceClockEvidence");
            String clockId = clock.path("clockId").asString();
            String clockEvidence = clock.path("evidenceRef").asString();
            assertThat(clockId).startsWith("pcm-sample-clock:v1:");
            assertThat(clockEvidence).matches("sha256:[a-f0-9]{64}");
            JsonNode applied = coreProvisionerResult(runCoreProvisioner(f.classpath, f.environment, owner,
                    provisionLog, "apply", List.of("--source-artifact-id", artifactId, "--source-version-id", version,
                            "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition", "NOT_APPLICABLE_HUMAN_CONSENT",
                            "--consent-decision-id", "", "--source-clock-evidence-ref", clockEvidence,
                            "--provenance-ref", "sha256:" + master.path("reportArtifact").path("sha256").asString(),
                            "--authorization-bundle", "multimodal-capture-v1", "--purpose", "capture",
                            "--region", "local", "--provider-retention", "NONE", "--expires-at",
                            Instant.now().plusSeconds(7200).toString(), "--correlation-id", "j29-" + run)), "status");
            assertThat(applied.path("status").asString()).isEqualTo("APPLIED");
            // The isolated test issuer represents the DEV_ONLY Explorer client for this declaration.
            String explorerOwner = issueOidcToken(key, issuer, tenant, subject, permissions, "ghatana-media-explorer");
            var attested = http(f, tenant, explorerOwner, "POST", "/dev/v1/rights/attestations", JSON.writeValueAsString(Map.of(
                    "artifactId", artifactId, "artifactVersionId", version, "statementKind", "MEDIA_RIGHTS",
                    "scopes", List.of("PROCESSING"), "basis", "Isolated procedural J29 test source")));
            assertThat(attested.statusCode()).as(attested.body()).isEqualTo(201);
            var stored = MediaDevLiveFixtures.storedArtifact(POSTGRES, tenant, principal, artifactId);
            byte[] bytes = MediaDevLiveFixtures.s3Bytes(LOCALSTACK, f.bucket, stored);
            assertThat(sha256(bytes)).isEqualTo(wav.path("sha256").asString());
            stop(launcher);
            launcher = null;

            installJ29ConsentPolicy(f, consent);
            Path capture = Files.createDirectory(f.gate.resolve("j29")).toRealPath();
            for (String peer : List.of("server", "client")) {
                Process cert = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", peer + ".key", "-out", peer + ".pem", "-days", "1", "-subj", "/CN=" + peer,
                        "-addext", "subjectAltName=IP:127.0.0.1").directory(capture.toFile())
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                assertThat(cert.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(cert.exitValue()).isZero();
                Files.setPosixFilePermissions(capture.resolve(peer + ".key"),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
            String peerSha;
            try (var in = Files.newInputStream(capture.resolve("client.pem"))) {
                peerSha = sha256(java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in).getEncoded());
            }
            var pcm = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int dataBytes = pcm.getInt(40);
            assertThat(dataBytes % 4).isZero();
            var frames = new ArrayList<Map<String, Object>>();
            for (int at = 0; at < dataBytes; at += 12_000) {
                int length = Math.min(12_000, dataBytes - at);
                byte[] part = java.util.Arrays.copyOfRange(bytes, 44 + at, 44 + at + length);
                frames.add(Map.of("offset", 44 + at, "length", length, "sha256", sha256(part),
                        "transportMillis", (at / 4) * 1000L / 48_000));
            }
            assertThat(frames.size()).isGreaterThan(4);
            Path wavFile = capture.resolve("source.wav");
            Files.write(wavFile, bytes);
            var indexed = new LinkedHashMap<String, Object>();
            indexed.putAll(Map.of("peerSha256", peerSha, "tenant", tenant, "principal", principal, "workspace", workspace,
                    "purpose", "capture", "source", artifactId, "version", version, "clockEpoch", clockId,
                    "kind", "AUDIO", "sequenceStart", 0));
            indexed.putAll(Map.of("firstCursor", 1000, "file", wavFile.toString(), "fileSha256", sha256(bytes),
                    "frames", frames, "sealed", true));
            Path index = capture.resolve("index.json");
            Files.writeString(index, JSON.writeValueAsString(Map.of("schemaVersion", "media.capture.source-index.v3",
                    "sources", List.of(indexed))));
            int grpcPort = freePort();
            f.environment.putAll(Map.of("MEDIA_CAPTURE_SOURCE_PORT", Integer.toString(grpcPort),
                    "MEDIA_CAPTURE_SOURCE_INDEX_FILE", index.toString(), "MEDIA_CAPTURE_SOURCE_INDEX_SHA256", sha256(Files.readAllBytes(index)),
                    "MEDIA_CAPTURE_SOURCE_TRUST_ROOTS", capture.resolve("client.pem").toString(),
                    "MEDIA_CAPTURE_SOURCE_SERVER_CERT", capture.resolve("server.pem").toString(),
                    "MEDIA_CAPTURE_SOURCE_SERVER_KEY", capture.resolve("server.key").toString()));
            f.environment.putAll(Map.of("MEDIA_CAPTURE_GRPC_HOST", "127.0.0.1", "MEDIA_CAPTURE_GRPC_PORT", Integer.toString(grpcPort),
                    "MEDIA_CAPTURE_GRPC_TRUST_ROOTS", capture.resolve("server.pem").toString(),
                    "MEDIA_CAPTURE_GRPC_CLIENT_CERT", capture.resolve("client.pem").toString(),
                    "MEDIA_CAPTURE_GRPC_CLIENT_KEY", capture.resolve("client.key").toString(),
                    "MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_REF", artifactId, "MEDIA_CAPTURE_GRPC_AUDIO_SOURCE_VERSION", version,
                    "MEDIA_CAPTURE_GRPC_AUDIO_CLOCK_EPOCH", clockId, "MEDIA_CAPTURE_GRPC_BATCH_FRAMES", "2"));
            launcher = start(f, false);
            owner = issueOidcToken(key, issuer, tenant, subject, permissions);
            selected = http(f, tenant, owner, "PUT", "/api/v1/workspace-context", JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selected.statusCode()).as("selection %s, continuation statuses %s, membership calls %s",
                    selected.body(), gateway.continuationStatusCounts(), gateway.membershipResolveCount()).isEqualTo(204);
            var governance = new LinkedHashMap<String, Object>();
            governance.putAll(Map.of("consentId", consent.consentId(), "purpose", "capture", "classification", "INTERNAL",
                    "residency", "local", "allowedRegions", List.of("local"), "externalProcessingAllowed", false,
                    "retentionPolicy", "none", "providerRetentionAllowed", false, "biometricProcessingAllowed", false));
            var opened = http(f, tenant, owner, "POST", "/api/v1/streams/capture", JSON.writeValueAsString(Map.of(
                    "tenantId", tenant, "principalId", principal, "correlationId", "j29-" + run, "streamKind", "AUDIO",
                    "providerHint", "local-stream-diagnostic", "maximumBufferedBytes", dataBytes + 1, "leaseDuration", "PT10M",
                    "metadata", Map.of(), "governanceContext", governance, "clockDomainRef", clockId)));
            assertThat(opened.statusCode()).as(opened.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(opened.body());
            String session = registration.path("session").path("sessionId").asString();
            String streamToken = registration.path("connectionToken").asString();
            String base = "/api/v1/streams/" + session;
            assertCaptureHttp(f, owner, streamToken, "POST", base + "/connect", 200);
            assertCaptureHttp(f, owner, streamToken, "POST", base + "/capture/1", 409);
            JsonNode captured = assertCaptureHttp(f, owner, streamToken, "POST", base + "/capture/0", 200);
            assertThat(captured.path("disposition").asString()).as("capture response %s", captured).isEqualTo("ACCEPTED");
            assertThat(captured.path("acknowledgedFrames").asInt()).isEqualTo(2);
            Map<String, Object> committed = j29StreamState(tenant, session);
            assertThat(committed.get("last_sequence")).isEqualTo(1L);
            assertThat(committed.get("source_cursor")).isEqualTo(1001L);
            assertCaptureHttp(f, owner, streamToken, "POST", base + "/capture/0", 409);
            assertThat(j29StreamState(tenant, session)).isEqualTo(committed);
            j29AssertCaptureFingerprints(tenant, session, frames, 2);
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = null;
            launcher = start(f, false);
            owner = issueOidcToken(key, issuer, tenant, subject, permissions);
            selected = http(f, tenant, owner, "PUT", "/api/v1/workspace-context", JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selected.statusCode()).as("selection %s, continuation statuses %s, membership calls %s",
                    selected.body(), gateway.continuationStatusCounts(), gateway.membershipResolveCount()).isEqualTo(204);
            JsonNode receipt = assertCaptureHttp(f, owner, streamToken, "GET", base + "/capture/0/receipt", 200);
            assertThat(receipt.path("disposition").asString()).isEqualTo("ACKNOWLEDGED");
            assertThat(receipt.path("sequence").asLong()).isZero();
            assertThat(receipt.path("sourceCursor").asString()).isEqualTo("1000");
            JsonNode lastReceipt = assertCaptureHttp(f, owner, streamToken, "GET", base + "/capture/1/receipt", 200);
            assertThat(lastReceipt.path("sourceCursor").asString()).isEqualTo("1001");
            assertThat(j29StreamState(tenant, session)).isEqualTo(committed);
            // A later damaged receipt must invalidate even a request for the first frame.
            String fingerprint = j29ReplaceFingerprint(tenant, session, 1, "0".repeat(64));
            try {
                assertCaptureHttp(f, owner, streamToken, "GET", base + "/capture/0/receipt", 409);
            } finally {
                j29ReplaceFingerprint(tenant, session, 1, fingerprint);
            }
            assertCaptureHttp(f, owner, streamToken, "GET", base + "/capture/0/receipt", 200);
            assertCaptureHttp(f, owner, streamToken, "POST", base + "/connect", 200);
            JsonNode resumed = assertCaptureHttp(f, owner, streamToken, "POST", base + "/capture/2", 200);
            assertThat(resumed.path("disposition").asString()).as("resumed capture %s", resumed).isEqualTo("ACCEPTED");
            assertThat(resumed.path("acknowledgedFrames").asInt()).isEqualTo(2);
            committed = j29StreamState(tenant, session);
            assertThat(committed.get("last_sequence")).isEqualTo(3L);
            assertThat(committed.get("source_cursor")).isEqualTo(1003L);
            j29AssertCaptureFingerprints(tenant, session, frames, 4);
            // Exercise the sealed source through EOS on a separate session so the first
            // session remains live for the revocation check below.
            var eosOpened = http(f, tenant, owner, "POST", "/api/v1/streams/capture", JSON.writeValueAsString(Map.of(
                    "tenantId", tenant, "principalId", principal, "correlationId", "j29-eos-" + run,
                    "streamKind", "AUDIO", "providerHint", "local-stream-diagnostic", "maximumBufferedBytes", dataBytes + 1,
                    "leaseDuration", "PT10M", "metadata", Map.of(), "governanceContext", governance, "clockDomainRef", clockId)));
            assertThat(eosOpened.statusCode()).as(eosOpened.body()).isEqualTo(201);
            JsonNode eosRegistration = JSON.readTree(eosOpened.body());
            String eosSession = eosRegistration.path("session").path("sessionId").asString();
            String eosToken = eosRegistration.path("connectionToken").asString();
            String eosBase = "/api/v1/streams/" + eosSession;
            assertCaptureHttp(f, owner, eosToken, "POST", eosBase + "/connect", 200);
            int next = 0;
            boolean ended = false;
            while (!ended && next <= frames.size()) {
                JsonNode batch = assertCaptureHttp(f, owner, eosToken, "POST", eosBase + "/capture/" + next, 200);
                String disposition = batch.path("disposition").asString();
                assertThat(disposition).as("sealed source batch %s", batch).isIn("ACCEPTED", "EOS");
                int acknowledged = batch.path("acknowledgedFrames").asInt();
                assertThat(acknowledged).isBetween(0, 2);
                ended = disposition.equals("EOS");
                assertThat(acknowledged > 0 || ended).isTrue();
                next += acknowledged;
            }
            assertThat(ended).isTrue();
            assertThat(next).isEqualTo(frames.size());
            j29AssertCaptureFingerprints(tenant, eosSession, frames, next);
            assertThat(j29StreamState(tenant, eosSession).get("last_sequence")).isEqualTo((long) next);
            JsonNode finalReceipt = assertCaptureHttp(f, owner, eosToken, "GET", eosBase + "/terminal/" + next + "/receipt", 200);
            assertThat(finalReceipt.path("frameOutcome").asString()).isEqualTo("EOS_ACKNOWLEDGED");
            String clientOpenBody = JSON.writeValueAsString(Map.of(
                    "tenantId", tenant, "principalId", principal, "correlationId", "unused", "streamKind", "AUDIO",
                    "providerHint", "local-stream-diagnostic", "maximumBufferedBytes", dataBytes + 1, "leaseDuration", "PT10M",
                    "metadata", Map.of(), "governanceContext", governance, "clockDomainRef", clockId));
            for (int clients : new int[] {1, 16, 64}) {
                j29ConcurrentClients(f, owner, clientOpenBody, clients);
            }
            revokeJ29Consent(f, owner, consent, false);
            assertCaptureHttp(f, owner, streamToken, "GET", base + "/capture/0/receipt", 403);
            var denied = captureHttp(f, owner, streamToken, "POST", base + "/capture/4");
            assertThat(denied.statusCode()).as(denied.body()).isIn(200, 403, 409);
            if (denied.statusCode() == 200) assertThat(JSON.readTree(denied.body()).path("acknowledgedFrames").asInt()).isZero();
            assertThat(j29StreamState(tenant, session)).isEqualTo(committed);
            j29AssertCaptureFingerprints(tenant, session, frames, 4);
        } finally {
            if (launcher != null) stop(launcher);
            if (gateway != null) gateway.close();
            if (idp != null) idp.stop(0);
            if (f != null) {
                cleanup(f);
                dropSchema("media_dev_job_restart_" + f.run);
                Path services = Path.of(f.classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), 2)[0]);
                if (services.getFileName().toString().startsWith("media-job-restart-services-")) {
                    try (Stream<Path> files = Files.walk(services)) {
                        files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                    }
                }
                Files.deleteIfExists(f.log);
            }
            if (authSchema != null) dropSchema(authSchema);
            Files.deleteIfExists(provisionLog);
        }
    }

    @Test
    void sealedGeneratedVideoCaptureVerifiesNativePtsRightsAndRevocation() throws Exception {
        Fixture f = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture gateway = null;
        Process launcher = null;
        String authSchema = null;
        Path provisionLog = Files.createTempFile("media-j29-provision-", ".log");
        try {
            String run = UUID.randomUUID().toString().replace("-", "");
            String tenant = "tenant-j29-" + run;
            String subject = "owner-j29-" + run;
            RSAKey key = new RSAKeyGenerator(2048).keyID("j29-" + run).generate();
            idp = oidcJwksServer(key);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwks = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            f = fixture(true, false, false, tenant, principal);
            f.environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            f.environment.put("MEDIA_OIDC_ISSUER", issuer);
            f.environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            f.environment.put("MEDIA_OIDC_JWKS_URI", jwks);
            f.environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            f.environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            f.environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            f.environment.put("MEDIA_OIDC_REQUIRED", "true");
            f.environment.put("MEDIA_DEV_SOURCE_RIGHTS_OPERATOR_PERMISSION", "media:source-rights:dev:provision");
            f.environment.put("MEDIA_STREAM_RECONNECT_BUDGET", "4");
            String workspace = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            authSchema = "auth_j20_" + run;
            createSchema(authSchema);
            String authJdbc = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbc, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant now = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(authJdbc, POSTGRES.getUsername(), POSTGRES.getPassword(),
                    tenant, principal, workspace, UUID.randomUUID().toString(), 1, "ACTIVE", now.minusSeconds(1),
                    now.plusSeconds(3600), null, java.util.Set.of("media.operation-slice.list-projects.v1",
                            "media.operation.stream-session.v1",
                            "media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1"));
            gateway = MediaSharedAuthGatewayFixture.start(f.gate.resolve("shared-auth"), authJdbc,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwks,
                    "ghatana-media", "workspace-membership");
            f.environment.put("AUTH_GATEWAY_URL", gateway.baseUrl());
            f.environment.put("JAVA_TOOL_OPTIONS", gateway.javaToolOptions());
            f.environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspace);
            List<String> permissions = List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:project:dev:write", "media:project:dev:read", "media:source-rights:dev:provision",
                    "media:stream:create", "media:stream:write", "media:stream:read", "media:stream:close",
                    "media:consent:create", "media:consent:read", "media:consent:revoke");
            Instant consentExpiry = installJ29ConsentPolicy(f, null);
            String owner = issueOidcToken(key, issuer, tenant, subject, permissions);
            launcher = start(f, false);
            var selected = http(f, tenant, owner, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selected.statusCode()).as("selection %s, continuation statuses %s, membership calls %s",
                    selected.body(), gateway.continuationStatusCounts(), gateway.membershipResolveCount()).isEqualTo(204);
            var consent = grantJ29Consent(f, owner, consentExpiry);

            Path capture = Files.createDirectory(f.gate.resolve("j29-video")).toRealPath();
            var video = com.ghatana.media.launcher.GeneratedCaptureVideo.create(capture,
                    Path.of(f.environment.get("MEDIA_DEV_RENDER_FFMPEG")),
                    Path.of(f.environment.get("MEDIA_DEV_RENDER_FFPROBE")));
            byte[] bytes = Files.readAllBytes(video.file());
            Source source = j29UploadVideo(f, owner, bytes, video.metadata(), run);
            String artifactId = source.artifactId(), version = source.versionId(), clockId = video.clockId();
            assertThat(source.sha256()).isEqualTo(video.sha256());
            String clockEvidence = video.evidenceRef();
            assertThat(clockEvidence).matches("sha256:[a-f0-9]{64}");
            var applied = coreProvisionerResult(runCoreProvisioner(f.classpath, f.environment, owner,
                    provisionLog, "apply", List.of("--source-artifact-id", artifactId, "--source-version-id", version,
                            "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition", "NOT_APPLICABLE_HUMAN_CONSENT",
                            "--consent-decision-id", "", "--source-clock-evidence-ref", clockEvidence,
                            "--provenance-ref", "sha256:" + video.sha256(), "--authorization-bundle", "multimodal-capture-v1",
                            "--purpose", "capture", "--region", "local", "--provider-retention", "NONE", "--expires-at",
                            Instant.now().plusSeconds(7200).toString(), "--correlation-id", "j29-video-" + run)), "status");
            assertThat(applied.path("status").asString()).isEqualTo("APPLIED");
            assertThat(applied.path("sourceClockEvidenceRef").asString()).isEqualTo(clockEvidence);
            String explorerOwner = issueOidcToken(key, issuer, tenant, subject, permissions, "ghatana-media-explorer");
            var attested = http(f, tenant, explorerOwner, "POST", "/dev/v1/rights/attestations", JSON.writeValueAsString(Map.of(
                    "artifactId", artifactId, "artifactVersionId", version, "statementKind", "MEDIA_RIGHTS",
                    "scopes", List.of("PROCESSING"), "basis", "Generated nonhuman test pattern for isolated capture")));
            assertThat(attested.statusCode()).as(attested.body()).isEqualTo(201);
            stop(launcher);
            launcher = null;
            installJ29ConsentPolicy(f, consent);

            for (String peer : List.of("server", "client")) {
                Process cert = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", peer + ".key", "-out", peer + ".pem", "-days", "1", "-subj", "/CN=" + peer,
                        "-addext", "subjectAltName=IP:127.0.0.1").directory(capture.toFile())
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                assertThat(cert.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(cert.exitValue()).isZero();
                Files.setPosixFilePermissions(capture.resolve(peer + ".key"),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
            String peerSha;
            try (var in = Files.newInputStream(capture.resolve("client.pem"))) {
                peerSha = sha256(java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in).getEncoded());
            }

            var frames = video.frames();
            var indexed = new LinkedHashMap<String, Object>();
            indexed.putAll(Map.of("peerSha256", peerSha, "tenant", tenant, "principal", principal, "workspace", workspace,
                    "purpose", "capture", "source", artifactId, "version", version, "clockEpoch", clockId,
                    "kind", "VIDEO", "sequenceStart", 0));
            indexed.putAll(Map.of("firstCursor", 1000, "file", video.file().toString(), "fileSha256", video.sha256(),
                    "frames", frames, "sealed", true));
            Path index = capture.resolve("index.json");
            Files.writeString(index, JSON.writeValueAsString(Map.of("schemaVersion", "media.capture.source-index.v3",
                    "sources", List.of(indexed))));
            int grpcPort = freePort();
            f.environment.putAll(Map.of("MEDIA_CAPTURE_SOURCE_PORT", Integer.toString(grpcPort),
                    "MEDIA_CAPTURE_SOURCE_INDEX_FILE", index.toString(), "MEDIA_CAPTURE_SOURCE_INDEX_SHA256", sha256(Files.readAllBytes(index)),
                    "MEDIA_CAPTURE_SOURCE_TRUST_ROOTS", capture.resolve("client.pem").toString(),
                    "MEDIA_CAPTURE_SOURCE_SERVER_CERT", capture.resolve("server.pem").toString(),
                    "MEDIA_CAPTURE_SOURCE_SERVER_KEY", capture.resolve("server.key").toString()));
            f.environment.putAll(Map.of("MEDIA_CAPTURE_GRPC_HOST", "127.0.0.1", "MEDIA_CAPTURE_GRPC_PORT", Integer.toString(grpcPort),
                    "MEDIA_CAPTURE_GRPC_TRUST_ROOTS", capture.resolve("server.pem").toString(),
                    "MEDIA_CAPTURE_GRPC_CLIENT_CERT", capture.resolve("client.pem").toString(),
                    "MEDIA_CAPTURE_GRPC_CLIENT_KEY", capture.resolve("client.key").toString(),
                    "MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_REF", artifactId, "MEDIA_CAPTURE_GRPC_VIDEO_SOURCE_VERSION", version,
                    "MEDIA_CAPTURE_GRPC_VIDEO_CLOCK_EPOCH", clockId));
            launcher = start(f, false);
            owner = issueOidcToken(key, issuer, tenant, subject, permissions);
            selected = http(f, tenant, owner, "PUT", "/api/v1/workspace-context", JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selected.statusCode()).as(selected.body()).isEqualTo(204);
            var governance = new LinkedHashMap<String, Object>();
            governance.putAll(Map.of("consentId", consent.consentId(), "purpose", "capture", "classification", "INTERNAL",
                    "residency", "local", "allowedRegions", List.of("local"), "externalProcessingAllowed", false,
                    "retentionPolicy", "none", "providerRetentionAllowed", false, "biometricProcessingAllowed", false));
            var opened = http(f, tenant, owner, "POST", "/api/v1/streams/capture", JSON.writeValueAsString(Map.of(
                    "tenantId", tenant, "principalId", principal, "correlationId", "j29-video-" + run, "streamKind", "VIDEO",
                    "providerHint", "local-stream-diagnostic", "maximumBufferedBytes", bytes.length + 1,
                    "leaseDuration", "PT10M", "metadata", Map.of(), "governanceContext", governance, "clockDomainRef", clockId)));
            assertThat(opened.statusCode()).as(opened.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(opened.body());
            String session = registration.path("session").path("sessionId").asString();
            String streamToken = registration.path("connectionToken").asString();
            String base = "/api/v1/streams/" + session;
            assertCaptureHttp(f, owner, streamToken, "POST", base + "/connect", 200);
            assertCaptureHttp(f, owner, streamToken, "POST", base + "/capture/1", 409);
            JsonNode captured = assertCaptureHttp(f, owner, streamToken, "POST", base + "/capture/0", 200);
            assertThat(captured.path("disposition").asString()).as("video capture %s", captured).isEqualTo("EOS");
            assertThat(captured.path("acknowledgedFrames").asInt()).isEqualTo(frames.size());
            j29AssertCaptureFingerprints(tenant, session, frames, frames.size());
            try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var read = db.prepareStatement("SELECT source_pts_status,source_pts_ticks,source_pts_timebase_numerator,"
                         + "source_pts_timebase_denominator,source_pts_clock_id FROM media_stream_sessions WHERE tenant_id=? AND session_id=?")) {
                read.setString(1, tenant); read.setString(2, session);
                try (var row = read.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    var timing = (Map<?, ?>) frames.getLast().get("video");
                    assertThat(row.getString(1)).isEqualTo("KNOWN");
                    assertThat(row.getLong(2)).isEqualTo(((Number) timing.get("ticks")).longValue());
                    assertThat(row.getLong(3)).isEqualTo(((Number) timing.get("numerator")).longValue());
                    assertThat(row.getLong(4)).isEqualTo(((Number) timing.get("denominator")).longValue());
                    assertThat(row.getString(5)).isEqualTo(clockId);
                }
            }
            // Per-frame recovery requires an active reconnected session. EOS has its own
            // metadata-only terminal receipt, which is independently reauthorized.
            assertCaptureHttp(f, owner, streamToken, "GET", base + "/capture/0/receipt", 403);
            JsonNode terminal = assertCaptureHttp(f, owner, streamToken, "GET", base + "/terminal/" + frames.size() + "/receipt", 200);
            assertThat(terminal.path("frameOutcome").asString()).isEqualTo("EOS_ACKNOWLEDGED");
            // Keep the full-batch path above and exercise the actual single-frame recovery client
            // against the same authorized source, including process loss between frames.
            stop(launcher);
            launcher = null;
            f.environment.put("MEDIA_CAPTURE_GRPC_BATCH_VIDEO_FRAMES", "1");
            launcher = start(f, false);
            owner = issueOidcToken(key, issuer, tenant, subject, permissions);
            JsonNode started = j29VideoRecovery(f, workspace, owner, index, consent, "start");
            assertThat(started.path("outcome").asString()).isEqualTo("CHECKPOINTED");
            assertThat(started.path("frames").asInt()).isEqualTo(1);
            String resumedSession = started.path("sessionId").asString();
            assertThat(resumedSession).isNotBlank().isNotEqualTo(session);
            j29AssertCaptureFingerprints(tenant, resumedSession, frames, 1);
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = null;
            launcher = start(f, false);
            owner = issueOidcToken(key, issuer, tenant, subject, permissions);
            JsonNode finished = j29VideoRecovery(f, workspace, owner, index, consent, "finish");
            assertThat(finished.path("sessionId").asString()).isEqualTo(resumedSession);
            assertThat(finished.path("outcome").asString()).isEqualTo("DRAINED_AND_REVOKED");
            assertThat(finished.path("frames").asInt()).isEqualTo(frames.size());
            j29AssertCaptureFingerprints(tenant, resumedSession, frames, frames.size());
            // The original request must replay the receipt from the same authorized mutation.
            revokeJ29Consent(f, owner, consent, true);
            assertCaptureHttp(f, owner, streamToken, "GET", base + "/terminal/" + frames.size() + "/receipt", 403);
            j29AssertCaptureFingerprints(tenant, session, frames, frames.size());
        } finally {
            if (launcher != null) stop(launcher);
            if (gateway != null) gateway.close();
            if (idp != null) idp.stop(0);
            if (f != null) {
                cleanup(f);
                dropSchema("media_dev_job_restart_" + f.run);
                Path services = Path.of(f.classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), 2)[0]);
                if (services.getFileName().toString().startsWith("media-job-restart-services-")) {
                    try (Stream<Path> files = Files.walk(services)) {
                        files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                    }
                }
                Files.deleteIfExists(f.log);
            }
            if (authSchema != null) dropSchema(authSchema);
            Files.deleteIfExists(provisionLog);
        }
    }


    private static JsonNode j29VideoRecovery(Fixture f, String workspace, String token, Path index,
            MediaConsentAdministration.ConsentRecord consent, String mode) throws Exception {
        List<String> command = new ArrayList<>(List.of("node", "integration-tests/src/test/resources/media-dev-j29-recovery.mjs",
                mode, index.toString(), index.resolveSibling("checkpoint.json").toString(), consent.consentId()));
        if ("finish".equals(mode)) command.add("--revoke-dedicated-consent");
        ProcessBuilder builder = new ProcessBuilder(command).directory(repoRoot().toFile());
        builder.environment().put("MEDIA_CAPTURE_WORKSPACE", workspace);
        builder.environment().put("MEDIA_CAPTURE_PRINCIPAL", f.principal);
        for (String field : List.of("SOURCE_INDEX_SHA256", "GRPC_VIDEO_SOURCE_REF",
                "GRPC_VIDEO_SOURCE_VERSION", "GRPC_VIDEO_CLOCK_EPOCH")) {
            builder.environment().put("MEDIA_CAPTURE_" + field, f.environment.get("MEDIA_CAPTURE_" + field));
        }
        Process process = builder.start();
        try {
            try (var input = process.getOutputStream()) {
                input.write(JSON.writeValueAsBytes(Map.of("tenant", f.tenant, "token", token,
                        "origin", "http://127.0.0.1:" + f.port)));
            }
            assertThat(process.waitFor(120, TimeUnit.SECONDS)).as("J29 client completed").isTrue();
            assertThat(process.exitValue()).as("J29 %s: %s", mode,
                    new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8)).isZero();
            return JSON.readTree(process.getInputStream().readAllBytes());
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    private static String j29RevocationId(MediaConsentAdministration.ConsentRecord consent) throws Exception {
        return "j29-revoke-" + sha256((consent.consentId() + ":" + consent.version()).getBytes(StandardCharsets.UTF_8));
    }

    /** The isolated principal may grant and revoke only this exact nonhuman capture consent. */
    private static Instant installJ29ConsentPolicy(Fixture f, MediaConsentAdministration.ConsentRecord consent)
            throws Exception {
        Instant expiresAt = consent == null ? Instant.ofEpochSecond(Instant.now().getEpochSecond() + 3600) : consent.expiresAt();
        String grantId = "j29-consent-grant-" + f.run;
        var grant = Map.ofEntries(
                Map.entry("actorPrincipalId", f.principal),
                Map.entry("operation", MediaConsentAdministration.GRANT_OPERATION),
                Map.entry("policyTargetType", "MEDIA_CONSENT"),
                Map.entry("policyTargetId", "media.principal/" + f.principal),
                Map.entry("permission", "media:consent:create"),
                Map.entry("requestId", grantId),
                Map.entry("requestFingerprint", MediaConsentAdministration.grantFingerprint(
                        Set.of("capture"), Set.of("local"), false, false, expiresAt)),
                Map.entry("purposeSet", "1:7:capture"), Map.entry("regionSet", "1:5:local"),
                Map.entry("externalProcessingAllowed", "false"), Map.entry("biometricProcessingAllowed", "false"),
                Map.entry("expiresAt", expiresAt.toString()));
        List<Map<String, Object>> rules = new ArrayList<>();
        rules.add(j29ConsentRule(f, "grant", grant));
        if (consent != null) {
            String ref = MediaConsentAdministration.consentRef(consent);
            var revoke = Map.ofEntries(
                    Map.entry("actorPrincipalId", f.principal),
                    Map.entry("operation", MediaConsentAdministration.REVOKE_OPERATION),
                    Map.entry("policyTargetType", "MEDIA_CONSENT"), Map.entry("policyTargetId", ref),
                    Map.entry("permission", "media:consent:revoke"),
                    Map.entry("requestId", j29RevocationId(consent)),
                    Map.entry("requestFingerprint", MediaConsentAdministration.revokeFingerprint(
                            consent.consentId(), consent.version(), consent)),
                    Map.entry("consentRef", ref), Map.entry("consentVersion", Long.toString(consent.version())),
                    Map.entry("purposeSet", "1:7:capture"), Map.entry("regionSet", "1:5:local"),
                    Map.entry("externalProcessingAllowed", "false"), Map.entry("biometricProcessingAllowed", "false"),
                    Map.entry("grantedAt", consent.grantedAt().toString()), Map.entry("expiresAt", expiresAt.toString()));
            rules.add(j29ConsentRule(f, "revoke", revoke));
        }
        Path path = f.gate.resolve("j29-consent-policy.json");
        byte[] bytes = JSON.writeValueAsBytes(Map.of("schemaVersion", "media.policy-snapshot.v1",
                "source", "isolated-j29-consent-fixture", "version", "j29-consent-" + f.run
                        + (consent == null ? "-grant" : "-revoke"), "rules", rules));
        Files.write(path, bytes);
        f.environment.put("MEDIA_POLICY_SNAPSHOT_PATH", path.toAbsolutePath().toString());
        f.environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
        return expiresAt;
    }

    private static Map<String, Object> j29ConsentRule(Fixture f, String operation, Map<String, String> conditions) {
        return Map.of("id", "j29-consent-" + operation + "-" + f.run, "name", "Isolated J29 consent " + operation,
                "priority", 1, "applicableActionClasses", List.of("WRITE_IRREVERSIBLE"),
                "applicableCriticalities", List.of("HIGH"), "tenantScopes", List.of(f.tenant),
                "decision", "ALLOW", "conditions", conditions, "enabled", true);
    }

    private static MediaConsentAdministration.ConsentRecord grantJ29Consent(Fixture f, String owner, Instant expiresAt) throws Exception {
        var response = http(f, f.tenant, owner, "POST", "/api/v1/consents", JSON.writeValueAsString(Map.of(
                "requestId", "j29-consent-grant-" + f.run, "purposes", List.of("capture"),
                "allowedRegions", List.of("local"), "externalProcessingAllowed", false,
                "biometricProcessingAllowed", false, "expiresAt", expiresAt.toString())));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(response.headers().firstValue("X-Media-Consent-Receipt")).isPresent();
        JsonNode result = JSON.readTree(response.body());
        assertThat(result.path("outcome").asString()).isEqualTo("GRANT_RECORDED");
        assertThat(result.path("principalId").asString()).isEqualTo(f.principal);
        assertThat(Instant.parse(result.path("expiresAt").asString())).isEqualTo(expiresAt);
        var consent = new MediaConsentAdministration.ConsentRecord(f.tenant, result.path("consentId").asString(),
                f.principal, Set.of("capture"), Set.of("local"), false, false,
                Instant.parse(result.path("grantedAt").asString()), expiresAt, null, result.path("version").asLong());
        assertJ29ConsentAudit(result.path("authorityRef").asString());
        return consent;
    }

    private static void revokeJ29Consent(Fixture f, String owner, MediaConsentAdministration.ConsentRecord consent,
            boolean expectedReplay)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port
                        + "/api/v1/consents/" + consent.consentId()))
                .header("X-Tenant-Id", f.tenant).header("Authorization", "Bearer " + owner)
                .header("If-Match", "\"" + consent.version() + "\"")
                .header("Idempotency-Key", j29RevocationId(consent)).DELETE().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Media-Consent-Receipt")).isPresent();
        assertThat(response.headers().firstValue("Idempotency-Replayed")).contains(Boolean.toString(expectedReplay));
        JsonNode result = JSON.readTree(response.body());
        assertThat(result.path("outcome").asString()).isEqualTo("CONSENT_REVOKED");
        assertJ29ConsentAudit(result.path("authorityRef").asString());
    }

    private static void assertJ29ConsentAudit(String decisionId) throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = db.prepareStatement("SELECT outcome FROM media_policy_decision_audit WHERE decision_id=?")) {
            query.setString(1, decisionId);
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("ALLOW");
            }
        }
    }

    private static Source j29UploadVideo(Fixture f, String token, byte[] bytes, Map<String, Object> metadata, String run)
            throws Exception {
        String digest = sha256(bytes);
        String body = JSON.writeValueAsString(Map.of("tenantId", f.tenant, "principalId", f.principal,
                "fileName", "generated-capture.mp4", "contentType", "video/mp4", "expectedSizeBytes", bytes.length,
                "expectedSha256", digest, "classification", "CONFIDENTIAL", "retention", "P30D", "metadata", metadata));
        var begin = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port + "/api/v1/artifacts/uploads"))
                .header("X-Tenant-Id", f.tenant).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").header("Idempotency-Key", "j29-video-" + run)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var started = HttpClient.newHttpClient().send(begin, HttpResponse.BodyHandlers.ofString());
        assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
        String uploadId = JSON.readTree(started.body()).path("uploadId").asString();
        var chunk = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port
                        + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0"))
                .header("X-Tenant-Id", f.tenant).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/octet-stream").PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        var ack = HttpClient.newHttpClient().send(chunk, HttpResponse.BodyHandlers.ofString());
        assertThat(ack.statusCode()).as(ack.body()).isEqualTo(200);
        var done = http(f, f.tenant, token, "POST", "/api/v1/artifacts/uploads/" + uploadId + "/complete", "");
        assertThat(done.statusCode()).as(done.body()).isEqualTo(201);
        String id = JSON.readTree(done.body()).path("artifactId").asString();
        var stored = MediaDevLiveFixtures.storedArtifact(POSTGRES, f.tenant, f.principal, id);
        assertThat(stored.sha256()).isEqualTo(digest);
        return new Source(id, stored.versionId(), digest, bytes);
    }

    private static void j29ConcurrentClients(Fixture f, String owner, String openBody, int clients) throws Exception {
        var connected = new CountDownLatch(clients);
        var start = new CountDownLatch(1);
        var durations = new long[clients];
        try (var http = HttpClient.newHttpClient();
             var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<java.util.concurrent.Future<Void>>();
            for (int i = 0; i < clients; i++) {
                int client = i;
                results.add(workers.submit(() -> {
                    String session;
                    String token;
                    try {
                        ObjectNode body = (ObjectNode) JSON.readTree(openBody);
                        body.put("correlationId", "j29-" + f.run + "-" + clients + "-" + client);
                        JsonNode opened = j29Request(http, f, owner, null, "/api/v1/streams/capture", JSON.writeValueAsString(body), 201);
                        session = opened.path("session").path("sessionId").asString();
                        token = opened.path("connectionToken").asString();
                        j29Request(http, f, owner, token, "/api/v1/streams/" + session + "/connect", "", 200);
                    } finally {
                        connected.countDown();
                    }
                    assertThat(start.await(120, TimeUnit.SECONDS)).isTrue();
                    String base = "/api/v1/streams/" + session;
                    long started = System.nanoTime();
                    JsonNode batch = j29Request(http, f, owner, token, base + "/capture/0", "", 200);
                    durations[client] = System.nanoTime() - started;
                    assertThat(batch.path("disposition").asString())
                            .as(() -> "client " + client + "/" + clients + ": " + batch + " " + captureFailureReasons(f.log))
                            .isEqualTo("ACCEPTED");
                    assertThat(batch.path("acknowledgedFrames").asInt()).isEqualTo(2);
                    JsonNode receipt = j29Request(http, f, owner, token, base + "/capture/1/receipt", null, 200);
                    assertThat(receipt.path("disposition").asString()).isEqualTo("ACKNOWLEDGED");
                    j29Request(http, f, owner, token, base + "/close", "", 200);
                    return null;
                }));
            }
            try {
                assertThat(connected.await(120, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            for (var result : results) result.get(5, TimeUnit.MINUTES);
        } finally {
            var completed = java.util.Arrays.stream(durations).filter(n -> n > 0).sorted().toArray();
            if (completed.length > 0) {
                System.out.printf("J29_CAPTURE clients=%d responses=%d p95Ms=%d maxMs=%d%n", clients, completed.length,
                        TimeUnit.NANOSECONDS.toMillis(completed[(int) Math.ceil(completed.length * 0.95) - 1]),
                        TimeUnit.NANOSECONDS.toMillis(completed[completed.length - 1]));
            }
        }
    }

    private static List<String> captureFailureReasons(Path log) {
        var reason = java.util.regex.Pattern.compile("Media audio capture (?:OUTCOME_)?UNKNOWN after [0-9]+ acknowledgements: [A-Za-z ]{1,96}"
                + "|Capture RPC (?:READBACK|BATCH) failed: [A-Z_]{1,32}");
        try (var lines = Files.lines(log)) {
            return lines.map(reason::matcher).filter(java.util.regex.Matcher::find)
                    .map(java.util.regex.Matcher::group).distinct().limit(5).toList();
        } catch (IOException unavailable) {
            return List.of();
        }
    }

    private static JsonNode j29Request(HttpClient http, Fixture f, String owner, String token,
            String path, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port + path))
                .timeout(Duration.ofMinutes(5)).header("X-Tenant-Id", f.tenant).header("Authorization", "Bearer " + owner);
        if (token != null) request.header("X-Stream-Token", token);
        if (body == null) request.GET();
        else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s: %s", path, response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> captureHttp(Fixture f, String owner, String streamToken, String method, String path)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port + path))
                .timeout(Duration.ofMinutes(5)).header("X-Tenant-Id", f.tenant).header("Authorization", "Bearer " + owner)
                .header("X-Stream-Token", streamToken);
        if (method.equals("POST")) request.POST(HttpRequest.BodyPublishers.noBody()); else request.GET();
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode assertCaptureHttp(Fixture f, String owner, String streamToken, String method, String path, int status)
            throws Exception {
        var response = captureHttp(f, owner, streamToken, method, path);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static Map<String, Object> j29StreamState(String tenant, String session) throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = db.prepareStatement("SELECT last_sequence,source_cursor,version,acknowledgement_revision FROM media_stream_sessions WHERE tenant_id=? AND session_id=?")) {
            query.setString(1, tenant); query.setString(2, session);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return Map.of("last_sequence", row.getLong(1), "source_cursor", row.getLong(2),
                        "version", row.getLong(3), "acknowledgement_revision", row.getLong(4));
            }
        }
    }

    private static void j29AssertCaptureFingerprints(String tenant, String session,
            List<Map<String, Object>> frames, int expectedCount) throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = db.prepareStatement("""
                     SELECT frame_sequence,capture_fingerprint FROM media_stream_frame_outcomes
                     WHERE tenant_id=? AND session_id=? AND outcome='ACK' ORDER BY frame_sequence
                     """)) {
            query.setString(1, tenant); query.setString(2, session);
            try (var rows = query.executeQuery()) {
                int i = 0;
                while (rows.next()) {
                    assertThat(i).isLessThan(expectedCount);
                    assertThat(rows.getLong(1)).isEqualTo(i);
                    Map<String, Object> frame = frames.get(i);
                    String timing = "audio";
                    if (frame.get("video") instanceof Map<?, ?> video) {
                        timing = "video:" + video.get("keyFrame") + ":KNOWN:" + video.get("ticks") + ":"
                                + video.get("numerator") + ":" + video.get("denominator");
                    }
                    String proof = "capture-v1:" + frame.get("sha256") + ":" + frame.get("transportMillis") + ":" + timing;
                    assertThat(rows.getString(2)).isEqualTo(sha256(proof.getBytes(StandardCharsets.UTF_8)));
                    i++;
                }
                assertThat(i).isEqualTo(expectedCount);
            }
        }
    }

    private static String j29ReplaceFingerprint(String tenant, String session, long sequence, String replacement)
            throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            db.setAutoCommit(false);
            String previous;
            try (var read = db.prepareStatement("""
                    SELECT capture_fingerprint FROM media_stream_frame_outcomes
                    WHERE tenant_id=? AND session_id=? AND frame_sequence=? FOR UPDATE
                    """)) {
                read.setString(1, tenant); read.setString(2, session); read.setLong(3, sequence);
                try (var row = read.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    previous = row.getString(1);
                    assertThat(previous).matches("[a-f0-9]{64}");
                }
            }
            try (var update = db.prepareStatement("""
                    UPDATE media_stream_frame_outcomes SET capture_fingerprint=?
                    WHERE tenant_id=? AND session_id=? AND frame_sequence=?
                    """)) {
                update.setString(1, replacement); update.setString(2, tenant);
                update.setString(3, session); update.setLong(4, sequence);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            db.commit();
            return previous;
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MEDIA_DEV_CANONICAL_TRANSCODE_DIAGNOSTIC", matches = "true")
    void diagnosesCanonicalTranscodeAdmissionAtOneAndSixteenClients() throws Exception {
        Fixture f = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture gateway = null;
        Process launcher = null;
        String authSchema = null;
        Path provisionLog = Files.createTempFile("media-canonical-admission-owner-", ".log");
        try {
            String run = UUID.randomUUID().toString().replace("-", "");
            String tenant = "tenant-admission-" + run;
            String subject = "owner-admission-" + run;
            RSAKey key = new RSAKeyGenerator(2048).keyID("admission-" + run).generate();
            idp = oidcJwksServer(key);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwks = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            f = canonicalTranscodeFixtureWithPostgresProfileAuthority(tenant, principal);
            String poolSize = System.getenv().getOrDefault("MEDIA_DEV_CANONICAL_TRANSCODE_DIAGNOSTIC_POOL_SIZE", "4");
            int parsedPoolSize = Integer.parseInt(poolSize);
            if (parsedPoolSize < 1 || parsedPoolSize > 64) throw new IllegalArgumentException("diagnostic pool size must be 1..64");
            f.environment.put("MEDIA_POSTGRES_POOL_SIZE", Integer.toString(parsedPoolSize));
            System.out.println("CANONICAL_ADMISSION_CONFIG postgres_pool=" + parsedPoolSize);
            f.environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            f.environment.put("MEDIA_OIDC_ISSUER", issuer);
            f.environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            f.environment.put("MEDIA_OIDC_JWKS_URI", jwks);
            f.environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            f.environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            f.environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            f.environment.put("MEDIA_OIDC_REQUIRED", "true");
            f.environment.put("MEDIA_DEV_SOURCE_RIGHTS_OPERATOR_PERMISSION", "media:source-rights:dev:provision");
            String workspace = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            authSchema = "auth_j20_" + run;
            createSchema(authSchema);
            String authJdbc = schemaJdbcUrl(authSchema);
            MediaSharedAuthGatewayFixture.migrate(authJdbc, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant now = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(authJdbc, POSTGRES.getUsername(), POSTGRES.getPassword(),
                    tenant, principal, workspace, UUID.randomUUID().toString(), 1, "ACTIVE", now.minusSeconds(1),
                    now.plusSeconds(3600), null, java.util.Set.of("media.operation-slice.list-projects.v1",
                            "media.operation-slice.begin-upload.v1", "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1", "media.operation-slice.submit-job.v1",
                            "media.operation.job.submit.v1"));
            var authCapacity = new MediaSharedAuthGatewayFixture.DatabaseCapacity(16, 20);
            System.out.printf("CANONICAL_ADMISSION_AUTH_CONFIG db_workers=%d db_pool=%d%n",
                    authCapacity.workers(), authCapacity.poolSize());
            gateway = MediaSharedAuthGatewayFixture.startWithDatabaseCapacity(f.gate.resolve("shared-auth"), authJdbc,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwks,
                    "ghatana-media", "workspace-membership", authCapacity);
            f.environment.put("AUTH_GATEWAY_URL", gateway.baseUrl());
            f.environment.put("JAVA_TOOL_OPTIONS", gateway.javaToolOptions());
            f.environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspace);
            String owner = issueOidcToken(key, issuer, tenant, subject, List.of("media:artifact:create",
                    "media:artifact:write", "media:artifact:read", "media:job:create", "media:job:read",
                    "media:job:cancel", "media:job:reconcile", "media:project:dev:write",
                    "media:source-rights:dev:provision"));
            launcher = start(f, false);
            HttpResponse<String> selection = http(f, tenant, owner, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selection.statusCode()).as(selection.body()).isEqualTo(204);
            JsonNode master = coreProvisionerResult(runCoreProvisioner(f.classpath, f.environment, owner,
                    provisionLog, "master", List.of(f.run)), "scope");
            JsonNode wav = master.path("wav");
            JsonNode report = master.path("reportArtifact");
            List<String> scope = List.of("--report-artifact-id", report.path("artifactId").asString(),
                    "--report-version-id", report.path("artifactVersionId").asString(), "--operation", "transcode",
                    "--purpose", "delivery", "--region", "local", "--provider-retention", "TRANSIENT",
                    "--expires-at", Instant.now().plusSeconds(7200).toString(), "--correlation-id", "admission-owner-" + f.run);
            JsonNode applied = coreProvisionerResult(runCoreProvisioner(f.classpath, f.environment, owner,
                    provisionLog, "apply", scope), "status");
            assertThat(applied.path("status").asString()).isEqualTo("APPLIED");
            assertThat(applied.path("source").asString()).isEqualTo(new MediaArtifactVersionReference(
                    wav.path("artifactId").asString(), wav.path("artifactVersionId").asString()).canonicalRef());
            var stored = MediaDevLiveFixtures.storedArtifact(POSTGRES, tenant, principal, wav.path("artifactId").asString());
            assertThat(stored.versionId()).isEqualTo(wav.path("artifactVersionId").asString());
            byte[] bytes = MediaDevLiveFixtures.s3Bytes(LOCALSTACK, f.bucket, stored);
            assertThat(sha256(bytes)).isEqualTo(wav.path("sha256").asString());
            Source source = new Source(wav.path("artifactId").asString(), stored.versionId(), stored.sha256(), bytes);
            stop(launcher);
            launcher = null;
            seedTestTranscodeProfileApproval(f);
            installExactTranscodePolicy(f, source, "ALLOW");
            addAdmissionLifecyclePolicy(f, workspace);
            launcher = start(f, true);
            selection = http(f, tenant, owner, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selection.statusCode()).as(selection.body()).isEqualTo(204);
            hold(f, "before-effect", source);
            long artifactBaseline = artifactRows(f);
            var admitted = new java.util.concurrent.ConcurrentLinkedQueue<String>();
            for (int clients : new int[]{1, 16}) {
                diagnoseAdmissionTier(f, owner, source, clients, clients == 1 ? 8 : 2, admitted);
            }
            assertThat(admitted).hasSize(40).doesNotHaveDuplicates();
            // The provider has eight workers. Drain only jobs individually observed at the held
            // pre-effect boundary so subsequent queued provider calls can reach that same gate.
            cancelObservedAdmissionJobs(f, owner, source, admitted);
            assertThat(artifactRows(f)).as("held admissions do not register outputs").isEqualTo(artifactBaseline);
        } finally {
            // Keep the gate held until the launcher is stopped, including on a failed or timed-out submission.
            if (launcher != null) stop(launcher);
            if (f != null) clearGate(f);
            if (gateway != null) gateway.close();
            if (idp != null) idp.stop(0);
            if (f != null) {
                cleanup(f);
                dropSchema("media_dev_job_restart_" + f.run);
                Path services = Path.of(f.classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), 2)[0]);
                if (services.getFileName().toString().startsWith("media-job-restart-services-")) {
                    try (Stream<Path> files = Files.walk(services)) {
                        files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                    }
                }
                Files.deleteIfExists(f.log);
            }
            if (authSchema != null) dropSchema(authSchema);
            Files.deleteIfExists(provisionLog);
        }
    }

    @Test
    void identicalFfmpegBytesFromDistinctJobsKeepSeparateImmutableDeliveryPackages() throws Exception {
        Fixture f = fixture(true);
        Process launcher = null;
        try {
            launcher = start(f, true);
            String owner = token(f.tenant, f.principal);
            Source source = upload(f, owner, 17);
            Source ordinaryDedup = upload(f, owner, 17, "ordinary-dedup-" + f.run);
            assertThat(ordinaryDedup.artifactId()).isEqualTo(source.artifactId());
            assertThat(ordinaryDedup.versionId()).isEqualTo(source.versionId());
            String firstKey = "equal-output-first-" + f.run;
            String secondKey = "equal-output-second-" + f.run;
            String firstJobId = submit(f, owner, source, firstKey, Map.of()).path("jobId").asString();
            JsonNode first = awaitStatus(f, owner, firstJobId, "COMPLETED", 25).path("result");
            String secondJobId = submit(f, owner, source, secondKey, Map.of()).path("jobId").asString();
            JsonNode second = awaitStatus(f, owner, secondJobId, "COMPLETED", 25).path("result");
            assertThat(secondJobId).isNotEqualTo(firstJobId);
            assertThat(first.path("outputSha256").asString()).isEqualTo(second.path("outputSha256").asString());

            var firstVersion = MediaArtifactVersionReference.parse(first.path("outputVersionRefs").get(0).asString());
            var secondVersion = MediaArtifactVersionReference.parse(second.path("outputVersionRefs").get(0).asString());
            assertThat(firstVersion.artifactId()).isNotEqualTo(secondVersion.artifactId());
            assertThat(firstVersion.versionId()).isNotEqualTo(secondVersion.versionId());
            var firstStored = MediaDevLiveFixtures.storedArtifact(POSTGRES, f.tenant, f.principal, firstVersion.artifactId());
            var secondStored = MediaDevLiveFixtures.storedArtifact(POSTGRES, f.tenant, f.principal, secondVersion.artifactId());
            assertThat(firstStored.versionId()).isEqualTo(firstVersion.versionId());
            assertThat(secondStored.versionId()).isEqualTo(secondVersion.versionId());
            assertThat(firstStored.objectReference()).isNotEqualTo(secondStored.objectReference());
            byte[] firstBytes = MediaDevLiveFixtures.s3Bytes(LOCALSTACK, f.bucket, firstStored);
            byte[] secondBytes = MediaDevLiveFixtures.s3Bytes(LOCALSTACK, f.bucket, secondStored);
            assertThat(firstBytes).containsExactly(secondBytes);
            assertThat(sha256(firstBytes)).isEqualTo(first.path("outputSha256").asString());
            Map<String, String> producingJobs = Map.of(
                    firstVersion.artifactId(), firstJobId, secondVersion.artifactId(), secondJobId);
            try (var connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var query = connection.prepareStatement(
                         "SELECT artifact_id,metadata_json FROM media_artifacts "
                                 + "WHERE tenant_id=? AND principal_id=? AND artifact_id IN (?,?)")) {
                query.setString(1, f.tenant);
                query.setString(2, f.principal);
                query.setString(3, firstVersion.artifactId());
                query.setString(4, secondVersion.artifactId());
                try (var rows = query.executeQuery()) {
                    int checked = 0;
                    while (rows.next()) {
                        String jobId = producingJobs.get(rows.getString("artifact_id"));
                        JsonNode metadata = JSON.readTree(rows.getString("metadata_json"));
                        assertThat(metadata.path("jobId").asString()).isEqualTo(jobId);
                        assertThat(metadata.path("attemptId").asString())
                                .isEqualTo(MediaAttemptId.fromPersistedKey(f.tenant, jobId, 1));
                        assertThat(metadata.path("derivedFromArtifactVersionId").asString()).isEqualTo(source.versionId());
                        checked++;
                    }
                    assertThat(checked).isEqualTo(2);
                }
            }

            assertThat(submit(f, owner, source, firstKey, Map.of()).path("jobId").asString()).isEqualTo(firstJobId);
            assertThat(get(f, owner, firstJobId).path("result").path("outputVersionRefs"))
                    .isEqualTo(first.path("outputVersionRefs"));
            assertThat(artifactRows(f)).isEqualTo(3);
        } finally {
            if (launcher != null) stop(launcher);
            cleanup(f);
        }
    }

    @Test
    void renderRouteRejectsPxd291CandidateBeforeEffectsWithCurrentAuthorities()
            throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of(System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg")))
                        && Files.isExecutable(Path.of(System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe"))),
                "real FFmpeg and ffprobe are required for software-path evidence");
        Fixture f = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        Path ownerHarnessLog = Files.createTempFile("media-pxd291-source-owner-", ".log");
        Process launcher = null;
        String sharedSchema = null;
        try {
            String run = UUID.randomUUID().toString().replace("-", "");
            String tenant = "tenant-pxd291-" + run;
            String subject = "owner-pxd291-" + run;
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("pxd291-" + run).generate();
            idp = oidcJwksServer(signingKey);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            f = canonicalTranscodeFixtureWithPostgresProfileAuthority(tenant, principal);
            f.environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            f.environment.put("MEDIA_OIDC_ISSUER", issuer);
            f.environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            f.environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            f.environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            f.environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            f.environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            f.environment.put("MEDIA_OIDC_REQUIRED", "true");
            f.environment.put("MEDIA_DEV_SOURCE_RIGHTS_OPERATOR_PERMISSION", "media:source-rights:dev:provision");

            String workspace = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            sharedSchema = "auth_j20_" + run;
            createSchema(sharedSchema);
            String sharedJdbcUrl = schemaJdbcUrl(sharedSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    sharedJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant membershipNow = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    sharedJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal,
                    workspace, UUID.randomUUID().toString(), 1, "ACTIVE", membershipNow.minusSeconds(1),
                    membershipNow.plusSeconds(3_600), null, java.util.Set.of(
                            "media.operation-slice.list-projects.v1",
                            "media.operation-slice.begin-upload.v1",
                            "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1",
                            "media.operation-slice.submit-job.v1",
                            "media.operation.job.submit.v1",
                            Operation.FEED_READ.membershipScope(),
                            Operation.CHECKPOINT_READ.membershipScope(),
                            Operation.CHECKPOINT_ACK.membershipScope(),
                            Operation.PROJECTION_APPLY.membershipScope(),
                            Operation.TERMINAL_JOB_READBACK.membershipScope()));
            Path sharedWork = f.gate.resolve("shared-auth");
            authGateway = MediaSharedAuthGatewayFixture.start(sharedWork, sharedJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwksUri,
                    "ghatana-media", "workspace-membership");
            f.environment.put("AUTH_GATEWAY_URL", authGateway.baseUrl());
            f.environment.put("JAVA_TOOL_OPTIONS", authGateway.javaToolOptions());
            f.environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspace);
            installWorkspaceLifecyclePolicy(f, workspace);

            String owner = issueOidcToken(signingKey, issuer, f.tenant, subject,
                    List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                            "media:job:create", "media:job:read",
                            "media:project:dev:write", "media:source-rights:dev:provision", "media:job:reconcile"));
            launcher = start(f, false);
            HttpResponse<String> selectedWorkspace = http(f, f.tenant, owner, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selectedWorkspace.statusCode()).as(selectedWorkspace.body()).isEqualTo(204);

            // The Core source owner uses the checked-in DEV master/report and provisioning API. It records the
            // exact source-clock evidence in PostgreSQL and never treats the synthetic nonhuman fixture as a human
            // voice or as production authority.
            JsonNode master = coreProvisionerResult(runCoreProvisioner(f.classpath, f.environment, owner,
                    ownerHarnessLog, "master", List.of(f.run)), "scope");
            assertThat(master.path("scope").asString()).isEqualTo("DEV_ONLY");
            String sourceClockEvidenceRef = master.path("report").path("sourceClockEvidence")
                    .path("evidenceRef").asString();
            assertThat(sourceClockEvidenceRef).matches("sha256:[0-9a-f]{64}");
            JsonNode wav = master.path("wav");
            JsonNode report = master.path("reportArtifact");
            List<String> ownerScope = List.of("--report-artifact-id", report.path("artifactId").asString(),
                    "--report-version-id", report.path("artifactVersionId").asString(),
                    "--operation", "transcode", "--purpose", "delivery", "--region", "local",
                    "--provider-retention", "TRANSIENT", "--expires-at", Instant.now().plusSeconds(7_200).toString(),
                    "--correlation-id", "pxd291-source-owner-" + f.run);
            owner = issueOidcToken(signingKey, issuer, f.tenant, subject,
                    List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                            "media:job:create", "media:job:read",
                            "media:project:dev:write", "media:source-rights:dev:provision", "media:job:reconcile"));
            JsonNode applied = coreProvisionerResult(runCoreProvisioner(
                    f.classpath, f.environment, owner, ownerHarnessLog, "apply", ownerScope), "status");
            assertThat(applied.path("status").asString()).isEqualTo("APPLIED");
            assertThat(applied.path("source").asString()).isEqualTo(
                    new MediaArtifactVersionReference(wav.path("artifactId").asString(),
                            wav.path("artifactVersionId").asString()).canonicalRef());
            assertThat(applied.path("provenance").asString()).isEqualTo(
                    new MediaArtifactVersionReference(report.path("artifactId").asString(),
                            report.path("artifactVersionId").asString()).canonicalRef());
            assertThat(applied.path("sourceClockEvidenceRef").asString()).isEqualTo(sourceClockEvidenceRef);
            assertThat(applied.path("sourceSha256").asString()).isEqualTo(wav.path("sha256").asString());
            var storedSource = MediaDevLiveFixtures.storedArtifact(
                    POSTGRES, f.tenant, f.principal, wav.path("artifactId").asString());
            assertThat(storedSource.versionId()).isEqualTo(wav.path("artifactVersionId").asString());
            assertThat(storedSource.contentType()).isEqualTo("audio/wav");
            assertThat(storedSource.sha256()).isEqualTo(wav.path("sha256").asString());
            assertThat(storedArtifactWorkspaceId(f, wav.path("artifactId").asString(), storedSource.versionId()))
                    .isEqualTo(workspace);
            byte[] sourceBytes = MediaDevLiveFixtures.s3Bytes(LOCALSTACK, f.bucket, storedSource);
            assertThat(sha256(sourceBytes)).isEqualTo(wav.path("sha256").asString());
            Source source = new Source(wav.path("artifactId").asString(), storedSource.versionId(), storedSource.sha256(),
                    sourceBytes);
            long sourceArtifactBaseline = artifactRows(f);
            assertThat(sourceArtifactBaseline).as("owner master artifacts are already registered").isPositive();
            long lifecycleOutboxBaseline = lifecycleOutboxCount(f);

            stop(launcher);
            launcher = null;

            // This isolated test record exercises the installed PostgreSQL reader. It is synthetic test
            // authority and does not represent a real provider approval or profile qualification.
            seedTestTranscodeProfileApproval(f);
            installExactTranscodePolicy(f, source, "ALLOW");
            owner = issueOidcToken(signingKey, issuer, f.tenant, subject,
                    List.of("media:artifact:create", "media:artifact:read", "media:job:create", "media:job:read",
                            "media:project:dev:write", "media:job:reconcile"));
            launcher = start(f, true);

            String requestId = "canonical-pxd291-" + f.run;
            Map<String, Object> rejectedRequest = new HashMap<>(canonicalTranscodeRequest(source, requestId, true));
            // An exact source must still be rejected when the requested configuration differs from the owner record.
            rejectedRequest.put("profile", Map.of("profileRef", "codec@v1", "profileVersion", "v1",
                    "profileVersionRef", "codec@v1", "configurationDigest", "sha256:" + "b".repeat(64)));
            String canonicalRequestBody = JSON.writeValueAsString(rejectedRequest);
            long attemptBaseline = processingAttemptCount(f);
            long providerEntryBaseline = directoryEntryCount(f.spool);
            HttpResponse<String> candidate = http(f, f.tenant, owner, "POST", "/api/v2/jobs",
                    canonicalRequestBody);
            assertThat(candidate.statusCode()).as(candidate.body()).isEqualTo(422);
            assertThat(JSON.readTree(candidate.body()).path("error").path("code").asString())
                    .isEqualTo("PROFILE_NOT_ADMITTED");
            assertThat(jobCountByRequest(f, requestId)).isZero();
            assertThat(processingAttemptCount(f)).isEqualTo(attemptBaseline);
            assertThat(artifactRows(f)).isEqualTo(sourceArtifactBaseline);
            assertThat(lifecycleOutboxCount(f)).isEqualTo(lifecycleOutboxBaseline);
            assertThat(directoryEntryCount(f.spool)).isEqualTo(providerEntryBaseline);
        } finally {
            if (launcher != null) stop(launcher);
            if (authGateway != null) authGateway.close();
            if (idp != null) idp.stop(0);
            if (f != null) cleanup(f);
            if (sharedSchema != null) dropSchema(sharedSchema);
            Files.deleteIfExists(ownerHarnessLog);
        }
    }


    @Test
    void testCanonicalTranscodeFailsClosedWithoutSubmitScopeOrOwnerWorkspace() throws Exception {
        Fixture f = null;
        HttpServer idp = null;
        Process launcher = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        Path sharedWork = null;
        String sharedSchema = null;
        try {
            String run = UUID.randomUUID().toString().replace("-", "");
            String tenant = "tenant-pxd291-denied-" + run;
            String subject = "owner-pxd291-denied-" + run;
            String workspace = "workspace-preference-only-" + run;
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("pxd291-denied-" + run).generate();
            idp = oidcJwksServer(signingKey);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            f = fixture(false, false, false, tenant, principal);
            f.environment.put("MEDIA_OIDC_ISSUER", issuer);
            f.environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            f.environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            f.environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            f.environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            f.environment.put("MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0");
            f.environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            f.environment.put("MEDIA_OIDC_REQUIRED", "true");

            sharedSchema = "auth_j20_" + run;
            createSchema(sharedSchema);
            String sharedJdbcUrl = schemaJdbcUrl(sharedSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    sharedJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant now = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    sharedJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal,
                    workspace, UUID.randomUUID().toString(), 1, "ACTIVE", now.minusSeconds(1),
                    now.plusSeconds(600), null, java.util.Set.of(
                            "media.operation-slice.list-projects.v1",
                            "media.operation-slice.begin-upload.v1",
                            "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1"));
            sharedWork = f.gate.resolve("shared-auth");
            authGateway = MediaSharedAuthGatewayFixture.start(sharedWork, sharedJdbcUrl,
                    POSTGRES.getUsername(), POSTGRES.getPassword(), freePort(), issuer, jwksUri,
                    "ghatana-media", "workspace-membership");
            f.environment.put("AUTH_GATEWAY_URL", authGateway.baseUrl());
            f.environment.put("JAVA_TOOL_OPTIONS", authGateway.javaToolOptions());

            String owner = issueOidcToken(signingKey, issuer, f.tenant, subject,
                    List.of("media:artifact:create", "media:artifact:write", "media:artifact:read", "media:job:create",
                            "media:job:read", "media:project:dev:read"));
            launcher = start(f, true);

            HttpResponse<String> actualMembership = authGateway.resolveMembership(owner, f.tenant, workspace,
                    "media.operation-slice.list-projects.v1");
            assertThat(actualMembership.statusCode()).as(actualMembership.body()).isEqualTo(200);
            JsonNode actualMembershipBody = JSON.readTree(actualMembership.body());
            assertThat(actualMembershipBody.path("decision").asString()).isEqualTo("ALLOWED");
            assertThat(actualMembershipBody.path("grantedScopes").get(0).asString())
                    .isEqualTo("media.operation-slice.list-projects.v1");
            assertThat(authGateway.membershipResolveCount()).isEqualTo(1);

            HttpResponse<String> selectedWorkspace = http(f, f.tenant, owner, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selectedWorkspace.statusCode()).as(selectedWorkspace.body()).isEqualTo(204);

            Source source = upload(f, owner, 1, "pxd291-denied-source-" + run);

            String requestId = "canonical-pxd291-denied-" + run;
            String requestBody = JSON.writeValueAsString(canonicalTranscodeRequest(source, requestId));
            long artifactsBefore = artifactRows(f);
            long outboxBefore = lifecycleOutboxCount(f);
            long providerEntriesBefore = directoryEntryCount(f.spool);

            HttpResponse<String> denied = http(f, f.tenant, owner, "POST", "/api/v2/jobs", requestBody);
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            assertThat(JSON.readTree(denied.body()).path("error").path("code").asString())
                    .isEqualTo("WORKSPACE_ACCESS_DENIED");
            assertThat(jobCountByRequest(f, requestId)).isZero();
            assertThat(artifactRows(f)).isEqualTo(artifactsBefore);
            assertThat(lifecycleOutboxCount(f)).isEqualTo(outboxBefore);
            assertThat(directoryEntryCount(f.spool)).isEqualTo(providerEntriesBefore);
            assertThat(providerEntriesBefore).isZero();

            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
                 var clearSelection = connection.prepareStatement("DELETE FROM \"media_dev_job_restart_"
                         + f.run + "\".media_dev_workspace_context WHERE tenant_id=? AND principal_id=?")) {
                clearSelection.setString(1, f.tenant);
                clearSelection.setString(2, f.principal);
                assertThat(clearSelection.executeUpdate()).isEqualTo(1);
            }
            HttpResponse<String> noWorkspace = http(f, f.tenant, owner, "POST", "/api/v2/jobs", requestBody);
            assertThat(noWorkspace.statusCode()).as(noWorkspace.body()).isEqualTo(403);
            assertThat(JSON.readTree(noWorkspace.body()).path("error").path("code").asString())
                    .isEqualTo("WORKSPACE_ACCESS_DENIED");
            assertThat(jobCountByRequest(f, requestId)).isZero();
            assertThat(artifactRows(f)).isEqualTo(artifactsBefore);
            assertThat(lifecycleOutboxCount(f)).isEqualTo(outboxBefore);
            assertThat(directoryEntryCount(f.spool)).isEqualTo(providerEntriesBefore);
        } finally {
            if (launcher != null) stop(launcher);
            if (authGateway != null) authGateway.close();
            if (idp != null) idp.stop(0);
            if (f != null) cleanup(f);
            if (sharedSchema != null) dropSchema(sharedSchema);
        }
    }

    @Test
    void profilesRealDevTranscodeAtOneSixteenAndSixtyFourClients() throws Exception {
        profileFfmpegDeliveries(false);
    }

    @Test
    void concurrentJobsFromOneSourcePreserveDistinctPackagesAndExactReplay() throws Exception {
        profileFfmpegDeliveries(true);
    }

    private static void profileFfmpegDeliveries(boolean sharedSource) throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("MEDIA_DEV_TRANSCODE_RESOURCE_PROFILE")),
                "set MEDIA_DEV_TRANSCODE_RESOURCE_PROFILE=true for the local diagnostic");
        Fixture f = fixture(true);
        if (sharedSource || "true".equals(System.getenv("MEDIA_DEV_TRANSCODE_RESOURCE_PROFILE_DEFAULT_POOL"))) {
            f.environment.remove("MEDIA_POSTGRES_POOL_SIZE");
        }
        Process launcher = null;
        try {
            launcher = start(f, true);
            System.out.println("DEV_TRANSCODE_PROFILE postgres_pool="
                    + f.environment.getOrDefault("MEDIA_POSTGRES_POOL_SIZE", "provider-default"));
            String owner = token(f.tenant, f.principal);
            Source commonSource = sharedSource ? upload(f, owner, 17) : null;
            int sources = sharedSource ? 1 : 0;
            int completed = 0;
            var versions = new java.util.HashSet<MediaArtifactVersionReference>();
            var objectReferences = new java.util.HashSet<String>();
            var outputDigests = new java.util.HashSet<String>();
            List<String> failures = new ArrayList<>();
            for (int concurrency : new int[]{1, 16, 64}) {
                var tasks = new ArrayList<java.util.concurrent.Callable<ProfiledDelivery>>();
                AtomicInteger readinessRetries = new AtomicInteger();
                try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
                    for (int index = 0; index < concurrency; index++) {
                        Source source = sharedSource ? commonSource : upload(f, owner, ++sources);
                        String requestId = "profile-" + f.run + "-" + concurrency + "-" + index;
                        tasks.add(() -> profileTranscode(f, client, owner, source, requestId, readinessRetries));
                    }
                    long cpuBefore = processCpuMillis(launcher);
                    long before = System.nanoTime();
                    List<java.util.concurrent.Future<ProfiledDelivery>> results;
                    var workers = java.util.concurrent.Executors.newFixedThreadPool(concurrency);
                    try {
                        results = workers.invokeAll(tasks, 65, TimeUnit.SECONDS);
                    } finally {
                        workers.shutdownNow();
                        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                    }
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
                    long cpuAfter = processCpuMillis(launcher);
                    List<Long> latencies = new ArrayList<>();
                    for (var result : results) {
                        try {
                            ProfiledDelivery delivery = result.get();
                            var stored = MediaDevLiveFixtures.storedArtifact(
                                    POSTGRES, f.tenant, f.principal, delivery.version().artifactId());
                            assertThat(stored.versionId()).isEqualTo(delivery.version().versionId());
                            assertThat(stored.contentType()).isEqualTo("audio/flac");
                            assertThat(stored.sha256()).isEqualTo(delivery.sha256());
                            assertThat(sha256(MediaDevLiveFixtures.s3Bytes(LOCALSTACK, f.bucket, stored)))
                                    .isEqualTo(delivery.sha256());
                            if (sharedSource) {
                                assertThat(versions.add(delivery.version())).as("new exact asset version per attempt").isTrue();
                                assertThat(objectReferences.add(stored.objectReference()))
                                        .as("separate physical object per attempt").isTrue();
                                outputDigests.add(delivery.sha256());
                                assertProfileReplay(f, client, owner, delivery);
                            }
                            latencies.add(delivery.elapsedMillis());
                        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException failed) {
                            failures.add("clients=" + concurrency + " "
                                    + (failed.getCause() == null ? failed : failed.getCause()));
                        }
                    }
                    completed += latencies.size();
                    latencies.sort(Long::compareTo);
                    System.out.printf(java.util.Locale.ROOT,
                            "DEV_TRANSCODE_RESOURCE clients=%d completed=%d failed=%d readiness_retries=%d "
                                    + "elapsed_ms=%d p50_ms=%s p95_ms=%s launcher_cpu_ms=%s launcher_rss_high_water_kib=%s%n",
                            concurrency, latencies.size(), concurrency - latencies.size(), readinessRetries.get(),
                            elapsedMs, profilePercentile(latencies, 50), profilePercentile(latencies, 95),
                            cpuBefore >= 0 && cpuAfter >= cpuBefore ? Long.toString(cpuAfter - cpuBefore) : "NOT_MEASURED",
                            processRssHighWaterKib(launcher));
                }
            }
            assertThat(failures).isEmpty();
            if (sharedSource) assertThat(outputDigests).hasSize(1);
            assertThat(artifactRows(f)).isEqualTo(sources + completed);
        } finally {
            if (launcher != null) stop(launcher);
            cleanup(f);
        }
    }

    private record ProfiledDelivery(long elapsedMillis, String requestBody, String jobId,
                                    MediaArtifactVersionReference version, String sha256) { }

    private record AdmissionObservation(double clientMs, double handlerMs, double workspaceMs, double gatewayMs) { }

    @SuppressWarnings("unchecked")
    private static void addAdmissionLifecyclePolicy(Fixture f, String workspace) throws Exception {
        Path snapshot = Path.of(f.environment.get("MEDIA_POLICY_SNAPSHOT_PATH"));
        Map<String, Object> policy = JSON.readValue(Files.readAllBytes(snapshot), Map.class);
        List<Map<String, Object>> rules = new ArrayList<>((List<Map<String, Object>>) policy.get("rules"));
        rules.addAll(exactLifecyclePolicyRules(f, workspace, null));
        policy.put("rules", rules);
        byte[] bytes = JSON.writeValueAsBytes(policy);
        Files.write(snapshot, bytes);
        f.environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
    }

    private static void diagnoseAdmissionTier(Fixture f, String owner, Source source, int clients, int rounds,
            java.util.concurrent.ConcurrentLinkedQueue<String> admitted) throws Exception {
        Map<String, Double> before = admissionMetrics(f, owner);
        var ready = new CountDownLatch(clients);
        var begin = new CountDownLatch(1);
        var workers = java.util.concurrent.Executors.newFixedThreadPool(clients);
        List<AdmissionObservation> observations = new ArrayList<>();
        long started = System.nanoTime();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            List<java.util.concurrent.Future<List<AdmissionObservation>>> futures = new ArrayList<>();
            try {
                for (int index = 0; index < clients; index++) {
                    int worker = index;
                    futures.add(workers.submit(() -> {
                        ready.countDown();
                        if (!begin.await(10, TimeUnit.SECONDS)) throw new AssertionError("admission start timed out");
                        List<AdmissionObservation> results = new ArrayList<>();
                        for (int round = 0; round < rounds; round++) {
                            String requestId = "admission-" + f.run + "-" + clients + "-" + worker + "-" + round;
                            String body = JSON.writeValueAsString(canonicalTranscodeRequest(source, requestId, true));
                            long start = System.nanoTime();
                            HttpResponse<String> response = http(f, client, f.tenant, owner, "POST", "/api/v2/jobs", body);
                            double elapsed = (System.nanoTime() - start) / 1_000_000.0;
                            assertThat(response.statusCode()).as("canonical admission %s: %s", requestId, response.body())
                                    .isEqualTo(202);
                            JsonNode result = JSON.readTree(response.body());
                            assertThat(result.path("outcome").asString()).isEqualTo("REQUEST_ACKNOWLEDGED");
                            String jobId = result.path("durableAdmissionReceipt").path("jobId").asString();
                            assertThat(jobId).isNotBlank();
                            admitted.add(jobId);
                            String timing = response.headers().firstValue("Server-Timing").orElseThrow();
                            results.add(new AdmissionObservation(elapsed, serverTimingMs(timing, "media-handler"),
                                    serverTimingMs(timing, "workspace-authority"), serverTimingMs(timing, "gateway-dispatch")));
                        }
                        return results;
                    }));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                started = System.nanoTime();
                begin.countDown();
                for (var future : futures) observations.addAll(future.get(90, TimeUnit.SECONDS));
            } finally {
                begin.countDown();
                workers.shutdownNow();
                assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
        }
        double wallMs = (System.nanoTime() - started) / 1_000_000.0;
        // Admission returns after durable acceptance; activation runs independently. Observe its
        // real completion before collecting this tier's stage and pool deltas.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        Map<String, Double> after;
        while (true) {
            after = admissionMetrics(f, owner);
            double persisted = metricDelta(before, after,
                    "media_transcode_admission_duration_seconds_count{stage=\"effect_persist\"}");
            if (persisted >= clients * rounds) break;
            assertThat(System.nanoTime()).as("durable transcode activations for tier").isLessThan(deadline);
            Thread.sleep(50);
        }
        for (String stage : List.of("total", "gateway_queue", "oidc_verification", "source_workspace", "workspace_authority", "auth_gateway", "auth_gateway_round_trip", "profile", "source", "rights",
                "consent", "durable_read", "durable_write", "dispatch", "activation_queue", "activation", "effect_authority", "effect_persist")) {
            String prefix = "media_transcode_admission_duration_seconds_";
            String labels = "{stage=\"" + stage + "\"}";
            double count = metricDelta(before, after, prefix + "count" + labels);
            double seconds = metricDelta(before, after, prefix + "sum" + labels);
            assertThat(count).as("%s observations", stage).isGreaterThanOrEqualTo(clients * rounds);
            System.out.printf(java.util.Locale.ROOT, "CANONICAL_ADMISSION_STAGE clients=%d stage=%s count=%.0f total_ms=%.3f%n",
                    clients, stage, count, seconds * 1000);
        }
        // These counters exist only when the active source authority exports them.
        // Report actual paired observations without manufacturing missing stages.
        for (String stage : List.of("source_read", "source_policy", "project_policy", "issue", "evidence_read")) {
            String labels = "{stage=\"" + stage + "\"}";
            String countKey = "media_source_authorization_duration_seconds_count" + labels;
            String sumKey = "media_source_authorization_duration_seconds_sum" + labels;
            if (!before.containsKey(countKey) || !after.containsKey(countKey)
                    || !before.containsKey(sumKey) || !after.containsKey(sumKey)) continue;
            double count = metricDelta(before, after, countKey);
            double seconds = metricDelta(before, after, sumKey);
            System.out.printf(java.util.Locale.ROOT,
                    "CANONICAL_SOURCE_AUTHORIZATION_STAGE clients=%d stage=%s count=%.0f total_ms=%.3f%n",
                    clients, stage, count, seconds * 1000);
        }
        for (String poolMetric : List.of("media_postgresql_pool_checkout_duration_seconds_count",
                "media_postgresql_pool_checkout_duration_seconds_sum", "media_postgresql_pool_usage_duration_seconds_count",
                "media_postgresql_pool_usage_duration_seconds_sum", "media_postgresql_pool_checkout_timeouts_total")) {
            String value = before.containsKey(poolMetric) && after.containsKey(poolMetric)
                    ? Double.toString(metricDelta(before, after, poolMetric)) : "NOT_MEASURED";
            System.out.printf("CANONICAL_ADMISSION_PROCESS_POOL clients=%d metric=%s delta=%s%n", clients, poolMetric, value);
        }
        System.out.printf(java.util.Locale.ROOT,
                "CANONICAL_ADMISSION clients=%d rounds=" + rounds + " completed=%d wall_ms=%.3f client_p50_ms=%.3f client_p95_ms=%.3f "
                        + "handler_p95_ms=%.3f workspace_p95_ms=%.3f gateway_dispatch_p95_ms=%.3f%n", clients, observations.size(), wallMs,
                admissionPercentile(observations.stream().map(AdmissionObservation::clientMs).toList(), 50),
                admissionPercentile(observations.stream().map(AdmissionObservation::clientMs).toList(), 95),
                admissionPercentile(observations.stream().map(AdmissionObservation::handlerMs).toList(), 95),
                admissionPercentile(observations.stream().map(AdmissionObservation::workspaceMs).toList(), 95),
                admissionPercentile(observations.stream().map(AdmissionObservation::gatewayMs).toList(), 95));
    }

    private static void cancelObservedAdmissionJobs(Fixture f, String owner, Source source,
            java.util.Collection<String> admitted) throws Exception {
        var pending = new java.util.HashSet<>(admitted);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (!pending.isEmpty()) {
            for (String jobId : List.copyOf(pending)) {
                Path reached = f.gate.resolve("reached-" + tag("before-effect", source) + "-"
                        + sha256(jobId.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                if (!Files.exists(reached) || !jobId.equals(Files.readString(reached))) continue;
                JsonNode job = get(f, owner, jobId);
                assertThat(job.path("status").asString()).isEqualTo("RUNNING");
                HttpResponse<String> cancelled = postCanonicalCancellation(f, owner, jobId,
                        "cancel-admission-" + jobId, job.path("version").asLong());
                assertThat(cancelled.statusCode()).as(cancelled.body()).isIn(200, 202);
                pending.remove(jobId);
            }
            if (!pending.isEmpty()) {
                assertThat(System.nanoTime()).as("jobs did not reach held pre-effect boundary: %s", pending.size())
                        .isLessThan(deadline);
                Thread.sleep(50);
            }
        }
    }

    private static double serverTimingMs(String header, String name) {
        for (String entry : header.split(",")) {
            String[] fields = entry.trim().split(";dur=", 2);
            if (fields.length == 2 && fields[0].equals(name)) {
                double value = Double.parseDouble(fields[1]);
                if (Double.isFinite(value) && value >= 0) return value;
            }
        }
        throw new AssertionError("Missing or invalid Server-Timing entry: " + name);
    }

    private static double admissionPercentile(List<Double> values, int percentile) {
        List<Double> sorted = values.stream().sorted().toList();
        return sorted.get(Math.max(0, (int) Math.ceil(percentile * sorted.size() / 100.0) - 1));
    }

    private static Map<String, Double> admissionMetrics(Fixture f, String owner) throws Exception {
        String scrape = metrics(f, owner);
        assertThat(scrape.length()).as("bounded metrics scrape").isLessThan(8 * 1024 * 1024);
        Map<String, Double> result = new HashMap<>();
        for (String line : scrape.split("\n")) {
            boolean sourceAuthorization = line.startsWith("media_source_authorization_duration_seconds_")
                    && line.matches("media_source_authorization_duration_seconds_(count|sum)"
                    + "\\{stage=\"(source_read|source_policy|project_policy|issue|evidence_read)\"}\\s+.*");
            if (!line.startsWith("media_transcode_admission_duration_seconds_count{")
                    && !line.startsWith("media_transcode_admission_duration_seconds_sum{")
                    && !sourceAuthorization
                    && !line.startsWith("media_postgresql_pool_checkout_duration_seconds_count ")
                    && !line.startsWith("media_postgresql_pool_checkout_duration_seconds_sum ")
                    && !line.startsWith("media_postgresql_pool_usage_duration_seconds_count ")
                    && !line.startsWith("media_postgresql_pool_usage_duration_seconds_sum ")
                    && !line.startsWith("media_postgresql_pool_checkout_timeouts_total ")) continue;
            String[] fields = line.trim().split("\\s+");
            assertThat(fields.length).isGreaterThanOrEqualTo(2);
            double value = Double.parseDouble(fields[1]);
            assertThat(Double.isFinite(value) && value >= 0).isTrue();
            assertThat(result.put(fields[0], value)).as("unique metric %s", fields[0]).isNull();
        }
        return result;
    }

    private static double metricDelta(Map<String, Double> before, Map<String, Double> after, String metric) {
        assertThat(before).as("initial metric %s", metric).containsKey(metric);
        assertThat(after).as("final metric %s", metric).containsKey(metric);
        double delta = after.get(metric) - before.get(metric);
        assertThat(delta).as("non-reset metric %s", metric).isGreaterThanOrEqualTo(0);
        return delta;
    }

    private static void assertProfileReplay(Fixture f, HttpClient client, String owner, ProfiledDelivery delivery)
            throws Exception {
        HttpResponse<String> replay = http(f, client, f.tenant, owner, "POST", "/api/v1/jobs", delivery.requestBody());
        assertThat(replay.statusCode()).as("same-request replay for %s", delivery.jobId()).isIn(200, 202);
        JsonNode job = JSON.readTree(replay.body());
        assertThat(job.path("jobId").asString()).isEqualTo(delivery.jobId());
        assertThat(job.path("status").asString()).isEqualTo("COMPLETED");
        assertThat(job.path("result").path("outputVersionRefs").get(0).asString())
                .isEqualTo(delivery.version().canonicalRef());
    }

    private static ProfiledDelivery profileTranscode(Fixture f, HttpClient client, String token, Source source, String requestId,
                                         AtomicInteger readinessRetries) throws Exception {
        String body = jobSubmission(f, source, requestId,
                "{\"container\":\"flac\",\"sampleRateHz\":8000,\"channels\":1}", PROVIDER).toString();
        long started = System.nanoTime();
        long deadline = started + TimeUnit.SECONDS.toNanos(55);
        String jobId = null;
        while (System.nanoTime() < deadline) {
            boolean submitting = jobId == null;
            HttpResponse<String> response = http(f, client, f.tenant, token, submitting ? "POST" : "GET",
                    submitting ? "/api/v1/jobs" : "/api/v1/jobs/" + jobId, submitting ? body : null);
            if (response.statusCode() == 503) {
                readinessRetries.incrementAndGet();
            } else {
                assertThat(response.statusCode()).as("request %s: %s", requestId, response.body()).isIn(200, 202);
                JsonNode job = JSON.readTree(response.body());
                jobId = job.path("jobId").asString();
                switch (job.path("status").asString()) {
                    case "COMPLETED" -> {
                        JsonNode result = job.path("result");
                        assertThat(result.path("outputContentType").asString()).isEqualTo("audio/flac");
                        assertThat(result.path("sourceSha256").asString()).isEqualTo(source.sha256());
                        assertThat(result.path("outputSha256").asString())
                                .isEqualTo(sha256(Files.readAllBytes(opDir(f, jobId).resolve("out.bin"))));
                        assertThat(result.path("outputVersionRefs")).hasSize(1);
                        return new ProfiledDelivery(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), body, jobId,
                                MediaArtifactVersionReference.parse(result.path("outputVersionRefs").get(0).asString()),
                                result.path("outputSha256").asString());
                    }
                    case "FAILED", "CANCELLED", "OUTCOME_UNKNOWN" ->
                            throw new AssertionError("job " + jobId + ": " + job.path("status").asString()
                                    + " " + job.path("failureCode").asString());
                    default -> { }
                }
            }
            Thread.sleep(750);
        }
        throw new AssertionError("request " + requestId + " did not complete within the profile budget");
    }

    private static String profilePercentile(List<Long> sortedLatencies, int percentile) {
        return sortedLatencies.isEmpty() ? "NOT_MEASURED"
                : sortedLatencies.get((percentile * sortedLatencies.size() + 99) / 100 - 1).toString();
    }

    private static long processCpuMillis(Process launcher) {
        return launcher.info().totalCpuDuration().map(Duration::toMillis).orElse(-1L);
    }

    private static String processRssHighWaterKib(Process launcher) {
        Path status = Path.of("/proc", Long.toString(launcher.pid()), "status");
        try (var lines = Files.lines(status)) {
            return lines.filter(line -> line.startsWith("VmHWM:"))
                    .map(line -> line.split("\\s+")[1])
                    .findFirst().orElse("NOT_MEASURED");
        } catch (IOException unavailable) {
            return "NOT_MEASURED";
        }
    }

    @Test
    void killedLauncherJobsAreReconciledAcrossRestartWithoutRerunAndTheExplorerWatchesThem() throws Exception {
        Fixture f = null;
        MediaDevIssuerHeadlessAuthFixture auth = null;
        Path authWorkDirectory = null;
        Process launcher = null;
        Process browser = null;
        List<String> ownerPermissions = List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                "media:job:create", "media:job:read", "media:job:cancel", "media:project:dev:read",
                "media:event:read", "media:event:checkpoint");
        try {
            String authRun = UUID.randomUUID().toString().replace("-", "");
            String tenant = "tenant-job-restart-" + authRun;
            String subject = "owner-job-restart-" + authRun;
            authWorkDirectory = Files.createTempDirectory("media-job-restart-shared-auth-");
            auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, authWorkDirectory, authRun, tenant, subject,
                    java.util.Set.of(Operation.FEED_READ.membershipScope(),
                            Operation.CHECKPOINT_READ.membershipScope(), Operation.CHECKPOINT_ACK.membershipScope(),
                            Operation.PROJECTION_APPLY.membershipScope()));
            f = fixture(true, true, false, tenant, auth.principal());
            auth.configure(f.environment);
            installWorkspaceLifecyclePolicy(f, auth.workspace());

            launcher = start(f, true);
            String owner = auth.token(ownerPermissions, 840);
            auth.assertExactSubmitScope(owner);
            auth.selectWorkspaceContext(f.port, owner);
            String otherTenantToken = auth.tokenForTenant(
                    "tenant-other-" + f.run, auth.subject(), List.of("media:job:read"), 840);
            String otherPrincipalToken = auth.tokenForTenant(
                    f.tenant, "principal-other-" + f.run, List.of("media:job:read"), 840);

            Source a = upload(f, owner, 1), b = upload(f, owner, 2), c = upload(f, owner, 3),
                    d = upload(f, owner, 4), e = upload(f, owner, 5), refused = upload(f, owner, 6);

            // A parameter outside the provider contract is refused before any attempt or spool effect exists.
            HttpResponse<String> refusedResponse = submitRaw(f, owner, refused, "refused-" + f.run,
                    "{\"container\":\"mp3\"}");
            assertThat(refusedResponse.statusCode()).as(refusedResponse.body()).isEqualTo(400);
            assertThat(refusedResponse.body()).contains("INVALID_REQUEST");
            String staleRequest = "stale-source-" + f.run;
            var staleInput = jobSubmission(f, refused, staleRequest, "{}", PROVIDER);
            staleInput.put("expectedArtifactVersion", a.legacyJobVersion());
            HttpResponse<String> staleResponse = http(f, f.tenant, owner, "POST", "/api/v1/jobs", staleInput.toString());
            assertThat(staleResponse.statusCode()).as(staleResponse.body()).isEqualTo(409);
            assertThat(staleResponse.body()).contains("MEDIA_SOURCE_VERSION_STALE");
            assertThat(jobCountByRequest(f, staleRequest)).isZero();

            String unadmittedRequest = "typed-transcode-" + f.run;
            var unadmitted = jobSubmission(f, refused, unadmittedRequest, "{}", PROVIDER);
            unadmitted.put("canonicalTargetOperationRef", "media.operation.capability.media-deliver-transcode");
            unadmitted.put("canonicalTargetOperationVersion", 1);
            HttpResponse<String> unadmittedResponse = http(f, f.tenant, owner, "POST", "/api/v1/jobs", unadmitted.toString());
            assertThat(unadmittedResponse.statusCode()).as(unadmittedResponse.body()).isEqualTo(422);
            assertThat(unadmittedResponse.body()).contains("MEDIA_CAPABILITY_NOT_ADMITTED");
            assertThat(jobCountByRequest(f, unadmittedRequest)).isZero();

            try (Stream<Path> spooled = Files.list(f.spool)) {
                assertThat(spooled.count()).as("a refused transcode has no spool effect").isZero();
            }

            hold(f, "before-effect", a);
            hold(f, "after-ffmpeg", b);
            hold(f, "after-commit", c);
            hold(f, "after-ffmpeg", d);
            hold(f, "after-commit", e);
            JsonNode jobA = submit(f, owner, a, "a-" + f.run, Map.of());
            JsonNode jobB = submit(f, owner, b, "b-" + f.run, Map.of());
            JsonNode jobC = submit(f, owner, c, "c-" + f.run, Map.of());
            JsonNode jobD = submit(f, owner, d, "d-" + f.run, Map.of());
            JsonNode jobE = submit(f, owner, e, "e-" + f.run, Map.of());
            // Pending then running: the 202 projection is ACCEPTED or already RUNNING, never terminal.
            for (JsonNode submitted : List.of(jobA, jobB, jobC, jobD, jobE)) {
                assertThat(submitted.path("status").asString()).isIn("ACCEPTED", "RUNNING");
            }
            assertThat(jobC.path("expectedArtifactVersion").asString()).isEqualTo(c.legacyJobVersion());
            String idA = jobA.path("jobId").asString(), idB = jobB.path("jobId").asString(),
                    idC = jobC.path("jobId").asString(), idD = jobD.path("jobId").asString(),
                    idE = jobE.path("jobId").asString();
            awaitReached(f, "before-effect", a);
            awaitReached(f, "after-ffmpeg", b);
            awaitReached(f, "after-commit", c);
            awaitReached(f, "after-ffmpeg", d);
            awaitReached(f, "after-commit", e);
            for (String id : List.of(idA, idB, idC, idD, idE)) {
                assertThat(get(f, owner, id).path("status").asString()).isEqualTo("RUNNING");
            }

            // Wrong tenant and wrong principal: indistinguishable from a job that does not exist.
            HttpResponse<String> absent = http(f, f.tenant, owner, "GET", "/api/v1/jobs/job-does-not-exist-" + f.run, null);
            assertThat(absent.statusCode()).isEqualTo(404);
            for (String foreign : List.of(otherTenantToken, otherPrincipalToken)) {
                String foreignTenant = foreign.equals(otherTenantToken) ? "tenant-other-" + f.run : f.tenant;
                HttpResponse<String> denied = http(f, foreignTenant, foreign, "GET", "/api/v1/jobs/" + idC, null);
                assertThat(denied.statusCode()).isEqualTo(404);
                assertThat(JSON.readTree(denied.body()).path("error")).isEqualTo(JSON.readTree(absent.body()).path("error"));
                assertThat(denied.body()).doesNotContain(idC).doesNotContain("RUNNING").doesNotContain(c.sha256());
            }

            // Cancel while running, before the output is committed: the provider proves it stopped (CONFIRMED).
            JsonNode cancelD = cancel(f, owner, idD, "cancel-d-" + f.run);
            assertThat(cancelD.path("outcome").asString()).isEqualTo("CONFIRMED");
            assertThat(cancelD.path("job").path("status").asString()).isEqualTo("CANCELLED");
            release(f, "after-ffmpeg", d);
            Thread.sleep(500);
            assertThat(Files.exists(opDir(f, idD).resolve("out.bin"))).isFalse();
            assertThat(Files.exists(opDir(f, idD).resolve("receipt.json"))).isFalse();
            assertThat(get(f, owner, idD).path("status").asString()).isEqualTo("CANCELLED");

            // Cancel racing completion: the output is already committed, so the cancel is only REQUESTED_UNCONFIRMED
            // and the definitive provider success is what finalizes the job (never a blind CANCELLED).
            JsonNode cancelE = cancel(f, owner, idE, "cancel-e-" + f.run);
            assertThat(cancelE.path("outcome").asString()).isEqualTo("REQUESTED_UNCONFIRMED");
            release(f, "after-commit", e);
            JsonNode finalE = awaitStatus(f, owner, idE, "COMPLETED", 30);
            assertDecodedOutput(f, idE, finalE, e);
            // Replaying the same cancel request reads the durable operation: no second dispatch, and the job is COMPLETED.
            JsonNode replayCancelE = cancel(f, owner, idE, "cancel-e-" + f.run);
            assertThat(replayCancelE.path("replayed").asBoolean()).isTrue();
            assertThat(replayCancelE.path("outcome").asString()).isEqualTo("REQUESTED_UNCONFIRMED");
            assertThat(replayCancelE.path("job").path("status").asString()).isEqualTo("COMPLETED");

            // The Explorer page starts watching job C (committed output, process about to die) in real Chromium.
            owner = auth.token(ownerPermissions, 840);
            browser = startBrowser(f, auth.issuer());
            JsonNode ready = readBrowser(browser);
            assertThat(ready.path("ok").asBoolean()).as(ready.toString()).isTrue();
            browserCommand(browser, Map.of("cmd", "connect", "token", owner));
            browserCommand(browser, Map.of("cmd", "watch", "jobId", idC));
            browserCommand(browser, Map.of("cmd", "expectObservation", "text", "RUNNING", "timeoutMs", 20000));

            Path receiptC = opDir(f, idC).resolve("receipt.json");
            byte[] receiptBeforeKill = Files.readAllBytes(receiptC);
            long outMtimeBeforeKill = Files.getLastModifiedTime(opDir(f, idC).resolve("out.bin")).toMillis();
            String outShaBeforeKill = sha256(Files.readAllBytes(opDir(f, idC).resolve("out.bin")));
            long artifactRowsBeforeKill = artifactRows(f);
            long versionBeforeKill = get(f, owner, idC).path("version").asLong();

            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = null;
            browserCommand(browser, Map.of("cmd", "expectObservation", "text", "unreachable", "timeoutMs", 20000));
            JsonNode downState = browserCommand(browser, Map.of("cmd", "expectWatchState", "state", "host-unavailable"));
            assertThat(downState.path("text").asString()).contains("Last observed state: RUNNING");
            clearGate(f);

            launcher = start(f, true);
            owner = auth.token(ownerPermissions, 840);
            browserCommand(browser, Map.of("cmd", "expectObservation", "text", "reachable again", "timeoutMs", 30000));
            // Restart readback is exact and idempotent while the dead owner's lease is still live: the job stays RUNNING.
            for (String id : List.of(idA, idB, idC)) {
                JsonNode after = get(f, owner, id);
                assertThat(after.path("status").asString()).isEqualTo("RUNNING");
            }
            assertThat(get(f, owner, idC).path("version").asLong()).isEqualTo(versionBeforeKill);

            JsonNode finalA = awaitTerminal(f, owner, idA, 150);
            JsonNode finalB = awaitTerminal(f, owner, idB, 150);
            JsonNode finalC = awaitTerminal(f, owner, idC, 150);
            // Killed before the effect started, and killed after FFmpeg wrote but before the commit: provably no effect.
            for (JsonNode noEffect : List.of(finalA, finalB)) {
                assertThat(noEffect.path("status").asString()).isEqualTo("FAILED");
                assertThat(noEffect.path("failureCode").asString()).isEqualTo("RESTART_NO_EFFECT_PROVEN");
                assertThat(noEffect.path("result").path("providerOutcome").asString()).isEqualTo("NO_EFFECT_PROVEN");
            }
            for (String id : List.of(idA, idB)) {
                assertThat(Files.exists(opDir(f, id).resolve("out.bin"))).isFalse();
                assertThat(Files.exists(opDir(f, id).resolve("out.part"))).isFalse();
                assertThat(Files.exists(opDir(f, id).resolve("receipt.json"))).isFalse();
            }
            // Provider success alone cannot authorize package registration after restart. Preserve the
            // receipt and bytes, but keep finality UNKNOWN until current source authority is available.
            assertThat(finalC.path("status").asString()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(finalC.path("expectedArtifactVersion").asString()).isEqualTo(c.legacyJobVersion());
            assertExactSourceVersion(f, owner, c);
            assertThat(finalC.path("failureCode").asString()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(finalC.path("result").path("providerOutcome").asString()).isEqualTo("UNKNOWN");
            assertThat(finalC.path("result").path("reconciliation").asString())
                    .isEqualTo("provider outcome unknown after runtime restart");
            assertThat(finalC.path("result").has("outputSha256")).isFalse();
            assertThat(finalC.path("result").has("outputVersionRefs")).isFalse();
            assertThat(sha256(Files.readAllBytes(opDir(f, idC).resolve("out.bin")))).isEqualTo(outShaBeforeKill);
            assertThat(Files.exists(opDir(f, idC).resolve("out.bin"))).isTrue();
            assertThat(Files.readAllBytes(receiptC)).isEqualTo(receiptBeforeKill);
            assertThat(Files.getLastModifiedTime(opDir(f, idC).resolve("out.bin")).toMillis()).isEqualTo(outMtimeBeforeKill);
            assertThat(artifactRows(f)).as("unresolved recovered output was not package-registered")
                    .isEqualTo(artifactRowsBeforeKill);
            assertThat(jobEventCount(f, idC, "media.job.completed"))
                    .as("UNKNOWN recovery emitted no completed intent").isZero();
            try (Stream<Path> reached = Files.list(f.gate)) {
                assertThat(reached.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("reached-")).toList())
                        .as("no job was dispatched again after the restart").isEmpty();
            }
            assertThat(attemptStates(f, idA)).containsExactly("NO_EFFECT_PROVEN");
            assertThat(attemptStates(f, idB)).containsExactly("NO_EFFECT_PROVEN");
            assertThat(attemptStates(f, idC)).containsExactly("OUTCOME_UNKNOWN");
            assertThat(attemptStates(f, idE)).containsExactly("SUCCEEDED");
            assertThat(get(f, owner, idD).path("status").asString()).isEqualTo("CANCELLED");

            // Cancelling an already-terminal reconciled job is a typed no-op, never a state change.
            JsonNode cancelTerminal = cancel(f, owner, idA, "cancel-a-" + f.run);
            assertThat(cancelTerminal.path("outcome").asString()).isEqualTo("ALREADY_TERMINAL");
            assertThat(cancelTerminal.path("job").path("status").asString()).isEqualTo("FAILED");

            // Same requestId replays the same job; it never starts a second attempt.
            JsonNode replay = submit(f, owner, c, "c-" + f.run, Map.of());
            assertThat(replay.path("jobId").asString()).isEqualTo(idC);
            assertThat(replay.path("status").asString()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(attemptStates(f, idC)).containsExactly("OUTCOME_UNKNOWN");

            // The browser followed the outage and can continue reading the unresolved job without dispatch.
            browserCommand(browser, Map.of("cmd", "expectObservation", "text", "OUTCOME_UNKNOWN", "timeoutMs", 30000));
            browserCommand(browser, Map.of("cmd", "expectWatchState", "state", "unknown"));
            browserCommand(browser, Map.of("cmd", "rewatch"));
            JsonNode snapshot = browserCommand(browser, Map.of("cmd", "snapshot"));
            List<String> observed = new ArrayList<>();
            snapshot.path("observed").forEach(node -> observed.add(node.asString()));
            assertThat(observed.get(0)).startsWith("RUNNING");
            int down = indexContaining(observed, "unreachable"), up = indexContaining(observed, "reachable again"),
                    done = indexContaining(observed, "OUTCOME_UNKNOWN");
            assertThat(down).isGreaterThan(0);
            assertThat(up).isGreaterThan(down);
            assertThat(done).isGreaterThan(up);
            assertThat(snapshot.path("detail").asString()).contains("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(snapshot.path("detail").asString()).doesNotContain(outShaBeforeKill);
            assertThat(snapshot.path("status").asString()).contains("OUTCOME_UNKNOWN");
            assertThat(snapshot.path("storage").asInt()).isZero();
            assertThat(snapshot.path("overflow").asBoolean()).isFalse();
            assertThat(snapshot.path("mutations").asInt()).isZero();
            assertThat(snapshot.path("errors").size()).isZero();

            browserCommand(browser, Map.of("cmd", "expectInconsistentReadbackRejected", "jobId", idC));

            browserCommand(browser, Map.of("cmd", "watch", "jobId", idE));
            browserCommand(browser, Map.of("cmd", "expectWatchState", "state", "final"));
            browserCommand(browser, Map.of("cmd", "expectInconsistentReadbackRejected",
                    "jobId", idE, "regressFinality", true));

            // A different tenant sees nothing: the page reports an unknown status and shows no job detail.
            browserCommand(browser, Map.of("cmd", "disconnect"));
            browserCommand(browser, Map.of("cmd", "connect", "token", auth.tokenForTenant(
                    "tenant-other-" + f.run, auth.subject(),
                    List.of("media:project:dev:read", "media:job:read"), 840)));
            browserCommand(browser, Map.of("cmd", "watch", "jobId", idC));
            browserCommand(browser, Map.of("cmd", "expectWatchState", "state", "unknown"));
            JsonNode foreignView = browserCommand(browser, Map.of("cmd", "snapshot"));
            assertThat(foreignView.path("detail").asString()).isEmpty();
            assertThat(foreignView.path("observed").size()).isZero();
            browserCommand(browser, Map.of("cmd", "close"));
            assertThat(browser.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(browser.exitValue()).isZero();
            browser = null;

            // A clean restart reads every job back byte-identically.
            owner = auth.token(ownerPermissions, 840);
            Map<String, JsonNode> before = new LinkedHashMap<>();
            for (String id : List.of(idA, idB, idC, idD, idE)) before.put(id, get(f, owner, id));
            stop(launcher);
            launcher = start(f, true);
            owner = auth.token(ownerPermissions, 840);
            for (var entry : before.entrySet()) {
                assertThat(get(f, owner, entry.getKey())).isEqualTo(entry.getValue());
            }
            assertThat(attemptStates(f, idC)).containsExactly("OUTCOME_UNKNOWN");
            String peer = auth.tokenForTenant(
                    f.tenant, auth.subject() + "-peer", List.of("media:job:read"), 840);
            for (String hiddenId : List.of(idC, idE)) {
                HttpResponse<String> hidden = http(f, f.tenant, peer, "GET", "/api/v1/jobs/" + hiddenId, null);
                assertThat(hidden.statusCode()).isEqualTo(404);
                assertThat(hidden.body()).doesNotContain(hiddenId, outShaBeforeKill, "outputVersionRefs");
            }
            assertThat(jobEventCount(f, idC, "media.job.completed")).isZero();
            consumeAcceptedLifecycleEventAfterRestart(f, idC, owner);
        } finally {
            if (browser != null) {
                try { browser.getOutputStream().close(); } catch (IOException ignored) { }
                if (!browser.waitFor(30, TimeUnit.SECONDS)) {
                    browser.destroy();
                    if (!browser.waitFor(10, TimeUnit.SECONDS)) {
                        browser.destroyForcibly();
                        browser.waitFor(10, TimeUnit.SECONDS);
                    }
                }
            }
            if (launcher != null) {
                launcher.destroyForcibly();
                launcher.waitFor(10, TimeUnit.SECONDS);
            }
            try {
                if (auth != null) auth.close();
            } finally {
                if (f != null) cleanup(f);
                if (authWorkDirectory != null) {
                    try (Stream<Path> paths = Files.walk(authWorkDirectory)) {
                        paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                    } catch (IOException ignored) { }
                }
            }
        }
    }

    @Test
    void canonicalAttemptCancellationSurvivesRestartAndReachesNativeFeedAndReadback() throws Exception {
        Fixture f = null;
        HttpServer idp = null;
        MediaSharedAuthGatewayFixture authGateway = null;
        String sharedSchema = null;
        Process launcher = null;
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-cancel-" + run;
        String subject = "owner-cancel-" + run;
        RSAKey signingKey = new RSAKeyGenerator(2048).keyID("cancel-" + run).generate();
        try {
            idp = oidcJwksServer(signingKey);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            String principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);
            f = canonicalTranscodeFixture(tenant, principal);
            f.environment.put("MEDIA_OIDC_ISSUER", issuer);
            f.environment.put("MEDIA_OIDC_AUDIENCE", "ghatana-media");
            f.environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            f.environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            f.environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            f.environment.put("MEDIA_DEV_IDENTITY_ENABLED", "false");
            f.environment.put("MEDIA_OIDC_REQUIRED", "true");

            String workspace = MediaDevProjectTimelineRuntime.developmentWorkspaceId(tenant, principal);
            sharedSchema = "auth_j20_" + run;
            createSchema(sharedSchema);
            String sharedJdbcUrl = schemaJdbcUrl(sharedSchema);
            MediaSharedAuthGatewayFixture.migrate(
                    sharedJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
            Instant membershipNow = Instant.now();
            MediaSharedAuthGatewayFixture.insertMembershipRevision(
                    sharedJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(), tenant, principal,
                    workspace, UUID.randomUUID().toString(), 1, "ACTIVE", membershipNow.minusSeconds(1),
                    membershipNow.plusSeconds(3_600), null, java.util.Set.of(
                            "media.operation-slice.list-projects.v1",
                            "media.operation-slice.begin-upload.v1",
                            "media.operation-slice.append-upload-chunk.v1",
                            "media.operation-slice.complete-upload.v1",
                            "media.operation-slice.submit-job.v1",
                            "media.operation.job.submit.v1",
                            Operation.FEED_READ.membershipScope(),
                            Operation.CHECKPOINT_READ.membershipScope(),
                            Operation.CHECKPOINT_ACK.membershipScope(),
                            Operation.PROJECTION_APPLY.membershipScope(),
                            Operation.TERMINAL_JOB_READBACK.membershipScope()));
            authGateway = MediaSharedAuthGatewayFixture.start(
                    f.spool.resolve("shared-auth"), sharedJdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword(),
                    freePort(), issuer, jwksUri, "ghatana-media", "workspace-membership");
            f.environment.put("AUTH_GATEWAY_URL", authGateway.baseUrl());
            f.environment.put("JAVA_TOOL_OPTIONS", authGateway.javaToolOptions());
            f.environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspace);
            installWorkspaceLifecyclePolicy(f, workspace);

            launcher = start(f, true);
            String owner = issueOidcToken(signingKey, issuer, tenant, subject,
                    List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                            "media:job:create", "media:job:read", "media:job:cancel", "media:job:reconcile"));
            HttpResponse<String> selectedWorkspace = http(f, tenant, owner, "PUT", "/api/v1/workspace-context",
                    JSON.writeValueAsString(Map.of("workspaceId", workspace)));
            assertThat(selectedWorkspace.statusCode()).as(selectedWorkspace.body()).isEqualTo(204);
            Source source = upload(f, owner, 17);
            String submitRequestId = "native-cancel-submit-" + f.run;
            String cancellationRequestId = "native-cancel-request-" + f.run;
            hold(f, "after-ffmpeg", source);
            JsonNode submitted = submit(f, owner, source, submitRequestId, Map.of());
            String jobId = submitted.path("jobId").asString();
            installWorkspaceLifecyclePolicy(f, workspace, jobId);
            assertThat(submitted.path("status").asString()).isIn("ACCEPTED", "RUNNING");
            awaitReached(f, "after-ffmpeg", source);
            JsonNode running = get(f, owner, jobId);
            assertThat(running.path("status").asString()).isEqualTo("RUNNING");

            // Hold the canonical attempt row while the cancellation response is returned. The
            // worker can persist the request intent, but its in-process cancellation observation
            // cannot replace the restart reconciler's authoritative provider receipt check.
            try (Connection attemptLock = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                attemptLock.setAutoCommit(false);
                try (PreparedStatement lock = attemptLock.prepareStatement(
                        "SELECT attempt_number FROM media_processing_attempts "
                                + "WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
                    lock.setString(1, f.tenant);
                    lock.setString(2, jobId);
                    try (var rows = lock.executeQuery()) {
                        assertThat(rows.next()).as("canonical provider attempt exists before cancellation").isTrue();
                        assertThat(rows.getInt("attempt_number")).isEqualTo(1);
                        assertThat(rows.next()).isFalse();
                    }
                }

                HttpResponse<String> cancellationResponse = postCanonicalCancellation(
                        f, owner, jobId, cancellationRequestId, running.path("version").asLong());
                assertThat(cancellationResponse.statusCode()).as(cancellationResponse.body()).isEqualTo(202);
                JsonNode cancellation = JSON.readTree(cancellationResponse.body());
                assertThat(cancellation.path("state").asString()).isEqualTo("CANCEL_REQUESTED");
                assertThat(cancellation.path("replayed").asBoolean()).isFalse();
                assertThat(cancellation.path("cancellationRequestId").asString()).isEqualTo(cancellationRequestId);
                assertThat(cancellation.path("currentJobState").asString()).isEqualTo("RUNNING");

                awaitAttemptFinalizationLock(f);
                launcher.destroyForcibly();
                assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
                launcher = null;
                attemptLock.rollback();
            }

            clearGate(f);
            launcher = start(f, true);
            owner = issueOidcToken(signingKey, issuer, tenant, subject,
                    List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                            "media:job:create", "media:job:read", "media:job:cancel", "media:job:reconcile"));
            JsonNode cancelled = awaitStatus(f, owner, jobId, "CANCELLED", 150);
            assertThat(cancelled.path("failureCode").asString()).isEqualTo("CANCELLED");
            assertThat(cancelled.path("result").path("cancellationRequest").path("requestId").asString())
                    .isEqualTo(cancellationRequestId);
            assertThat(cancelled.path("result").path("cancellationRequest").path("providerOutcome").asString())
                    .isEqualTo("NO_EFFECT_PROVEN");
            assertThat(attemptStates(f, jobId)).containsExactly("NO_EFFECT_PROVEN");
            assertThat(Files.exists(opDir(f, jobId).resolve("out.bin"))).isFalse();
            assertThat(Files.exists(opDir(f, jobId).resolve("receipt.json"))).isFalse();

            String lifecycleOwner = issueOidcToken(signingKey, issuer, tenant, subject,
                    List.of("media:artifact:read", "media:job:read", "media:event:read", "media:event:checkpoint"));
            ConsumedTerminalLifecycle consumed = consumeCancellationLifecycleEventsAfterRestart(
                    f, jobId, cancellationRequestId, lifecycleOwner);

            // Checkpoint and effect receipts survive another launcher/store reconstruction; the
            // acknowledged native events are not replayed as new records.
            stop(launcher);
            launcher = null;
            launcher = start(f, true);
            lifecycleOwner = issueOidcToken(signingKey, issuer, tenant, subject,
                    List.of("media:artifact:read", "media:job:read", "media:event:read", "media:event:checkpoint"));
            HttpResponse<String> checkpointResponse = http(f, f.tenant, lifecycleOwner, "GET",
                    "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(checkpointResponse.statusCode()).as(checkpointResponse.body()).isEqualTo(200);
            JsonNode checkpoint = JSON.readTree(checkpointResponse.body());
            assertThat(checkpoint.path("version").asLong()).isEqualTo(consumed.checkpointVersion());
            assertThat(checkpoint.path("nativePosition").asLong()).isEqualTo(consumed.nativePosition());
            HttpResponse<String> emptyPage = http(f, f.tenant, lifecycleOwner, "GET",
                    "/api/v1/lifecycle-events?limit=1", null);
            assertThat(emptyPage.statusCode()).as(emptyPage.body()).isEqualTo(200);
            assertThat(JSON.readTree(emptyPage.body()).path("records").isEmpty()).isTrue();
        } finally {
            if (launcher != null) launcher.destroyForcibly();
            if (authGateway != null) authGateway.close();
            if (idp != null) idp.stop(0);
            if (f != null) cleanup(f);
            if (sharedSchema != null) dropSchema(sharedSchema);
        }
    }

    @Test
    void failedAttemptAfterRestartReachesNativeFeedAndTerminalReadback() throws Exception {
        Fixture f = fixture(true, true);
        Process launcher = null;
        try {
            launcher = start(f, true);
            String owner = token(f.tenant, f.principal);
            Source source = upload(f, owner, 19);
            String requestId = "failed-event-restart-" + f.run;
            hold(f, "before-effect", source);
            String jobId = submitWithProvider(f, owner, source, requestId, PROVIDER)
                    .path("jobId").asString();
            awaitReached(f, "before-effect", source);

            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            launcher = null;
            clearGate(f);

            launcher = start(f, true);
            owner = token(f.tenant, f.principal);
            JsonNode failed = awaitStatus(f, owner, jobId, "FAILED", 150);
            assertThat(failed.path("failureCode").asString()).isEqualTo("RESTART_NO_EFFECT_PROVEN");
            assertThat(failed.path("result").path("providerOutcome").asString()).isEqualTo("NO_EFFECT_PROVEN");
            assertThat(attemptStates(f, jobId)).containsExactly("NO_EFFECT_PROVEN");

            consumeFailedLifecycleEventAfterRestart(f, jobId, requestId, failed);
        } finally {
            if (launcher != null) launcher.destroyForcibly();
            cleanup(f);
        }
    }

    @Test
    void streamOpenCloseEventsReachAuthorizedFeedAfterLauncherRestart() throws Exception {
        Fixture f = fixture(false, true);
        Process launcher = null;
        try {
            launcher = start(f, false);
            String streamOwner = streamToken(f.tenant, f.principal);
            String correlationId = "stream-feed-restart-" + f.run;
            String openBody = JSON.writeValueAsString(Map.of(
                    "tenantId", f.tenant,
                    "principalId", f.principal,
                    "correlationId", correlationId,
                    "streamKind", "AUDIO",
                    "providerHint", "local-stream-diagnostic",
                    "maximumBufferedBytes", 128,
                    "leaseDuration", "PT30S",
                    "metadata", Map.of()));
            HttpResponse<String> openedResponse = http(f, f.tenant, streamOwner,
                    "POST", "/api/v1/streams", openBody);
            assertThat(openedResponse.statusCode()).as(openedResponse.body()).isEqualTo(201);
            JsonNode registration = JSON.readTree(openedResponse.body());
            String sessionId = registration.path("session").path("sessionId").asString();
            String connectionToken = registration.path("connectionToken").asString();
            assertThat(sessionId).isNotBlank();
            assertThat(connectionToken).isNotBlank();
            assertThat(registration.path("session").path("state").asString()).isEqualTo("OPEN");

            HttpClient streamClient = HttpClient.newHttpClient();
            HttpRequest connectRequest = HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + f.port + "/api/v1/streams/" + sessionId + "/connect"))
                    .header("X-Tenant-Id", f.tenant)
                    .header("Authorization", "Bearer " + streamOwner)
                    .header("X-Stream-Token", connectionToken)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> connectedResponse = streamClient.send(connectRequest,
                    HttpResponse.BodyHandlers.ofString());
            assertThat(connectedResponse.statusCode()).as(connectedResponse.body()).isEqualTo(200);
            assertThat(JSON.readTree(connectedResponse.body()).path("state").asString()).isEqualTo("CONNECTED");

            HttpRequest closeRequest = HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + f.port + "/api/v1/streams/" + sessionId + "/close"))
                    .header("X-Tenant-Id", f.tenant)
                    .header("Authorization", "Bearer " + streamOwner)
                    .header("X-Stream-Token", connectionToken)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> closedResponse = streamClient.send(
                    closeRequest, HttpResponse.BodyHandlers.ofString());
            assertThat(closedResponse.statusCode()).as(closedResponse.body()).isEqualTo(200);
            JsonNode closedSession = JSON.readTree(closedResponse.body());
            assertThat(closedSession.path("state").asString()).isEqualTo("CLOSED");
            assertThat(closedSession.path("version").asLong()).isEqualTo(4);
            assertThat(closedSession.path("lastSequence").asLong()).isEqualTo(-1);

            stop(launcher);
            launcher = null;
            launcher = start(f, false);
            HttpResponse<String> closeReplay = streamClient.send(closeRequest, HttpResponse.BodyHandlers.ofString());
            assertThat(closeReplay.statusCode()).as(closeReplay.body()).isEqualTo(200);
            assertThat(JSON.readTree(closeReplay.body())).isEqualTo(closedSession);
            String lifecycleOwner = lifecycleToken(f.tenant, f.principal);
            HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                    f.environment.get("MEDIA_JOB_RESTART_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
            String openEventId = "media:media.stream.opened:" + sessionId + ":1";
            String closeEventId = "media:media.stream.closed:" + sessionId + ":4";
            String aggregateRef = redactor.redact("aggregate", sessionId);

            HttpResponse<String> checkpointBeforeResponse = http(f, f.tenant, lifecycleOwner,
                    "GET", "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(checkpointBeforeResponse.statusCode()).as(checkpointBeforeResponse.body()).isEqualTo(200);
            JsonNode checkpointBefore = JSON.readTree(checkpointBeforeResponse.body());
            assertThat(checkpointBefore.path("version").asLong()).isZero();
            assertThat(checkpointBefore.path("nativePosition").asLong()).isZero();

            HttpResponse<String> feedResponse = http(f, f.tenant, lifecycleOwner,
                    "GET", "/api/v1/lifecycle-events?limit=10", null);
            assertThat(feedResponse.statusCode()).as(feedResponse.body()).isEqualTo(200);
            JsonNode page = JSON.readTree(feedResponse.body());
            assertThat(page.path("deliveryReceipt").asString()).isNotBlank();
            assertThat(page.path("checkpointVersion").asLong()).isZero();
            assertThat(page.path("records")).hasSize(2);

            JsonNode openedRecord = page.path("records").get(0);
            JsonNode closedRecord = page.path("records").get(1);
            assertThat(openedRecord.path("recordVersion").asInt()).isEqualTo(1);
            assertThat(closedRecord.path("recordVersion").asInt()).isEqualTo(1);
            MediaPublicLifecycleEvent openedEvent = MediaPublicLifecycleEvent.fromPayload(
                    JSON.convertValue(openedRecord.path("event"), Map.class));
            MediaPublicLifecycleEvent closedEvent = MediaPublicLifecycleEvent.fromPayload(
                    JSON.convertValue(closedRecord.path("event"), Map.class));
            String tenantRef = redactor.redact("tenant", f.tenant);
            String principalRef = redactor.redact("principal", f.principal);
            String correlationRef = redactor.redact("correlation", correlationId);

            assertThat(openedEvent.schemaVersion()).isEqualTo(MediaPublicLifecycleEvent.SCHEMA_VERSION);
            assertThat(openedEvent.eventType().wireName()).isEqualTo("media.stream.opened");
            assertThat(openedEvent.aggregateType()).isEqualTo("stream");
            assertThat(openedEvent.aggregateVersion()).isEqualTo(1);
            assertThat(openedEvent.classification()).isEqualTo("INTERNAL");
            assertThat(openedEvent.appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
            assertThat(openedEvent.terminalReadbackRequired()).isFalse();
            assertThat(openedEvent.eventRef()).isEqualTo(redactor.redact("event", openEventId));
            assertThat(openedEvent.tenantRef()).isEqualTo(tenantRef);
            assertThat(openedEvent.principalRef()).isEqualTo(principalRef);
            assertThat(openedEvent.correlationRef()).isEqualTo(correlationRef);
            assertThat(openedEvent.causationRef()).isEmpty();
            assertThat(openedEvent.aggregateRef()).isEqualTo(aggregateRef);
            assertThat(JSON.convertValue(openedRecord.path("data"), Map.class))
                    .containsExactlyInAnyOrderEntriesOf(Map.of(
                            "streamSessionId", aggregateRef,
                            "streamKind", "AUDIO",
                            "streamState", "OPEN"));

            assertThat(closedEvent.schemaVersion()).isEqualTo(MediaPublicLifecycleEvent.SCHEMA_VERSION);
            assertThat(closedEvent.eventType().wireName()).isEqualTo("media.stream.closed");
            assertThat(closedEvent.aggregateType()).isEqualTo("stream");
            assertThat(closedEvent.aggregateVersion()).isEqualTo(4);
            assertThat(closedEvent.classification()).isEqualTo("INTERNAL");
            assertThat(closedEvent.appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
            assertThat(closedEvent.terminalReadbackRequired()).isFalse();
            assertThat(closedEvent.eventRef()).isEqualTo(redactor.redact("event", closeEventId));
            assertThat(closedEvent.tenantRef()).isEqualTo(tenantRef);
            assertThat(closedEvent.principalRef()).isEqualTo(principalRef);
            assertThat(closedEvent.correlationRef()).isEqualTo(correlationRef);
            assertThat(closedEvent.causationRef()).isEqualTo(redactor.redact("causation", openEventId));
            assertThat(closedEvent.aggregateRef()).isEqualTo(aggregateRef);
            assertThat(closedRecord.path("data").path("lastAcceptedSequence").isIntegralNumber()).isTrue();
            assertThat(closedRecord.path("data").path("lastAcceptedSequence").asLong()).isEqualTo(-1);
            assertThat(JSON.convertValue(closedRecord.path("data"), Map.class))
                    .containsExactlyInAnyOrderEntriesOf(Map.of(
                            "streamSessionId", aggregateRef,
                            "lastAcceptedSequence", -1,
                            "streamState", "CLOSED"));

            assertThat(List.of(openedEvent.eventRef(), closedEvent.eventRef())).doesNotHaveDuplicates();
            for (String rawIdentifier : List.of(
                    f.tenant, f.principal, sessionId, correlationId, openEventId, closeEventId, connectionToken)) {
                assertThat(page.toString()).doesNotContain(rawIdentifier);
            }

            HttpResponse<String> checkpointAfterResponse = http(f, f.tenant, lifecycleOwner,
                    "GET", "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(checkpointAfterResponse.statusCode()).as(checkpointAfterResponse.body()).isEqualTo(200);
            JsonNode checkpointAfter = JSON.readTree(checkpointAfterResponse.body());
            assertThat(checkpointAfter.path("version").asLong()).isZero();
            assertThat(checkpointAfter.path("nativePosition").asLong()).isZero();

            // Make the close transaction fail after the provider returns. A fresh process must
            // observe the durable dispatch claim without retrying close or inventing a CLOSED event.
            HttpResponse<String> uncertainOpen = http(f, f.tenant, streamOwner, "POST", "/api/v1/streams",
                    openBody.replace(correlationId, correlationId + "-uncertain"));
            assertThat(uncertainOpen.statusCode()).as(uncertainOpen.body()).isEqualTo(201);
            JsonNode uncertain = JSON.readTree(uncertainOpen.body());
            String uncertainId = uncertain.path("session").path("sessionId").asString();
            assertThat(uncertainId).matches("[A-Za-z0-9-]+");
            HttpRequest uncertainClose = HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + f.port + "/api/v1/streams/" + uncertainId + "/close"))
                    .header("X-Tenant-Id", f.tenant)
                    .header("Authorization", "Bearer " + streamOwner)
                    .header("X-Stream-Token", uncertain.path("connectionToken").asString())
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            try (var connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE media_stream_sessions ADD CONSTRAINT fixture_uncertain_close "
                        + "CHECK (session_id <> '" + uncertainId + "' OR state <> 'CLOSED') NOT VALID");
                try {
                    HttpResponse<String> uncertainResponse = streamClient.send(
                            uncertainClose, HttpResponse.BodyHandlers.ofString());
                    assertThat(uncertainResponse.statusCode()).as(uncertainResponse.body()).isEqualTo(503);
                    assertThat(JSON.readTree(uncertainResponse.body()).path("error").path("code").asString())
                            .isEqualTo("UNKNOWN_OUTCOME");
                    launcher.destroyForcibly();
                    assertThat(launcher.waitFor(10, TimeUnit.SECONDS)).isTrue();
                } finally {
                    statement.execute("ALTER TABLE media_stream_sessions DROP CONSTRAINT fixture_uncertain_close");
                }
            }
            launcher = start(f, false);
            HttpResponse<String> uncertainReplay = streamClient.send(
                    uncertainClose, HttpResponse.BodyHandlers.ofString());
            assertThat(uncertainReplay.statusCode()).as(uncertainReplay.body()).isEqualTo(503);
            assertThat(JSON.readTree(uncertainReplay.body()).path("error").path("code").asString())
                    .isEqualTo("UNKNOWN_OUTCOME");
            HttpResponse<String> finalFeed = http(f, f.tenant, lifecycleOwner,
                    "GET", "/api/v1/lifecycle-events?limit=10", null);
            assertThat(finalFeed.statusCode()).as(finalFeed.body()).isEqualTo(200);
            JsonNode finalRecords = JSON.readTree(finalFeed.body()).path("records");
            assertThat(finalRecords).hasSize(3);
            assertThat(finalRecords.get(2).path("event").path("eventType").asString())
                    .isEqualTo("media.stream.opened");
            assertThat(finalRecords.get(2).path("event").path("aggregateRef").asString())
                    .isEqualTo(redactor.redact("aggregate", uncertainId));
        } finally {
            if (launcher != null) launcher.destroyForcibly();
            cleanup(f);
        }
    }

    @Test
    void eventPlaneLostAppendAckLeavesNativeFeedAvailableAndReconcilesWithoutDuplicate() throws Exception {
        Fixture f = fixture(false, true);
        Process launcher = null;
        try (EventPlaneLostAckFixture bridge = new EventPlaneLostAckFixture()) {
            f.environment.put("MEDIA_EVENT_PLANE_ENABLED", "true");
            f.environment.put("MEDIA_EVENT_PLANE_URL", bridge.baseUrl());
            f.environment.put("MEDIA_EVENT_PLANE_TOKEN_REFERENCE", "secret:env:MEDIA_EVENT_PLANE_TOKEN");
            f.environment.put("MEDIA_EVENT_PLANE_TOKEN", "media-event-plane-test-token");
            f.environment.put("MEDIA_EVENT_PLANE_READ_TOKEN_REFERENCE", "secret:env:MEDIA_EVENT_PLANE_READ_TOKEN");
            f.environment.put("MEDIA_EVENT_PLANE_READ_TOKEN", "media-event-plane-test-read-token");
            f.environment.put("MEDIA_EVENT_PLANE_TIMEOUT_MS", "60000");

            launcher = start(f, false);
            String owner = token(f.tenant, f.principal);
            assertThat(metrics(f, owner)).contains("media_lifecycle_event_plane_bridge_status"
                    + "{contract_version=\"v1\",service=\"launcher\",status=\"ready\"} 1.0");
            Source source = upload(f, owner, 41);
            String requestId = "bridge-outage-" + f.run;
            String jobId = submitWithProvider(f, owner, source, requestId, "local-diagnostic")
                    .path("jobId").asString();
            assertThat(jobId).isNotBlank();

            EventPlaneOutboxSnapshot pending = awaitEventPlaneAppendInFlight(f, jobId, bridge);
            assertThat(pending.publishedAt()).isNull();
            assertThat(pending.eventPlaneOffset()).isNull();
            assertThat(pending.claimed()).as("the optional bridge append is still in flight").isTrue();
            assertThat(bridge.postCalls(pending.eventId())).isEqualTo(1);
            assertThat(bridge.lookupCalls(pending.eventId())).isZero();

            // The native Media feed, local projection receipt, checkpoint ACK, and canonical job
            // readback remain available while the optional Event Plane append acknowledgement is delayed.
            JsonNode localBeforeRecovery = get(f, owner, jobId);
            assertThat(localBeforeRecovery.path("jobId").asString()).isEqualTo(jobId);
            consumeAcceptedLifecycleEventAfterRestart(f, jobId);
            HttpResponse<String> checkpointResponse = http(f, f.tenant,
                    lifecycleToken(f.tenant, f.principal), "GET", "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(checkpointResponse.statusCode()).as(checkpointResponse.body()).isEqualTo(200);
            JsonNode checkpoint = JSON.readTree(checkpointResponse.body());
            assertThat(checkpoint.path("version").asLong()).isPositive();
            JsonNode localAfterAck = get(f, owner, jobId);
            assertThat(localAfterAck.path("jobId").asString()).isEqualTo(jobId);
            assertThat(outboxSnapshot(f, jobId).publishedAt()).isNull();

            bridge.releaseLostAcknowledgement();
            EventPlaneOutboxSnapshot unknown = awaitEventPlaneOutboxUnknown(f, jobId, bridge);
            assertThat(unknown.publishedAt()).isNull();
            assertThat(unknown.deadLetterReason()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(bridge.postCalls(pending.eventId())).as("ambiguous append is never blindly replayed")
                    .isEqualTo(1);
            assertThat(bridge.lookupCalls(pending.eventId())).as("initial exact readback is indeterminate")
                    .isEqualTo(1);

            EventPlaneOutboxSnapshot reconciled = awaitEventPlaneOutboxPublished(f, jobId, bridge);
            assertThat(reconciled.publishedAt()).isPositive();
            assertThat(reconciled.deadLetteredAt()).isNull();
            assertThat(reconciled.deadLetterReason()).isNull();
            assertThat(reconciled.eventPlaneOffset()).isEqualTo(bridge.offset(pending.eventId()));
            assertThat(bridge.postCalls()).as("lost append acknowledgement is reconciled by exact readback")
                    .isEqualTo(1);
            assertThat(bridge.postCalls(pending.eventId())).as("no duplicate append for the accepted event")
                    .isEqualTo(1);
            assertThat(bridge.lookupCalls(pending.eventId())).as("failed then recovered by read-only lookup")
                    .isEqualTo(2);

            String recoveredMetrics = metrics(f, owner);
            assertThat(recoveredMetrics).contains("media_lifecycle_event_plane_bridge_status"
                    + "{contract_version=\"v1\",service=\"launcher\",status=\"ready\"} 1.0");
            assertThat(recoveredMetrics).contains("media_workflow_outbox_unknown{contract_version=\"v1\",service=\"launcher\"} 0.0");
        } finally {
            if (launcher != null) launcher.destroyForcibly();
            cleanup(f);
        }
    }

    @Test
    void artifactCompletionEventsReachAuthorizedFeedAfterLauncherRestart() throws Exception {
        Fixture f = fixture(false, true);
        Process launcher = null;
        try {
            launcher = start(f, false);
            String owner = token(f.tenant, f.principal);
            Source source = upload(f, owner, 8);

            String uploadId;
            String uploadEventId;
            String artifactEventId;
            String correlationId;
            String artifactVersionId;
            try (Connection connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT event_id,payload_json FROM media_processing_lifecycle_outbox "
                                + "WHERE tenant_id=? AND event_type='media.artifact.completed' AND aggregate_id=?")) {
                    query.setString(1, f.tenant);
                    query.setString(2, source.artifactId());
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).as("first artifact completion is persisted").isTrue();
                        artifactEventId = rows.getString("event_id");
                        JsonNode artifactEvent = JSON.readTree(rows.getString("payload_json"));
                        assertThat(artifactEvent.path("eventType").asString()).isEqualTo("media.artifact.completed");
                        uploadEventId = artifactEvent.path("causationId").asString();
                        correlationId = artifactEvent.path("correlationId").asString();
                        assertThat(artifactEvent.path("aggregateId").asString()).isEqualTo(source.artifactId());
                        assertThat(rows.next()).as("one event records the first artifact registration").isFalse();
                    }
                }
                assertThat(uploadEventId).isNotBlank();
                assertThat(correlationId).isNotBlank();
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT payload_json FROM media_processing_lifecycle_outbox WHERE tenant_id=? AND event_id=?")) {
                    query.setString(1, f.tenant);
                    query.setString(2, uploadEventId);
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).as("artifact causation identifies the upload-start event").isTrue();
                        JsonNode uploadEvent = JSON.readTree(rows.getString("payload_json"));
                        assertThat(uploadEvent.path("eventType").asString()).isEqualTo("media.upload.started");
                        uploadId = uploadEvent.path("aggregateId").asString();
                        assertThat(uploadEvent.path("correlationId").asString()).isEqualTo(correlationId);
                        assertThat(rows.next()).isFalse();
                    }
                }
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT version_id FROM media_artifacts WHERE tenant_id=? AND artifact_id=?")) {
                    query.setString(1, f.tenant);
                    query.setString(2, source.artifactId());
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).as("opaque owner-issued artifact version is persisted").isTrue();
                        artifactVersionId = rows.getString("version_id");
                        assertThat(rows.next()).isFalse();
                    }
                }
            }
            assertThat(uploadId).isNotBlank();
            assertThat(artifactVersionId).isNotBlank().isNotEqualTo(source.sha256());
            assertThat(uploadEventId).isEqualTo("media:media.upload.started:" + uploadId + ":1");
            assertThat(artifactEventId).isEqualTo(
                    "media:media.artifact.completed:" + source.artifactId() + ":1");

            stop(launcher);
            launcher = null;
            launcher = start(f, false);
            String lifecycleOwner = lifecycleToken(f.tenant, f.principal);
            HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                    f.environment.get("MEDIA_JOB_RESTART_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
            HttpResponse<String> checkpointBeforeResponse = http(f, f.tenant, lifecycleOwner,
                    "GET", "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(checkpointBeforeResponse.statusCode()).as(checkpointBeforeResponse.body()).isEqualTo(200);
            JsonNode checkpointBefore = JSON.readTree(checkpointBeforeResponse.body());
            assertThat(checkpointBefore.path("version").asLong()).isZero();
            assertThat(checkpointBefore.path("nativePosition").asLong()).isZero();

            HttpResponse<String> feedResponse = http(f, f.tenant, lifecycleOwner,
                    "GET", "/api/v1/lifecycle-events?limit=10", null);
            assertThat(feedResponse.statusCode()).as(feedResponse.body()).isEqualTo(200);
            JsonNode page = JSON.readTree(feedResponse.body());
            assertThat(page.path("deliveryReceipt").asString()).isNotBlank();
            assertThat(page.path("checkpointVersion").asLong()).isZero();
            assertThat(page.path("records")).hasSize(2);

            JsonNode uploadRecord = page.path("records").get(0);
            JsonNode artifactRecord = page.path("records").get(1);
            assertThat(JSON.convertValue(uploadRecord, Map.class).keySet())
                    .containsExactlyInAnyOrder("recordVersion", "event", "data");
            assertThat(JSON.convertValue(artifactRecord, Map.class).keySet())
                    .containsExactlyInAnyOrder("recordVersion", "event", "data");
            assertThat(uploadRecord.has("nativePosition")).isFalse();
            assertThat(artifactRecord.has("nativePosition")).isFalse();
            assertThat(uploadRecord.path("recordVersion").asInt()).isEqualTo(1);
            assertThat(artifactRecord.path("recordVersion").asInt()).isEqualTo(1);
            MediaPublicLifecycleEvent uploadEvent = MediaPublicLifecycleEvent.fromPayload(
                    JSON.convertValue(uploadRecord.path("event"), Map.class));
            MediaPublicLifecycleEvent artifactEvent = MediaPublicLifecycleEvent.fromPayload(
                    JSON.convertValue(artifactRecord.path("event"), Map.class));

            String tenantRef = redactor.redact("tenant", f.tenant);
            String principalRef = redactor.redact("principal", f.principal);
            String correlationRef = redactor.redact("correlation", correlationId);
            String uploadAggregateRef = redactor.redact("aggregate", uploadId);
            String artifactAggregateRef = redactor.redact("aggregate", source.artifactId());

            assertThat(uploadEvent.schemaVersion()).isEqualTo(MediaPublicLifecycleEvent.SCHEMA_VERSION);
            assertThat(uploadEvent.eventType().wireName()).isEqualTo("media.upload.started");
            assertThat(uploadEvent.aggregateType()).isEqualTo("upload");
            assertThat(uploadEvent.aggregateVersion()).isEqualTo(1);
            assertThat(uploadEvent.classification()).isEqualTo("CONFIDENTIAL");
            assertThat(uploadEvent.appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
            assertThat(uploadEvent.terminalReadbackRequired()).isFalse();
            assertThat(uploadEvent.eventRef()).isEqualTo(redactor.redact("event", uploadEventId));
            assertThat(uploadEvent.tenantRef()).isEqualTo(tenantRef);
            assertThat(uploadEvent.principalRef()).isEqualTo(principalRef);
            assertThat(uploadEvent.correlationRef()).isEqualTo(correlationRef);
            assertThat(uploadEvent.causationRef()).isEmpty();
            assertThat(uploadEvent.aggregateRef()).isEqualTo(uploadAggregateRef);
            assertThat(JSON.convertValue(uploadRecord.path("data"), Map.class).keySet())
                    .containsExactlyInAnyOrder("uploadId", "expectedByteLength");
            assertThat(uploadRecord.path("data").path("uploadId").asString()).isEqualTo(uploadAggregateRef);
            assertThat(uploadRecord.path("data").path("expectedByteLength").isIntegralNumber()).isTrue();
            assertThat(uploadRecord.path("data").path("expectedByteLength").asLong()).isEqualTo(source.bytes().length);

            assertThat(artifactEvent.schemaVersion()).isEqualTo(MediaPublicLifecycleEvent.SCHEMA_VERSION);
            assertThat(artifactEvent.eventType().wireName()).isEqualTo("media.artifact.completed");
            assertThat(artifactEvent.aggregateType()).isEqualTo("artifact");
            assertThat(artifactEvent.aggregateVersion()).isEqualTo(1);
            assertThat(artifactEvent.classification()).isEqualTo("CONFIDENTIAL");
            assertThat(artifactEvent.appendFinality()).isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
            assertThat(artifactEvent.terminalReadbackRequired()).isFalse();
            assertThat(artifactEvent.eventRef()).isEqualTo(redactor.redact("event", artifactEventId));
            assertThat(artifactEvent.tenantRef()).isEqualTo(tenantRef);
            assertThat(artifactEvent.principalRef()).isEqualTo(principalRef);
            assertThat(artifactEvent.correlationRef()).isEqualTo(correlationRef);
            assertThat(artifactEvent.causationRef()).isEqualTo(redactor.redact("causation", uploadEventId));
            assertThat(artifactEvent.aggregateRef()).isEqualTo(artifactAggregateRef);
            assertThat(JSON.convertValue(artifactRecord.path("data"), Map.class).keySet())
                    .containsExactlyInAnyOrder("artifactId", "artifactVersionId", "byteLength");
            assertThat(artifactRecord.path("data").path("artifactId").asString())
                    .isEqualTo(artifactAggregateRef);
            assertThat(artifactRecord.path("data").path("artifactVersionId").asString())
                    .isEqualTo(redactor.redact("artifact-version", artifactVersionId));
            assertThat(artifactRecord.path("data").path("byteLength").isIntegralNumber()).isTrue();
            assertThat(artifactRecord.path("data").path("byteLength").asLong()).isEqualTo(source.bytes().length);
            assertThat(artifactRecord.path("data").has("contentDigest")).isFalse();
            assertThat(List.of(uploadEvent.eventRef(), artifactEvent.eventRef())).doesNotHaveDuplicates();

            for (String rawIdentifier : List.of(
                    f.tenant, f.principal, uploadId, source.artifactId(), artifactVersionId,
                    source.sha256(), correlationId, uploadEventId, artifactEventId)) {
                assertThat(page.toString()).doesNotContain(rawIdentifier);
            }

            HttpResponse<String> checkpointAfterResponse = http(f, f.tenant, lifecycleOwner,
                    "GET", "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(checkpointAfterResponse.statusCode()).as(checkpointAfterResponse.body()).isEqualTo(200);
            JsonNode checkpointAfter = JSON.readTree(checkpointAfterResponse.body());
            assertThat(checkpointAfter.path("version").asLong()).isZero();
            assertThat(checkpointAfter.path("nativePosition").asLong()).isZero();

            assertLifecycleSdkConsumesPages(f, lifecycleOwner, uploadEvent.eventRef(), artifactEvent.eventRef());
        } finally {
            if (launcher != null) launcher.destroyForcibly();
            cleanup(f);
        }
    }

    private static void assertLifecycleSdkConsumesPages(Fixture f, String token, String uploadRef, String artifactRef)
            throws Exception {
        Path clientPackage = repoRoot().resolve("libs/audio-video-client");
        assertThat(clientPackage.resolve("dist/canonical-operations.js"))
                .as("built public SDK; run pnpm --filter @audio-video/client build").isRegularFile();
        ProcessBuilder builder = new ProcessBuilder("node", "--input-type=module", "--eval", """
                import assert from 'node:assert/strict';
                import { createMediaCanonicalClient } from '@audio-video/client/canonical-operations';

                const [baseUrl, tenantId, principal, uploadRef, artifactRef] = process.argv.slice(1);
                const client = createMediaCanonicalClient({
                  baseUrl, tenantId, defaultHeaders: { 'X-Principal-ID': principal },
                  getAccessToken: () => process.env.MEDIA_LIVE_LIFECYCLE_TOKEN,
                });
                const first = await client.listLifecycleEvents({ limit: 1 });
                assert.deepEqual(first.records.map(record => record.event.eventRef), [uploadRef]);
                assert.ok(first.nextCursor);
                assert.equal((await client.getLifecycleCheckpoint()).nativePosition, 0);
                const acknowledge = page => client.acknowledgeLifecycleEvents({
                  expectedVersion: page.checkpointVersion, deliveryReceipt: page.deliveryReceipt,
                });
                assert.equal((await acknowledge(first)).nativePosition, 1);
                const second = await client.listLifecycleEvents({ limit: 1, cursor: first.nextCursor });
                assert.deepEqual(second.records.map(record => record.event.eventRef), [artifactRef]);
                assert.equal(second.nextCursor, undefined);
                assert.equal((await acknowledge(second)).nativePosition, 2);
                assert.equal((await acknowledge(first)).nativePosition, 2);
                const empty = await client.listLifecycleEvents({ limit: 1 });
                assert.deepEqual(empty.records, []);
                assert.equal(empty.deliveryReceipt, undefined);
                """, "http://127.0.0.1:" + f.port, f.tenant, f.principal, uploadRef, artifactRef);
        Path output = Files.createTempFile("media-lifecycle-sdk-", ".log");
        Process process = null;
        try {
            builder.directory(clientPackage.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().put("MEDIA_LIVE_LIFECYCLE_TOKEN", token);
            process = builder.start();
            assertThat(process.waitFor(25, TimeUnit.SECONDS)).as("live lifecycle SDK consumer completes").isTrue();
            String diagnostics = Files.readString(output);
            assertThat(diagnostics).doesNotContain(token);
            assertThat(process.exitValue()).as(diagnostics).isZero();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            Files.deleteIfExists(output);
        }
    }

    @Test
    void installedCliReconcilesLostSubmitAcknowledgementAfterRestartWithoutSecondEffect(@TempDir Path cliWork) throws Exception {
        Fixture f = fixture(true, true);
        Process launcher = null;
        Path droppedAcknowledgement = Files.createTempFile("media-cli-job-ack-", ".json");
        Files.deleteIfExists(droppedAcknowledgement);
        try {
            MediaDevLiveFixtures.installPackedCli(repoRoot(), cliWork);
            launcher = start(f, true);
            String owner = token(f.tenant, f.principal);
            Source source = upload(f, owner, 8);
            String requestId = "cli-lost-ack-" + f.run;
            List<String> submitCommand = List.of("job", "submit", "--artifact", source.artifactId(),
                    "--request-id", requestId, "--job-type", "TRANSCODE", "--provider-hint", PROVIDER);
            CliResult first;
            try (LostJobSubmitAckProxy proxy = new LostJobSubmitAckProxy(f.port, droppedAcknowledgement)) {
                first = runDevCli(cliWork, f, proxy.port(), owner, submitCommand);
            }

            assertThat(first.exitCode()).as("CLI stdout=%s stderr=%s", first.stdout(), first.stderr()).isEqualTo(1);
            assertThat(first.stdout()).isEmpty();
            JsonNode lostAck = JSON.readTree(first.stderr().strip());
            assertThat(lostAck.path("schemaVersion").asString()).isEqualTo("media.cli-error.v1");
            assertThat(lostAck.path("commandId").asString()).isEqualTo("media.cli.local-development.job.submit");
            assertThat(lostAck.path("code").asString()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(lostAck.path("requestId").asString()).isEqualTo(requestId);

            JsonNode accepted = JSON.readTree(Files.readString(droppedAcknowledgement, StandardCharsets.UTF_8));
            String jobId = accepted.path("jobId").asString();
            assertThat(jobId).isNotBlank();
            assertThat(accepted.path("status").asString()).isIn("ACCEPTED", "RUNNING", "COMPLETED");
            JsonNode completedBeforeRestart = awaitStatus(f, owner, jobId, "COMPLETED", 120);
            assertThat(completedBeforeRestart.path("requestId").asString()).isEqualTo(requestId);
            assertThat(completedBeforeRestart.path("artifactId").asString()).isEqualTo(source.artifactId());
            assertDecodedOutput(f, jobId, completedBeforeRestart, source, 16_000);
            assertSourceArtifactReadback(f, owner, source);
            assertThat(attemptStates(f, jobId)).containsExactly("SUCCEEDED");
            assertThat(jobCountByRequest(f, requestId)).isEqualTo(1);

            Path output = opDir(f, jobId).resolve("out.bin");
            byte[] outputBytes = Files.readAllBytes(output);
            long outputModifiedAt = Files.getLastModifiedTime(output).toMillis();
            stop(launcher);
            launcher = start(f, true);

            JsonNode restartedJob = get(f, owner, jobId);
            assertThat(restartedJob).isEqualTo(completedBeforeRestart);
            assertSourceArtifactReadback(f, owner, source);

            CliResult replay = runDevCli(cliWork, f, f.port, owner, submitCommand);
            assertThat(replay.exitCode()).as("CLI stdout=%s stderr=%s", replay.stdout(), replay.stderr()).isZero();
            assertThat(replay.stderr()).isEmpty();
            JsonNode replayOutput = JSON.readTree(replay.stdout().strip());
            assertThat(replayOutput.path("schemaVersion").asString()).isEqualTo("media.cli-result.v1");
            assertThat(replayOutput.path("commandId").asString()).isEqualTo("media.cli.local-development.job.submit");
            assertCliJobReadback(replayOutput.path("job"), restartedJob, jobId, requestId);

            CliResult status = runDevCli(cliWork, f, f.port, owner,
                    List.of("job", "get", "--job", jobId, "--request-id", requestId));
            assertThat(status.exitCode()).as("CLI stdout=%s stderr=%s", status.stdout(), status.stderr()).isZero();
            assertThat(status.stderr()).isEmpty();
            JsonNode statusOutput = JSON.readTree(status.stdout().strip());
            assertThat(statusOutput.path("commandId").asString()).isEqualTo("media.cli.local-development.job.get");
            assertCliJobReadback(statusOutput.path("job"), restartedJob, jobId, requestId);

            String lifecycleOwner = lifecycleToken(f.tenant, f.principal);
            assertCompletedTranscodeNativeReadback(f, cliWork, lifecycleOwner,
                    jobId, requestId, completedBeforeRestart);
            stop(launcher);
            launcher = start(f, true);
            assertInstalledSdkReplaysCheckpoint(f, cliWork, lifecycleOwner);

            assertThat(get(f, owner, jobId)).isEqualTo(completedBeforeRestart);
            assertThat(jobCountByRequest(f, requestId)).isEqualTo(1);
            assertThat(attemptStates(f, jobId)).containsExactly("SUCCEEDED");
            assertThat(Files.readAllBytes(output)).isEqualTo(outputBytes);
            assertThat(Files.getLastModifiedTime(output).toMillis()).isEqualTo(outputModifiedAt);
        } finally {
            if (launcher != null && launcher.isAlive()) launcher.destroyForcibly();
            cleanup(f);
            Files.deleteIfExists(droppedAcknowledgement);
        }
    }

    @Test
    void providerAbsentAfterRestartLeavesAnHonestUnknownAndNeverReRunsOrGuessesTheOutput() throws Exception {
        Fixture f = null;
        MediaDevIssuerHeadlessAuthFixture auth = null;
        Path authWorkDirectory = Files.createTempDirectory("media-job-unknown-shared-auth-");
        Process launcher = null;
        try {
            String authRun = UUID.randomUUID().toString().replace("-", "");
            String tenant = "tenant-job-unknown-" + authRun;
            auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, authWorkDirectory, authRun, tenant,
                    "owner-job-unknown-" + authRun);
            f = fixture(true, true, false, tenant, auth.principal());
            auth.configure(f.environment);
            installWorkspaceLifecyclePolicy(f, auth.workspace());
            launcher = start(f, true);
            String owner = auth.token(List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:job:create", "media:job:read", "media:job:cancel", "media:project:dev:read"), 840);
            auth.assertExactSubmitScope(owner);
            auth.selectWorkspaceContext(f.port, owner);
            Source c = upload(f, owner, 7);
            hold(f, "after-commit", c);
            String id = submit(f, owner, c, "u-" + f.run, Map.of()).path("jobId").asString();
            awaitReached(f, "after-commit", c);
            byte[] receipt = Files.readAllBytes(opDir(f, id).resolve("receipt.json"));
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            clearGate(f);

            // The provider is not configured in the restarted process: it cannot prove anything, so it must not guess.
            launcher = start(f, false);
            auth.selectWorkspaceContext(f.port, owner);
            JsonNode unknown = awaitTerminal(f, owner, id, 150);
            assertThat(unknown.path("status").asString()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(unknown.path("failureCode").asString()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(unknown.path("result").path("providerOutcome").asString()).isEqualTo("UNKNOWN");
            assertThat(Files.readAllBytes(opDir(f, id).resolve("receipt.json"))).isEqualTo(receipt);
            assertThat(attemptStates(f, id)).containsExactly("OUTCOME_UNKNOWN");

            // Even once the provider is back, a recorded UNKNOWN is never silently rewritten or re-dispatched.
            stop(launcher);
            launcher = start(f, true);
            auth.selectWorkspaceContext(f.port, owner);
            assertThat(get(f, owner, id)).isEqualTo(unknown);
            assertThat(attemptStates(f, id)).containsExactly("OUTCOME_UNKNOWN");
            try (Stream<Path> reached = Files.list(f.gate)) {
                assertThat(reached.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("reached-")).count())
                        .isZero();
            }
        } finally {
            if (launcher != null) launcher.destroyForcibly();
            try {
                if (auth != null) auth.close();
            } finally {
                if (f != null) cleanup(f);
                try (Stream<Path> paths = Files.walk(authWorkDirectory)) {
                    paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                } catch (IOException ignored) { }
            }
        }
    }

    // ---- fixtures and helpers -------------------------------------------------------------------------------

    private static Fixture fixture(boolean requireFfmpeg) throws Exception {
        return fixture(requireFfmpeg, false);
    }

    private static Fixture fixture(boolean requireFfmpeg, boolean enableNativeLifecycle) throws Exception {
        return fixture(requireFfmpeg, enableNativeLifecycle, false);
    }

    private static Fixture canonicalTranscodeFixture(String tenant, String principal) throws Exception {
        return fixture(true, true, true, tenant, principal);
    }

    private static Fixture canonicalTranscodeFixtureWithPostgresProfileAuthority(String tenant, String principal)
            throws Exception {
        return fixture(true, true, false, tenant, principal);
    }

    private static Fixture fixture(boolean requireFfmpeg, boolean enableNativeLifecycle,
                                   boolean installTestProfileAuthority) throws Exception {
        return fixture(requireFfmpeg, enableNativeLifecycle, installTestProfileAuthority, null, null);
    }

    private static Fixture fixture(boolean requireFfmpeg, boolean enableNativeLifecycle,
                                   boolean installTestProfileAuthority, String tenantOverride,
                                   String principalOverride) throws Exception {
        String ffmpeg = System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg");
        String ffprobe = System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe");
        Assumptions.assumeTrue(!requireFfmpeg || Files.isExecutable(Path.of(ffmpeg)) && Files.isExecutable(Path.of(ffprobe)),
                "MEDIA_FFMPEG and MEDIA_FFPROBE must name a working FFmpeg pair");
        String run = UUID.randomUUID().toString().replace("-", "");
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        String bucket = "media-job-restart-" + run;
        try (S3Client s3 = s3()) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
        Path services = Files.createTempDirectory("media-job-restart-services-");
        installDescriptors(services, installTestProfileAuthority);
        String childClasspath = System.getProperty("media.child.classpath", "");
        assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
        Path spool = Files.createTempDirectory("media-job-restart-spool-");
        Path gate = Files.createTempDirectory("media-job-restart-gate-");
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENABLED", "true");
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        env.put("MEDIA_FFMPEG", ffmpeg);
        env.put("MEDIA_FFPROBE", ffprobe);
        env.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg);
        env.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe);
        env.put("MEDIA_PROFILE", "dev");
        env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
        env.put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        env.put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        env.put("MEDIA_HTTP_PORT", Integer.toString(port));
        env.put("MEDIA_LOCAL_PROVIDER_ENABLED", "true");
        env.put("MEDIA_EVENT_PLANE_ENABLED", "false");
        env.put("MEDIA_JOB_TIMEOUT_MS", "20000");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_LAUNCHER_DB_PASSWORD");
        env.put("MEDIA_LAUNCHER_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_SECRET");
        env.put("MEDIA_LAUNCHER_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_LAUNCHER_SECRET", LOCALSTACK.getSecretKey());
        env.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_JOB_RESTART_FEED_TOKEN_KEY");
        env.put("MEDIA_JOB_RESTART_FEED_TOKEN_KEY", "media-job-restart-feed-token-key-" + run);
        env.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_JOB_RESTART_REDACTION_KEY");
        env.put("MEDIA_JOB_RESTART_REDACTION_KEY", "media-job-restart-redaction-key-" + run);
        // The Explorer's DEV_ONLY context route (/dev/v1/context) is served by the dev project host.
        env.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_PROJECT_TIMELINE_SCHEMA", "media_dev_job_restart_" + run);
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_PROJECT_TIMELINE_DB_PASSWORD");
        env.put("MEDIA_PROJECT_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
        String tenant = tenantOverride != null ? tenantOverride : "tenant-job-restart-" + run;
        String principal = principalOverride != null ? principalOverride : "principal-job-restart-" + run;
        if (enableNativeLifecycle) {
            env.put("MEDIA_FIXTURE_NATIVE_LIFECYCLE_TENANT", tenant);
            env.put("MEDIA_FIXTURE_NATIVE_LIFECYCLE_PRINCIPAL", principal);
        }
        return new Fixture(run, tenant, principal, bucket, port, spool, gate,
                Files.createTempFile("media-job-restart-process-", ".log"),
                services + java.io.File.pathSeparator + childClasspath, env);
    }

    private static Process start(Fixture f, boolean withProvider) throws Exception {
        Map<String, String> env = new HashMap<>(f.environment);
        String ffmpeg = System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg");
        String ffprobe = System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe");
        if (withProvider) {
            env.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg);
            env.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe);
            env.put("MEDIA_DEV_FFMPEG_JOB_SPOOL", f.spool.toString());
            env.put("MEDIA_DEV_FFMPEG_JOB_FAULT_GATE_DIR", f.gate.toString());
            String libraryPath = System.getenv("MEDIA_DEV_RENDER_LD_LIBRARY_PATH");
            if (libraryPath != null && !libraryPath.isBlank()) {
                env.put("MEDIA_DEV_RENDER_LD_LIBRARY_PATH", libraryPath);
            }
        }
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(javaBin, "-cp", f.classpath, "com.ghatana.media.integration.MediaLauncherProcessFixtures");
        builder.environment().keySet().removeIf(key -> {
            String normalized = key.toUpperCase(java.util.Locale.ROOT);
            return normalized.contains("EVENT_PLANE") || normalized.contains("KAFKA")
                    || "MEDIA_POSTGRES_POOL_SIZE".equals(normalized)
                    || "MEDIA_FIXTURE_NATIVE_LIFECYCLE_TENANT".equals(key)
                    || "MEDIA_FIXTURE_NATIVE_LIFECYCLE_PRINCIPAL".equals(key);
        });
        builder.environment().putAll(env);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(f.log.toFile()));
        Process process = builder.start();
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) throw new AssertionError("MediaLauncher exited: " + process.exitValue()
                    + "\n" + Files.readString(f.log));
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port + "/health/ready")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return process;
            } catch (java.io.IOException ignored) { }
            Thread.sleep(200);
        }
        throw new AssertionError("MediaLauncher did not become ready");
    }

    private static void stop(Process process) throws Exception {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static String token(String tenant, String principal) throws Exception {
        return token(tenant, principal, false);
    }

    private record HarnessResult(int exitCode, String output) { }

    private static HttpServer oidcJwksServer(RSAKey key) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] document = new JWKSet(List.of(key.toPublicJWK())).toString().getBytes(StandardCharsets.UTF_8);
        server.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, document.length);
            try (OutputStream output = exchange.getResponseBody()) { output.write(document); }
        });
        server.start();
        return server;
    }

    private static int freePort() throws IOException {
        try (var socket = new java.net.ServerSocket(0)) { return socket.getLocalPort(); }
    }

    private static String issueOidcToken(
            RSAKey key, String issuer, String tenant, String subject, List<String> permissions) throws Exception {
        return issueOidcToken(key, issuer, tenant, subject, permissions, null);
    }

    private static String issueOidcToken(RSAKey key, String issuer, String tenant, String subject,
                                         List<String> permissions, String authorizedParty) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(issuer).audience("ghatana-media").subject(subject)
                .issueTime(java.util.Date.from(now)).expirationTime(java.util.Date.from(now.plusSeconds(300)))
                .notBeforeTime(java.util.Date.from(now.minusSeconds(1)))
                .claim("typ", "Bearer").claim("tenant_id", tenant).claim("tenantId", tenant)
                .claim("media_tenant", List.of(tenant)).claim("purpose", "workspace-membership")
                .claim("jti", UUID.randomUUID().toString()).claim("permissions", permissions);
        if (authorizedParty != null) claims.claim("azp", authorizedParty);
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .type(JOSEObjectType.JWT).keyID(key.getKeyID()).build(), claims.build());
        signed.sign(new RSASSASigner(key));
        return signed.serialize();
    }

    private static HarnessResult runCoreProvisioner(
            String classpath, Map<String, String> environment, String token, Path output,
            String mode, List<String> options) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classpath,
                "com.ghatana.media.launcher.MediaDevSourceRightsProvisioningIntegrationHarness", mode));
        command.addAll(options);
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().putAll(environment);
        Process process = builder.start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write((token + "\n").getBytes(StandardCharsets.UTF_8));
        }
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Core source-rights owner did not terminate after timeout");
            }
            throw new AssertionError("Core source-rights owner timed out");
        }
        String captured = Files.readString(output);
        assertThat(process.exitValue()).as(captured).isZero();
        return new HarnessResult(process.exitValue(), captured);
    }

    private static JsonNode coreProvisionerResult(HarnessResult result, String resultField) throws Exception {
        List<String> lines = result.output().lines().toList();
        for (int index = lines.size() - 1; index >= 0; index--) {
            String line = lines.get(index).strip();
            if (!line.startsWith("{")) continue;
            try {
                JsonNode candidate = JSON.readTree(line);
                if (candidate.isObject() && candidate.has(resultField)) return candidate;
            } catch (tools.jackson.core.JacksonException ignored) {
                // Runtime diagnostics are JSON-lines too; skip them until the requested command result appears.
            }
        }
        throw new AssertionError("source-rights provisioner output did not contain a JSON result with "
                + resultField + ": " + result.output());
    }

    private static String lifecycleToken(String tenant, String principal) throws Exception {
        return token(tenant, principal, true);
    }

    private static String token(String tenant, String principal, boolean lifecyclePermissions) throws Exception {
        return token(tenant, principal, lifecyclePermissions, List.of());
    }

    private static String token(
            String tenant, String principal, boolean lifecyclePermissions, List<String> additionalPermissions)
            throws Exception {
        Path repoRoot = repoRoot();
        List<String> command = new ArrayList<>(List.of("node", "scripts/media-dev-identity-token.mjs",
                "--tenant", tenant, "--subject", principal, "--expires-in", "300"));
        List<String> permissions = new ArrayList<>(List.of("media:artifact:create", "media:artifact:write",
                "media:artifact:read", "media:job:create", "media:job:read", "media:job:cancel",
                "media:project:dev:read"));
        if (lifecyclePermissions) permissions.addAll(List.of("media:event:read", "media:event:checkpoint"));
        permissions.addAll(additionalPermissions);
        for (String permission : permissions) {
            command.add("--permission");
            command.add(permission);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(repoRoot.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("MEDIA_PROFILE", "dev");
        builder.environment().put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        builder.environment().put("MEDIA_DEV_IDENTITY_ENABLED", "true");
        builder.environment().put("MEDIA_DEV_JWT_HMAC_SECRET", DEV_SECRET);
        Process issuer = builder.start();
        String output = new String(issuer.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).trim();
        assertThat(issuer.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(issuer.exitValue()).as("DEV_ONLY issuer output: " + output).isZero();
        return output;
    }

    private static String streamToken(String tenant, String principal) throws Exception {
        return token(tenant, principal, false, List.of("media:stream:create", "media:stream:write", "media:stream:close"));
    }

    private static Path repoRoot() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(root.resolve("scripts/media-dev-identity-token.mjs"))) {
            root = root.getParent();
            if (root == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return root;
    }

    private record CliResult(int exitCode, String stdout, String stderr) { }

    private static CliResult runDevCli(Path work, Fixture f, int endpointPort, String bearerToken,
                                       List<String> commandArguments) throws Exception {
        Path cli = work.resolve(MediaDevLiveFixtures.INSTALLED_CLI);
        List<String> command = new ArrayList<>(List.of("node", cli.toString()));
        command.addAll(commandArguments);
        command.addAll(List.of("--endpoint", "http://127.0.0.1:" + endpointPort,
                "--tenant", f.tenant, "--principal", f.principal));
        Path stdout = Files.createTempFile("media-job-cli-stdout-", ".capture");
        Path stderr = Files.createTempFile("media-job-cli-stderr-", ".capture");
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(work.resolve("packed-cli/consumer").toFile());
            builder.environment().remove("NODE_PATH");
            builder.redirectOutput(stdout.toFile());
            builder.redirectError(stderr.toFile());
            builder.environment().put("MEDIA_PROFILE", "dev");
            builder.environment().put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
            builder.environment().put("GHATANA_MEDIA_REQUEST_TIMEOUT_MS", "10000");
            builder.environment().put("GHATANA_MEDIA_BEARER_TOKEN", bearerToken);
            Process process = builder.start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
                throw new AssertionError("Real-host DEV_ONLY job CLI exceeded 45 seconds");
            }
            String out = Files.readString(stdout, StandardCharsets.UTF_8);
            String err = Files.readString(stderr, StandardCharsets.UTF_8);
            assertThat(out + err).doesNotContain(bearerToken);
            return new CliResult(process.exitValue(), out, err);
        } finally {
            Files.deleteIfExists(stdout);
            Files.deleteIfExists(stderr);
        }
    }

    private static int jobCountByRequest(Fixture f, String requestId) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id=?")) {
            statement.setString(1, f.tenant);
            statement.setString(2, requestId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getInt(1);
            }
        }
    }

    private static long processingAttemptCount(Fixture f) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=?")) {
            statement.setString(1, f.tenant);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static long artifactRows(Fixture f) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=?")) {
            statement.setString(1, f.tenant);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static long lifecycleOutboxCount(Fixture f) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_lifecycle_outbox WHERE tenant_id=?")) {
            statement.setString(1, f.tenant);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static void assertNativeFeedStoreReadsWithResolvedMembership(
            Fixture f, String oidcToken, String workspace, JsonNode membership) throws Exception {
        Instant checkedAt = Instant.parse(membership.path("checkedAt").asString());
        Instant expiresAt = Instant.parse(membership.path("membershipExpiresAt").asString());
        Instant issuedAt = SignedJWT.parse(oidcToken).getJWTClaimsSet().getIssueTime().toInstant();
        var principal = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                f.tenant, f.principal, issuedAt,
                MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
        var scope = new MediaNativeLifecycleFeedContracts.Scope(
                principal, issuedAt.getEpochSecond(), workspace, Operation.FEED_READ.membershipScope(),
                membership.path("membershipRevision").asString(), checkedAt, expiresAt);
        try (AutoCloseable installed = TestAwsStateInstall.install(f.environment);
             MediaNativeLifecycleFeedContracts.Store store =
                     new PostgresqlMediaNativeLifecycleStoreFactory().create(f.environment)) {
            assertThat(store.ready()).isTrue();
            MediaNativeLifecycleFeedContracts.FeedPage page = store.pull(scope, 100, "");
            assertThat(page.records()).isNotEmpty();
            assertThat(page.deliveryReceipt()).isNotBlank();
        }
    }

    private static String storedArtifactWorkspaceId(Fixture f, String artifactId, String versionId) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT workspace_id FROM media_artifacts "
                             + "WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND version_id=?")) {
            statement.setString(1, f.tenant);
            statement.setString(2, f.principal);
            statement.setString(3, artifactId);
            statement.setString(4, versionId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).as("exact artifact version owner workspace readback").isTrue();
                String workspaceId = rows.getString(1);
                assertThat(workspaceId).isNotBlank();
                assertThat(rows.next()).as("exact owner workspace row is unique").isFalse();
                return workspaceId;
            }
        }
    }

    private static String workspaceIdForJob(Fixture f, String jobId) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT workspace_id FROM media_processing_jobs WHERE tenant_id=? AND job_id=?")) {
            query.setString(1, f.tenant);
            query.setString(2, jobId);
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).as("canonical job workspace is persisted").isTrue();
                String workspaceId = rows.getString(1);
                assertThat(workspaceId).isNotBlank();
                assertThat(rows.next()).isFalse();
                return workspaceId;
            }
        }
    }

    private static MediaNativeLifecycleFeedContracts.Scope projectionScope(
            Fixture f, String workspaceId) {
        Instant now = Instant.now();
        var principal = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                f.tenant, f.principal, now,
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
        return new MediaNativeLifecycleFeedContracts.Scope(principal, 1L, workspaceId,
                MediaNativeLifecycleFeedContracts.LIFECYCLE_PROJECTION_APPLY_SCOPE,
                "fixture-membership-revision-v1",
                now, now.plusSeconds(3_600));
    }

    private static boolean fixtureProjectionScope(MediaNativeLifecycleFeedContracts.Scope scope,
            Fixture f, String workspaceId) {
        return f.principal.equals(scope.principalId()) && f.tenant.equals(scope.tenantId())
                && workspaceId.equals(scope.workspaceId())
                && MediaNativeLifecycleFeedContracts.LIFECYCLE_PROJECTION_APPLY_SCOPE
                        .equals(scope.operationScope());
    }

    private static long directoryEntryCount(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) { return entries.count(); }
    }

    private static String schemaJdbcUrl(String schema) {
        if (schema == null || !schema.matches("auth_j20_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid J20 Auth Gateway schema");
        }
        return POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
    }

    private static void createSchema(String schema) throws Exception {
        if (schema == null || !schema.matches("auth_j20_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid J20 Auth Gateway schema");
        }
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + schema + "\"");
        }
    }

    private static void dropSchema(String schema) {
        if (schema == null || !schema.matches("(?:auth_j20_|media_dev_job_restart_)[a-f0-9]{32}")) return;
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        } catch (Exception ignored) { }
    }

    private static long jobEventCount(Fixture f, String jobId, String eventType) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM media_processing_lifecycle_outbox "
                             + "WHERE tenant_id=? AND aggregate_type='processing-job' AND aggregate_id=? AND event_type=?")) {
            statement.setString(1, f.tenant);
            statement.setString(2, jobId);
            statement.setString(3, eventType);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static EventPlaneOutboxSnapshot outboxSnapshot(Fixture f, String jobId) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT event_id,published_at,dead_lettered_at,dead_letter_reason,attempts,event_plane_offset,claim_owner "
                             + "FROM media_processing_lifecycle_outbox "
                             + "WHERE tenant_id=? AND aggregate_id=? AND event_type='media.job.accepted'")) {
            query.setString(1, f.tenant);
            query.setString(2, jobId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return null;
                Object published = rows.getObject("published_at");
                Long publishedAt = published instanceof Number number ? number.longValue() : null;
                Object deadLettered = rows.getObject("dead_lettered_at");
                Long deadLetteredAt = deadLettered instanceof Number number ? number.longValue() : null;
                EventPlaneOutboxSnapshot snapshot = new EventPlaneOutboxSnapshot(
                        rows.getString("event_id"), publishedAt, deadLetteredAt,
                        rows.getString("dead_letter_reason"), rows.getInt("attempts"),
                        rows.getString("event_plane_offset"), rows.getString("claim_owner") != null);
                assertThat(rows.next()).as("one canonical accepted bridge intent per job").isFalse();
                return snapshot;
            }
        }
    }

    private static EventPlaneOutboxSnapshot awaitEventPlaneAppendInFlight(
            Fixture f, String jobId, EventPlaneLostAckFixture bridge) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        EventPlaneOutboxSnapshot snapshot = null;
        while (System.nanoTime() < deadline) {
            snapshot = outboxSnapshot(f, jobId);
            if (snapshot != null && snapshot.claimed() && bridge.postCalls(snapshot.eventId()) > 0) {
                return snapshot;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Event Plane append did not become in-flight; snapshot=" + snapshot
                + ", POSTs=" + bridge.postCalls() + ", GETs=" + bridge.lookupCalls());
    }

    private static EventPlaneOutboxSnapshot awaitEventPlaneOutboxPublished(
            Fixture f, String jobId, EventPlaneLostAckFixture bridge) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        EventPlaneOutboxSnapshot snapshot = null;
        while (System.nanoTime() < deadline) {
            snapshot = outboxSnapshot(f, jobId);
            if (snapshot != null && snapshot.attempts() > 0 && bridge.postCalls(snapshot.eventId()) > 0
                    && bridge.lookupCalls(snapshot.eventId()) > 0 && snapshot.publishedAt() != null) {
                return snapshot;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Event Plane outbox did not reach published state"
                + "; snapshot=" + snapshot + ", POSTs=" + bridge.postCalls() + ", GETs=" + bridge.lookupCalls());
    }

    private static EventPlaneOutboxSnapshot awaitEventPlaneOutboxUnknown(
            Fixture f, String jobId, EventPlaneLostAckFixture bridge) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        EventPlaneOutboxSnapshot snapshot = null;
        while (System.nanoTime() < deadline) {
            snapshot = outboxSnapshot(f, jobId);
            if (snapshot != null && "OUTCOME_UNKNOWN".equals(snapshot.deadLetterReason())
                    && bridge.lookupCalls(snapshot.eventId()) > 0) {
                return snapshot;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Event Plane outbox did not persist UNKNOWN before readback recovery"
                + "; snapshot=" + snapshot + ", POSTs=" + bridge.postCalls() + ", GETs=" + bridge.lookupCalls());
    }

    private static void assertExactSourceVersion(Fixture f, String bearerToken, Source source) throws Exception {
        String version = java.net.URLEncoder.encode(source.versionId(), StandardCharsets.UTF_8);
        HttpResponse<String> response = http(f, f.tenant, bearerToken, "GET",
                "/dev/v1/artifacts/" + source.artifactId() + "/metadata?versionId=" + version, null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode readback = JSON.readTree(response.body());
        assertThat(readback.path("outcome").asString()).isEqualTo("SUCCEEDED");
        JsonNode exactArtifact = readback.path("outputs").path(0).path("payload");
        assertThat(exactArtifact.path("artifactId").asString()).isEqualTo(source.artifactId());
        assertThat(exactArtifact.path("versionId").asString()).isEqualTo(source.versionId());
    }

    private static void assertSourceArtifactReadback(Fixture f, String bearerToken, Source source) throws Exception {
        HttpResponse<String> response = http(f, f.tenant, bearerToken, "GET",
                "/api/v1/artifacts/" + source.artifactId(), null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode artifact = JSON.readTree(response.body());
        assertThat(artifact.path("sha256").asString()).isEqualTo(source.sha256());
        String reference = artifact.path("objectReference").asString();
        String key = reference.substring(("s3://" + f.bucket + "/").length());
        try (S3Client s3 = s3()) {
            byte[] stored = s3.getObjectAsBytes(software.amazon.awssdk.services.s3.model.GetObjectRequest.builder()
                    .bucket(f.bucket).key(key).build()).asByteArray();
            assertThat(stored).isEqualTo(source.bytes());
            assertThat(sha256(stored)).isEqualTo(source.sha256());
        }
    }

    private static void assertCliJobReadback(JsonNode cliJob, JsonNode persistedJob, String jobId, String requestId) {
        assertThat(cliJob.path("jobId").asString()).isEqualTo(jobId);
        assertThat(cliJob.path("requestId").asString()).isEqualTo(requestId);
        assertThat(cliJob.path("tenantId").asString()).isEqualTo(persistedJob.path("tenantId").asString());
        assertThat(cliJob.path("principalId").asString()).isEqualTo(persistedJob.path("principalId").asString());
        assertThat(cliJob.path("artifactId").asString()).isEqualTo(persistedJob.path("artifactId").asString());
        assertThat(cliJob.path("status").asString()).isEqualTo(persistedJob.path("status").asString());
        assertThat(cliJob.path("version")).isEqualTo(persistedJob.path("version"));
        assertThat(cliJob.path("result")).isEqualTo(persistedJob.path("result"));
    }

    private static final class LostJobSubmitAckProxy implements AutoCloseable {
        private final HttpServer server;
        private final HttpClient client = HttpClient.newHttpClient();
        private final int targetPort;
        private final Path droppedAcknowledgement;
        private final java.util.concurrent.atomic.AtomicBoolean dropped =
                new java.util.concurrent.atomic.AtomicBoolean();

        private LostJobSubmitAckProxy(int targetPort, Path droppedAcknowledgement) throws IOException {
            this.targetPort = targetPort;
            this.droppedAcknowledgement = droppedAcknowledgement;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::forward);
            server.start();
        }

        private int port() { return server.getAddress().getPort(); }

        private void forward(HttpExchange exchange) throws IOException {
            try {
                byte[] requestBody = exchange.getRequestBody().readAllBytes();
                HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + targetPort + exchange.getRequestURI()))
                        .timeout(Duration.ofSeconds(20));
                for (String header : List.of("Authorization", "X-Tenant-Id", "X-Principal-Id", "Content-Type",
                        "Accept", "Idempotency-Key")) {
                    List<String> values = exchange.getRequestHeaders().get(header);
                    if (values != null) values.forEach(value -> request.header(header, value));
                }
                request.method(exchange.getRequestMethod(), requestBody.length == 0
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(requestBody));
                HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                boolean submit = "POST".equals(exchange.getRequestMethod())
                        && "/api/v1/jobs".equals(exchange.getRequestURI().getPath());
                if (submit && response.statusCode() == 202 && dropped.compareAndSet(false, true)) {
                    Files.write(droppedAcknowledgement, response.body());
                    exchange.close();
                    return;
                }
                response.headers().map().forEach((name, values) -> {
                    if (!name.equalsIgnoreCase("connection") && !name.equalsIgnoreCase("content-length")
                            && !name.equalsIgnoreCase("transfer-encoding")) {
                        values.forEach(value -> exchange.getResponseHeaders().add(name, value));
                    }
                });
                byte[] responseBody = response.body();
                exchange.sendResponseHeaders(response.statusCode(), responseBody.length);
                try (OutputStream body = exchange.getResponseBody()) { body.write(responseBody); }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                respondFailure(exchange);
            } catch (Exception failure) {
                respondFailure(exchange);
            }
        }

        private static void respondFailure(HttpExchange exchange) {
            try {
                byte[] body = "acknowledgement proxy failed".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(502, body.length);
                try (OutputStream response = exchange.getResponseBody()) { response.write(body); }
            } catch (IOException ignored) { exchange.close(); }
        }

        @Override public void close() { server.stop(0); }
    }

    /** Simulates an Event Plane append committed before its acknowledgement is lost. */
    private static final class EventPlaneLostAckFixture implements AutoCloseable {
        private static final String APPEND_PATH = "/api/v1/streams/media-lifecycle/events";
        private final HttpServer server;
        private final CountDownLatch lostAcknowledgementRelease = new CountDownLatch(1);
        private final AtomicInteger postCalls = new AtomicInteger();
        private final AtomicInteger lookupCalls = new AtomicInteger();
        private final AtomicInteger nextOffset = new AtomicInteger(40);
        private final Map<String, StoredEventPlaneAppend> committedAppends = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> postCallsByEvent = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> lookupCallsByEvent = new ConcurrentHashMap<>();

        private record StoredEventPlaneAppend(JsonNode request, String offset, String idempotencyKey) { }

        private EventPlaneLostAckFixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(APPEND_PATH, this::handle);
            server.start();
        }

        private String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private int postCalls() { return postCalls.get(); }
        private int lookupCalls() { return lookupCalls.get(); }
        private int postCalls(String eventId) {
            AtomicInteger count = postCallsByEvent.get(eventId);
            return count == null ? 0 : count.get();
        }
        private int lookupCalls(String eventId) {
            AtomicInteger count = lookupCallsByEvent.get(eventId);
            return count == null ? 0 : count.get();
        }
        private String offset(String eventId) {
            StoredEventPlaneAppend stored = committedAppends.get(eventId);
            return stored == null ? null : stored.offset();
        }
        private void releaseLostAcknowledgement() { lostAcknowledgementRelease.countDown(); }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if ("POST".equals(exchange.getRequestMethod())) {
                    JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    String eventId = request.path("eventId").asString();
                    committedAppends.computeIfAbsent(eventId,
                            ignored -> new StoredEventPlaneAppend(request,
                                    Integer.toString(nextOffset.incrementAndGet()),
                                    exchange.getRequestHeaders().getFirst("Idempotency-Key")));
                    postCalls.incrementAndGet();
                    postCallsByEvent.computeIfAbsent(eventId, ignored -> new AtomicInteger()).incrementAndGet();
                    // Hold the accepted append while Media serves the native feed, then drop its ACK.
                    try {
                        if (!lostAcknowledgementRelease.await(55, TimeUnit.SECONDS)) {
                            exchange.close();
                            return;
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.close();
                    return;
                }
                if (!"GET".equals(exchange.getRequestMethod())) {
                    send(exchange, 405, "method not allowed");
                    return;
                }
                String rawPath = exchange.getRequestURI().getRawPath();
                String requestedId = URLDecoder.decode(rawPath.substring(APPEND_PATH.length() + 1),
                        StandardCharsets.UTF_8);
                lookupCalls.incrementAndGet();
                int eventLookup = lookupCallsByEvent.computeIfAbsent(requestedId, ignored -> new AtomicInteger())
                        .incrementAndGet();
                StoredEventPlaneAppend stored = committedAppends.get(requestedId);
                if (eventLookup == 1 || stored == null) {
                    // The append is committed, but the first exact lookup is unavailable. A later
                    // GET can reconcile it; this fixture never authorizes a second POST.
                    send(exchange, 503, "exact lookup unavailable");
                    return;
                }
                JsonNode request = stored.request();
                String callerEventId = request.path("eventId").asString();
                if (!callerEventId.equals(requestedId)) {
                    send(exchange, 404, "event not found");
                    return;
                }
                String idempotencyKey = stored.idempotencyKey();
                String tenantId = exchange.getRequestHeaders().getFirst("X-Tenant-Id");
                Map<String, Object> headers = new LinkedHashMap<>(
                        JSON.convertValue(request.path("headers"), Map.class));
                headers.put("tenantId", tenantId);
                headers.put("principalId", "media-event-plane-relay");
                headers.put("callerEventId", callerEventId);
                headers.put("streamId", "media-lifecycle");
                headers.put("correlationId", request.path("correlationId").asString());

                String storedEventId = UUID.nameUUIDFromBytes(callerEventId.getBytes(StandardCharsets.UTF_8)).toString();
                Map<String, Object> readback = new LinkedHashMap<>();
                readback.put("eventId", storedEventId);
                readback.put("storedEventId", storedEventId);
                readback.put("callerEventId", callerEventId);
                readback.put("streamId", "media-lifecycle");
                readback.put("offset", stored.offset());
                readback.put("eventType", request.path("eventType").asString());
                readback.put("eventVersion", request.path("eventVersion").asString());
                readback.put("timestamp", request.path("timestamp").asString());
                readback.put("contentType", request.path("contentType").asString());
                readback.put("headers", headers);
                readback.put("idempotencyKey", idempotencyKey);
                readback.put("correlationId", request.path("correlationId").asString());
                readback.put("causationId", request.path("causationId").asString(""));
                readback.put("source", request.path("source").asString());
                readback.put("payload", request.path("payload").toString());
                send(exchange, 200, JSON.writeValueAsString(readback));
            }
        }

        private static void send(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream response = exchange.getResponseBody()) { response.write(bytes); }
        }

        @Override public void close() { server.stop(0); }
    }

    private static HttpResponse<String> http(Fixture f, String tenant, String token, String method, String path,
                                             String body) throws Exception {
        return http(f, HttpClient.newHttpClient(), tenant, token, method, path, body);
    }

    private static HttpResponse<String> http(Fixture f, HttpClient client, String tenant, String token, String method,
                                             String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port + path))
                .header("X-Tenant-Id", tenant).header("Authorization", "Bearer " + token);
        if ("POST".equals(method)) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        } else if ("PUT".equals(method)) {
            request.header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        } else {
            request.GET();
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String metrics(Fixture f, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port + "/metrics"))
                .header("X-Tenant-Id", f.tenant)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/plain;version=0.0.4;charset=utf-8")
                .GET().build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private static HttpResponse<String> postCanonicalCancellation(
            Fixture f, String token, String jobId, String requestId, long expectedJobVersion) throws Exception {
        String body = JSON.writeValueAsString(Map.of(
                "requestId", requestId,
                "expectedJobVersion", expectedJobVersion,
                "reason", "USER_REQUEST"));
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + f.port + "/api/v1/jobs/" + jobId + "/cancel"))
                .header("X-Tenant-Id", f.tenant)
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", requestId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitAttemptFinalizationLock(Fixture f) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String updatePattern = "%UPDATE media_processing_attempts SET state='OUTCOME_UNKNOWN'%";
        while (System.nanoTime() < deadline) {
            try (Connection connection = DriverManager.getConnection(
                         POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 PreparedStatement waiting = connection.prepareStatement(
                         "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                                 + "AND wait_event_type='Lock' AND query ILIKE ?")) {
                waiting.setString(1, updatePattern);
                try (var rows = waiting.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    if (rows.getInt(1) > 0) return;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("launcher worker never blocked while persisting attempt cancellation finality\n"
                + (Files.exists(f.log) ? Files.readString(f.log) : "<no launcher log>"));
    }

    private static void consumeAcceptedLifecycleEventAfterRestart(Fixture f, String jobId) throws Exception {
        consumeAcceptedLifecycleEventAfterRestart(f, jobId, lifecycleToken(f.tenant, f.principal));
    }

    private static void consumeAcceptedLifecycleEventAfterRestart(Fixture f, String jobId, String owner) throws Exception {
        String projectionWorkspaceId = workspaceIdForJob(f, jobId);
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                f.environment.get("MEDIA_JOB_RESTART_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
        String expectedAggregateRef = redactor.redact("aggregate", jobId);
        String expectedTenantRef = redactor.redact("tenant", f.tenant);
        String expectedPrincipalRef = redactor.redact("principal", f.principal);

        try (AutoCloseable installed = TestAwsStateInstall.install(f.environment)) {
            HttpResponse<String> initialCheckpoint = http(f, f.tenant, owner, "GET",
                    "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(initialCheckpoint.statusCode()).as(initialCheckpoint.body()).isEqualTo(200);
            JsonNode checkpointResponse = JSON.readTree(initialCheckpoint.body());
            assertThat(checkpointResponse.path("version").asLong()).isZero();
            assertThat(checkpointResponse.path("nativePosition").asLong()).isZero();
            long expectedPosition = checkpointResponse.path("nativePosition").asLong() + 1;
            long expectedVersion = checkpointResponse.path("version").asLong();
            MediaPublicLifecycleEvent accepted = null;
            long acceptedPosition = -1;

            MediaLifecycleEventConsumer.Authorization authorization = new MediaLifecycleEventConsumer.Authorization() {
                @Override
                public boolean mayObserve(String consumerPrincipal, String tenantId, String redactedEventPrincipal) {
                    return f.principal.equals(consumerPrincipal) && f.tenant.equals(tenantId)
                            && expectedPrincipalRef.equals(redactedEventPrincipal);
                }

                @Override
                public boolean mayApplyProjection(MediaNativeLifecycleFeedContracts.Scope scope,
                        String subscriptionId, MediaPublicLifecycleEvent event) {
                    return fixtureProjectionScope(scope, f, projectionWorkspaceId)
                            && "media.lifecycle.v1".equals(subscriptionId)
                            && expectedPrincipalRef.equals(event.principalRef());
                }

                @Override
                public boolean mayReadTerminalJob(String consumerPrincipal, String tenantId, String redactedJobRef) {
                    return false;
                }
            };

            try (PostgresqlMediaLifecycleProjectionStore projection = new PostgresqlMediaLifecycleProjectionStore()) {
                MediaLifecycleEventConsumer consumer = new MediaLifecycleEventConsumer(
                        redactor, authorization, projection,
                        (consumerPrincipal, tenantId, redactedJobRef) -> java.util.Optional.empty());
                for (int delivered = 0; delivered < 100 && accepted == null; delivered++) {
                    HttpResponse<String> pulled = http(f, f.tenant, owner, "GET",
                            "/api/v1/lifecycle-events?limit=1", null);
                    assertThat(pulled.statusCode()).as(pulled.body()).isEqualTo(200);
                    JsonNode page = JSON.readTree(pulled.body());
                    assertThat(page.path("records")).hasSize(1);
                    assertThat(page.path("deliveryReceipt").asString()).isNotBlank();
                    long pageVersion = page.path("checkpointVersion").asLong();
                    assertThat(pageVersion).isEqualTo(expectedVersion);
                    JsonNode record = page.path("records").get(0);
                    Map<String, Object> publicPayload = JSON.convertValue(record.path("event"), Map.class);
                    MediaPublicLifecycleEvent event = MediaPublicLifecycleEvent.fromPayload(publicPayload);
                    assertThat(event.tenantRef()).isEqualTo(expectedTenantRef);
                    assertThat(event.principalRef()).isEqualTo(expectedPrincipalRef);
                    assertThat(event.terminalReadbackRequired())
                            .as("the accepted-event proof must stop before any terminal event")
                            .isFalse();
                    String aggregateDataField = switch (event.aggregateType()) {
                        case "upload" -> "uploadId";
                        case "artifact" -> "artifactId";
                        case "stream" -> "streamSessionId";
                        default -> "jobId";
                    };
                    assertThat(record.path("data").path(aggregateDataField).asString())
                            .isEqualTo(event.aggregateRef());
                    EventEnvelope<?> envelope = nativeEnvelope(event, f.tenant);
                    MediaLifecycleEventConsumer.Observation observation = consumer.consume(
                            projectionScope(f, projectionWorkspaceId), "media.lifecycle.v1", envelope);
                    assertThat(observation.disposition())
                            .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);
                    assertThat(observation.appendFinality())
                            .isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
                    assertThat(observation.terminalReadbackRequired()).isFalse();

                    HttpResponse<String> acknowledged = http(f, f.tenant, owner, "PUT",
                            "/api/v1/lifecycle-events/checkpoint",
                            JSON.writeValueAsString(Map.of("expectedVersion", pageVersion,
                                    "deliveryReceipt", page.path("deliveryReceipt").asString())));
                    assertThat(acknowledged.statusCode()).as(acknowledged.body()).isEqualTo(200);
                    JsonNode ack = JSON.readTree(acknowledged.body());
                    assertThat(ack.path("version").asLong()).isEqualTo(expectedVersion + 1);
                    assertThat(ack.path("nativePosition").asLong()).isEqualTo(expectedPosition);
                    expectedVersion++;

                    if ("media.job.accepted".equals(event.eventType().wireName())
                            && expectedAggregateRef.equals(event.aggregateRef())) {
                        accepted = event;
                        acceptedPosition = expectedPosition;
                    } else {
                        assertThat(event.eventType().wireName()).isNotIn(
                                "media.job.completed", "media.job.failed", "media.job.cancelled");
                    }
                    expectedPosition++;
                }
            }

            assertThat(accepted).as("the restarted native feed contains idC's accepted event").isNotNull();
            assertThat(accepted.aggregateRef()).isEqualTo(expectedAggregateRef);
            assertThat(accepted.terminalReadbackRequired()).isFalse();
            assertThat(acceptedPosition).isGreaterThan(0);
            assertProjectionReceipt(f, accepted);
            HttpResponse<String> finalCheckpoint = http(f, f.tenant, owner, "GET",
                    "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(finalCheckpoint.statusCode()).as(finalCheckpoint.body()).isEqualTo(200);
            JsonNode persisted = JSON.readTree(finalCheckpoint.body());
            assertThat(persisted.path("version").asLong()).isEqualTo(expectedVersion);
            assertThat(persisted.path("nativePosition").asLong()).isEqualTo(acceptedPosition);
        }
    }

    private static void consumeFailedLifecycleEventAfterRestart(
            Fixture f, String jobId, String requestId, JsonNode failedJob) throws Exception {
        String owner = lifecycleToken(f.tenant, f.principal);
        String projectionWorkspaceId = workspaceIdForJob(f, jobId);
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                f.environment.get("MEDIA_JOB_RESTART_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
        String aggregateRef = redactor.redact("aggregate", jobId);
        String tenantRef = redactor.redact("tenant", f.tenant);
        String principalRef = redactor.redact("principal", f.principal);
        String attemptId = MediaAttemptId.fromPersistedKey(f.tenant, jobId, 1);
        String attemptRef = redactor.redact("attempt", attemptId);

        try (AutoCloseable installed = TestAwsStateInstall.install(f.environment)) {
            HttpResponse<String> initialResponse = http(f, f.tenant, owner, "GET",
                    "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(initialResponse.statusCode()).as(initialResponse.body()).isEqualTo(200);
            JsonNode initial = JSON.readTree(initialResponse.body());
            assertThat(initial.path("version").asLong()).isZero();
            assertThat(initial.path("nativePosition").asLong()).isZero();

            HttpResponse<String> pageResponse = http(f, f.tenant, owner, "GET",
                    "/api/v1/lifecycle-events?limit=100", null);
            assertThat(pageResponse.statusCode()).as(pageResponse.body()).isEqualTo(200);
            JsonNode page = JSON.readTree(pageResponse.body());
            assertThat(page.path("records").size()).isGreaterThan(0);
            assertThat(page.path("deliveryReceipt").asString()).isNotBlank();
            assertThat(page.path("checkpointVersion").asLong()).isZero();

            java.util.concurrent.atomic.AtomicReference<JsonNode> readbackBody =
                    new java.util.concurrent.atomic.AtomicReference<>();
            MediaLifecycleEventConsumer.Authorization authorization = new MediaLifecycleEventConsumer.Authorization() {
                @Override
                public boolean mayObserve(String consumerPrincipal, String tenantId, String redactedEventPrincipal) {
                    return f.principal.equals(consumerPrincipal) && f.tenant.equals(tenantId)
                            && principalRef.equals(redactedEventPrincipal);
                }

                @Override
                public boolean mayApplyProjection(MediaNativeLifecycleFeedContracts.Scope scope,
                        String subscriptionId, MediaPublicLifecycleEvent event) {
                    return fixtureProjectionScope(scope, f, projectionWorkspaceId)
                            && "media.lifecycle.v1".equals(subscriptionId)
                            && principalRef.equals(event.principalRef());
                }

                @Override
                public boolean mayReadTerminalJob(String consumerPrincipal, String tenantId, String redactedJobRef) {
                    return f.principal.equals(consumerPrincipal) && f.tenant.equals(tenantId)
                            && aggregateRef.equals(redactedJobRef);
                }
            };
            try (PostgresqlMediaLifecycleProjectionStore projection = new PostgresqlMediaLifecycleProjectionStore()) {
                MediaLifecycleEventConsumer consumer = new MediaLifecycleEventConsumer(
                        redactor, authorization, projection, (consumerPrincipal, tenantId, redactedJobRef) -> {
                            if (!aggregateRef.equals(redactedJobRef)) return java.util.Optional.empty();
                            try {
                                HttpResponse<String> response = http(f, tenantId, owner, "GET",
                                        "/api/v1/jobs/by-lifecycle-ref/" + redactedJobRef, null);
                                assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                                JsonNode body = JSON.readTree(response.body());
                                readbackBody.set(body);
                                return java.util.Optional.of(new MediaLifecycleEventConsumer.TerminalJobSnapshot(
                                        LogicalJobStatus.valueOf(body.path("jobState").asString()),
                                        body.path("aggregateVersion").asLong()));
                            } catch (Exception failure) {
                                throw new IllegalStateException("authorized failed-job readback request failed", failure);
                            }
                        });

                MediaPublicLifecycleEvent accepted = null;
                MediaPublicLifecycleEvent failed = null;
                for (JsonNode record : page.path("records")) {
                    assertThat(record.path("recordVersion").asInt()).isEqualTo(1);
                    MediaPublicLifecycleEvent event = MediaPublicLifecycleEvent.fromPayload(
                            JSON.convertValue(record.path("event"), Map.class));
                    assertThat(event.tenantRef()).isEqualTo(tenantRef);
                    assertThat(event.principalRef()).isEqualTo(principalRef);
                    String dataAggregateField = switch (event.aggregateType()) {
                        case "upload" -> "uploadId";
                        case "artifact" -> "artifactId";
                        case "stream" -> "streamSessionId";
                        default -> "jobId";
                    };
                    assertThat(record.path("data").path(dataAggregateField).asString())
                            .isEqualTo(event.aggregateRef());
                    assertThat(record.toString()).doesNotContain(jobId, requestId, attemptId);

                    boolean targetJob = "job".equals(event.aggregateType())
                            && aggregateRef.equals(event.aggregateRef());
                    if (targetJob && "media.job.accepted".equals(event.eventType().wireName())) {
                        accepted = event;
                        assertThat(event.terminalReadbackRequired()).isFalse();
                    } else if (targetJob && "media.job.failed".equals(event.eventType().wireName())) {
                        failed = event;
                        assertThat(event.terminalReadbackRequired()).isTrue();
                        assertThat(record.path("data").path("jobId").asString()).isEqualTo(aggregateRef);
                        assertThat(record.path("data").path("attemptId").asString()).isEqualTo(attemptRef);
                        assertThat(record.path("data").path("jobState").asString()).isEqualTo("FAILED");
                        assertThat(record.path("data").path("failureCode").asString())
                                .isEqualTo(failedJob.path("failureCode").asString());
                        assertThat(event.aggregateVersion()).isEqualTo(failedJob.path("version").asLong());
                    } else {
                        assertThat(event.terminalReadbackRequired()).isFalse();
                        assertThat(event.eventType().wireName()).isNotEqualTo("media.job.failed");
                    }

                    MediaLifecycleEventConsumer.Observation observation = consumer.consume(
                            projectionScope(f, projectionWorkspaceId), "media.lifecycle.v1",
                            nativeEnvelope(event, f.tenant));
                    assertThat(observation.disposition())
                            .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);
                    assertThat(observation.appendFinality())
                            .isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
                    assertThat(observation.terminalReadbackRequired()).isEqualTo(event.terminalReadbackRequired());
                    if (targetJob && "media.job.failed".equals(event.eventType().wireName())) {
                        assertProjectionReceipt(f, event);
                    }
                }
                assertThat(accepted).as("the native feed contains this job's accepted event").isNotNull();
                assertThat(failed).as("the restarted native feed contains one failed event").isNotNull();
                assertThat(failed.correlationRef()).isEqualTo(accepted.correlationRef());
                assertThat(failed.aggregateVersion()).isGreaterThan(accepted.aggregateVersion());

                var terminalReadback = consumer.readTerminalJob(f.principal, f.tenant, jobId);
                assertThat(terminalReadback.disposition())
                        .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.TERMINAL_READBACK_CONFIRMED);
                assertThat(terminalReadback.terminalStatus()).isEqualTo(LogicalJobStatus.FAILED);
                assertThat(terminalReadback.version()).isEqualTo(failed.aggregateVersion());
                assertThat(readbackBody.get()).isNotNull();
                assertThat(readbackBody.get().path("authorityRef").asString()).isNotBlank();
                assertThat(readbackBody.get().path("aggregateRef").asString()).isEqualTo(aggregateRef);
                assertThat(readbackBody.get().path("jobState").asString()).isEqualTo("FAILED");
                assertThat(readbackBody.get().path("terminal").asBoolean()).isTrue();
                assertThat(readbackBody.get().toString()).doesNotContain(jobId, requestId, attemptId);
            }

            HttpResponse<String> ackResponse = http(f, f.tenant, owner, "PUT",
                    "/api/v1/lifecycle-events/checkpoint",
                    JSON.writeValueAsString(Map.of("expectedVersion", page.path("checkpointVersion").asLong(),
                            "deliveryReceipt", page.path("deliveryReceipt").asString())));
            assertThat(ackResponse.statusCode()).as(ackResponse.body()).isEqualTo(200);
            JsonNode acknowledged = JSON.readTree(ackResponse.body());
            assertThat(acknowledged.path("version").asLong()).isEqualTo(1);
            assertThat(acknowledged.path("nativePosition").asLong()).isGreaterThan(0);
            HttpResponse<String> finalResponse = http(f, f.tenant, owner, "GET",
                    "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(finalResponse.statusCode()).as(finalResponse.body()).isEqualTo(200);
            JsonNode finalCheckpoint = JSON.readTree(finalResponse.body());
            assertThat(finalCheckpoint.path("version").asLong()).isEqualTo(acknowledged.path("version").asLong());
            assertThat(finalCheckpoint.path("nativePosition").asLong())
                    .isEqualTo(acknowledged.path("nativePosition").asLong());
        }
    }

    private static void assertCompletedTranscodeNativeReadback(
            Fixture f, Path packedWork, String lifecycleOwner, String jobId, String requestId, JsonNode completedJob)
            throws Exception {
        CompletedTranscodeLifecycleReadback readback = assertCompletedTranscodeLifecycleAndTerminalReadback(
                f, lifecycleOwner, jobId, requestId, completedJob);
        assertInstalledSdkReadsCompletedTranscode(f, packedWork, lifecycleOwner, readback.aggregateRef(),
                readback.attemptRef(), readback.outputVersionAlias(), readback.outputVersionRef());
    }

    private static CompletedTranscodeLifecycleReadback assertCompletedTranscodeLifecycleAndTerminalReadback(
            Fixture f, String lifecycleOwner, String jobId, String requestId, JsonNode completedJob)
            throws Exception {
        JsonNode result = completedJob.path("result");
        JsonNode outputRefs = result.path("outputVersionRefs");
        assertThat(outputRefs).as("TRANSCODE has one committed artifact-version output").hasSize(1);
        String outputVersionRef = outputRefs.get(0).asString();
        assertThat(outputVersionRef).startsWith("media-artifact-version:v1:");

        JsonNode rawTranscodeResult = result.path("transcodeResult");
        assertThat(rawTranscodeResult.path("operationRef").asString()).isEqualTo("media.deliver.transcode");
        assertThat(rawTranscodeResult.path("artifactType").asString()).isEqualTo("DELIVERY_PACKAGE");
        assertThat(rawTranscodeResult.path("result").path("kind").asString()).isEqualTo("DELIVERY_PACKAGE");
        assertThat(rawTranscodeResult.path("result").path("artifactVersionRef").asString())
                .isEqualTo(outputVersionRef);

        String attemptId = MediaAttemptId.fromPersistedKey(f.tenant, jobId, 1);
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                f.environment.get("MEDIA_JOB_RESTART_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
        String aggregateRef = redactor.redact("aggregate", jobId);
        String attemptRef = redactor.redact("attempt", attemptId);
        String outputVersionAlias = redactor.redact("output-version", outputVersionRef);
        HttpResponse<String> pageResponse = http(f, f.tenant, lifecycleOwner, "GET",
                "/api/v1/lifecycle-events?limit=100", null);
        String health = http(f, f.tenant, lifecycleOwner, "GET", "/health", null).body();
        assertThat(pageResponse.statusCode()).as(pageResponse.body() + "\nhealth=" + health).isEqualTo(200);
        JsonNode page = JSON.readTree(pageResponse.body());
        assertThat(page.path("deliveryReceipt").asString()).isNotBlank();
        assertThat(page.path("records").isArray()).isTrue();

        JsonNode completedRecord = null;
        int matchingCompletionCount = 0;
        for (JsonNode record : page.path("records")) {
            assertThat(record.path("recordVersion").asInt()).isEqualTo(1);
            JsonNode eventPayload = record.path("event");
            MediaPublicLifecycleEvent event = MediaPublicLifecycleEvent.fromPayload(
                    JSON.convertValue(eventPayload, Map.class));
            if (!"media.job.completed".equals(event.eventType().wireName())
                    || !aggregateRef.equals(event.aggregateRef())) continue;

            matchingCompletionCount++;
            completedRecord = record;
            JsonNode data = record.path("data");
            assertThat(event.terminalReadbackRequired()).isTrue();
            assertThat(data.path("jobId").asString()).isEqualTo(aggregateRef);
            assertThat(data.path("attemptId").asString()).isEqualTo(attemptRef);
            assertThat(data.path("jobState").asString()).isEqualTo("COMPLETED");
            assertThat(data.path("outputVersionRefs")).hasSize(1);
            assertThat(data.path("outputVersionRefs").get(0).asString()).isEqualTo(outputVersionAlias);
            JsonNode transcodeResult = data.path("transcodeResult");
            assertThat(transcodeResult.path("operationRef").asString()).isEqualTo("media.deliver.transcode");
            assertThat(transcodeResult.path("artifactType").asString()).isEqualTo("DELIVERY_PACKAGE");
            assertThat(transcodeResult.path("result").path("kind").asString()).isEqualTo("DELIVERY_PACKAGE");
            assertThat(transcodeResult.path("result").path("artifactVersionRef").asString())
                    .isEqualTo(outputVersionAlias);
            assertThat(record.toString()).doesNotContain(jobId, requestId, attemptId, outputVersionRef);
        }
        assertThat(matchingCompletionCount).as("exactly one completed event for this job").isEqualTo(1);
        assertThat(completedRecord).isNotNull();

        HttpResponse<String> terminalResponse = http(f, f.tenant, lifecycleOwner, "GET",
                "/api/v1/jobs/by-lifecycle-ref/" + aggregateRef, null);
        assertThat(terminalResponse.statusCode()).as(terminalResponse.body()).isEqualTo(200);
        JsonNode terminal = JSON.readTree(terminalResponse.body());
        assertThat(terminal.path("authorityRef").asString()).isNotBlank();
        assertThat(terminal.path("aggregateRef").asString()).isEqualTo(aggregateRef);
        assertThat(terminal.path("jobState").asString()).isEqualTo("COMPLETED");
        assertThat(terminal.path("terminal").asBoolean()).isTrue();
        JsonNode terminalTranscodeResult = terminal.path("transcodeResult");
        assertThat(terminalTranscodeResult.path("operationRef").asString()).isEqualTo("media.deliver.transcode");
        assertThat(terminalTranscodeResult.path("artifactType").asString()).isEqualTo("DELIVERY_PACKAGE");
        assertThat(terminalTranscodeResult.path("result").path("kind").asString()).isEqualTo("DELIVERY_PACKAGE");
        assertThat(terminalTranscodeResult.path("result").path("artifactVersionRef").asString())
                .isEqualTo(outputVersionRef);
        assertThat(terminal.toString()).doesNotContain(jobId, requestId, attemptId);
        return new CompletedTranscodeLifecycleReadback(aggregateRef, attemptRef, outputVersionAlias, outputVersionRef,
                page.path("checkpointVersion").asLong(), page.path("deliveryReceipt").asString());
    }

    private static void acknowledgeCompletedTranscodeLifecycle(
            Fixture f, String lifecycleOwner, CompletedTranscodeLifecycleReadback lifecycle) throws Exception {
        assertThat(lifecycle.deliveryReceipt()).isNotBlank();
        Map<String, Object> request = Map.of(
                "expectedVersion", lifecycle.checkpointVersion(), "deliveryReceipt", lifecycle.deliveryReceipt());
        String body = JSON.writeValueAsString(request);
        HttpResponse<String> ackResponse = http(f, f.tenant, lifecycleOwner, "PUT",
                "/api/v1/lifecycle-events/checkpoint", body);
        assertThat(ackResponse.statusCode()).as(ackResponse.body()).isEqualTo(200);
        JsonNode committed = JSON.readTree(ackResponse.body());
        assertThat(committed.path("version").asLong()).isEqualTo(lifecycle.checkpointVersion() + 1);
        assertThat(committed.path("nativePosition").asLong()).isPositive();

        HttpResponse<String> replayResponse = http(f, f.tenant, lifecycleOwner, "PUT",
                "/api/v1/lifecycle-events/checkpoint", body);
        assertThat(replayResponse.statusCode()).as(replayResponse.body()).isEqualTo(200);
        JsonNode replay = JSON.readTree(replayResponse.body());
        assertThat(replay.path("version").asLong()).isEqualTo(committed.path("version").asLong());
        assertThat(replay.path("nativePosition").asLong()).isEqualTo(committed.path("nativePosition").asLong());

        HttpResponse<String> checkpointResponse = http(f, f.tenant, lifecycleOwner, "GET",
                "/api/v1/lifecycle-events/checkpoint", null);
        assertThat(checkpointResponse.statusCode()).as(checkpointResponse.body()).isEqualTo(200);
        JsonNode checkpoint = JSON.readTree(checkpointResponse.body());
        assertThat(checkpoint.path("version").asLong()).isEqualTo(committed.path("version").asLong());
        assertThat(checkpoint.path("nativePosition").asLong()).isEqualTo(committed.path("nativePosition").asLong());
        HttpResponse<String> emptyFeed = http(f, f.tenant, lifecycleOwner, "GET",
                "/api/v1/lifecycle-events?limit=100", null);
        assertThat(emptyFeed.statusCode()).as(emptyFeed.body()).isEqualTo(200);
        assertThat(JSON.readTree(emptyFeed.body()).path("records").isEmpty()).isTrue();
    }

    private static void assertInstalledSdkReadsCompletedTranscode(
            Fixture f, Path packedWork, String token, String aggregateRef, String attemptRef,
            String outputAlias, String outputVersionRef) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("node", "--input-type=module", "--eval", """
                import assert from 'node:assert/strict';
                import { writeFile } from 'node:fs/promises';
                import { createMediaCanonicalClient } from '@audio-video/client/canonical-operations';

                const [baseUrl, tenantId, principal, aggregateRef, attemptRef, outputAlias, outputVersionRef, statePath]
                  = process.argv.slice(1);
                const checkpointPath = '/api/v1/lifecycle-events/checkpoint';
                const writes = [];
                let committed;
                const client = createMediaCanonicalClient({
                  baseUrl, tenantId, defaultHeaders: { 'X-Principal-ID': principal },
                  getAccessToken: () => process.env.MEDIA_LIVE_LIFECYCLE_TOKEN,
                  fetchImpl: async (input, init) => {
                    if (init?.method !== 'PUT' || new URL(input).pathname !== checkpointPath) return fetch(input, init);
                    writes.push(String(init.body));
                    const response = await fetch(input, init);
                    if (writes.length !== 1 || response.status !== 200) return response;
                    committed = await response.json();
                    throw new TypeError('Test transport lost the committed checkpoint response');
                  },
                });
                const checkpointPosition = ({consumerGroup, version, nativePosition}) =>
                  ({consumerGroup, version, nativePosition});
                const before = await client.getLifecycleCheckpoint();
                assert.ok(before.authorityRef);
                const page = await client.listLifecycleEvents({ limit: 100 });
                assert.equal(page.checkpointVersion, before.version);
                assert.ok(page.deliveryReceipt);
                const matching = page.records.filter(({event}) =>
                  event.aggregateRef === aggregateRef && event.eventType === 'media.job.completed');
                assert.equal(matching.length, 1);
                const [{event, data}] = matching;
                assert.equal(event.terminalReadbackRequired, true);
                assert.equal(data.attemptId, attemptRef);
                assert.deepEqual(data.outputVersionRefs, [outputAlias]);
                const result = artifactVersionRef => ({
                  operationRef: 'media.deliver.transcode',
                  artifactType: 'DELIVERY_PACKAGE',
                  result: { kind: 'DELIVERY_PACKAGE', artifactVersionRef },
                });
                assert.deepEqual(data.transcodeResult, result(outputAlias));

                const terminal = await client.getJobByLifecycleRef(event.aggregateRef);
                assert.equal(terminal.aggregateRef, event.aggregateRef);
                assert.equal(terminal.aggregateVersion, event.aggregateVersion);
                assert.equal(terminal.jobState, 'COMPLETED');
                assert.equal(terminal.terminal, true);
                assert.deepEqual(terminal.transcodeResult, result(outputVersionRef));
                const unchanged = await client.getLifecycleCheckpoint();
                assert.ok(unchanged.authorityRef);
                assert.deepEqual(checkpointPosition(unchanged), checkpointPosition(before));

                const ack = Object.freeze({
                  expectedVersion: page.checkpointVersion, deliveryReceipt: page.deliveryReceipt,
                });
                await assert.rejects(client.acknowledgeLifecycleEvents(ack), {
                  name: 'MediaOperationAmbiguousError', path: checkpointPath,
                });
                assert.equal(writes.length, 1);
                assert.ok(committed, 'the real server committed the lost ACK');
                assert.equal(committed.version, before.version + 1);
                assert.ok(committed.nativePosition > before.nativePosition);
                assert.ok(committed.cursor);
                const reopened = await client.getLifecycleCheckpoint();
                assert.ok(reopened.authorityRef);
                assert.equal(writes.length, 1);
                assert.deepEqual(checkpointPosition(reopened), checkpointPosition(committed));
                await writeFile(statePath, JSON.stringify({
                  ackBody: writes[0], group: reopened.consumerGroup, version: reopened.version,
                  position: reopened.nativePosition,
                }), { flag: 'wx', mode: 0o600 });
                """, "http://127.0.0.1:" + f.port, f.tenant, f.principal, aggregateRef, attemptRef,
                outputAlias, outputVersionRef, packedWork.resolve("lifecycle-ack-replay.json").toString());
        runInstalledLifecycleSdk(packedWork, token, builder);
    }

    private static void assertInstalledSdkReplaysCheckpoint(Fixture f, Path packedWork, String token) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("node", "--input-type=module", "--eval", """
                import assert from 'node:assert/strict';
                import { readFile } from 'node:fs/promises';
                import { createMediaCanonicalClient } from '@audio-video/client/canonical-operations';

                const [baseUrl, tenantId, principal, statePath] = process.argv.slice(1);
                const {ackBody, group, version, position} = JSON.parse(await readFile(statePath, 'utf8'));
                let writes = 0;
                const client = createMediaCanonicalClient({
                  baseUrl, tenantId, defaultHeaders: { 'X-Principal-ID': principal },
                  getAccessToken: () => process.env.MEDIA_LIVE_LIFECYCLE_TOKEN,
                  fetchImpl: async (input, init) => {
                    if (init?.method === 'PUT') {
                      writes++;
                      assert.ok(init.body === ackBody, 'restart replay must send the same ACK body');
                    }
                    return fetch(input, init);
                  },
                });
                const before = await client.getLifecycleCheckpoint();
                assert.equal(writes, 0);
                assert.equal(before.consumerGroup, group);
                assert.equal(before.version, version);
                assert.equal(before.nativePosition, position);
                const replayed = await client.acknowledgeLifecycleEvents(JSON.parse(ackBody));
                assert.equal(writes, 1);
                assert.equal(replayed.consumerGroup, group);
                assert.equal(replayed.version, version);
                assert.equal(replayed.nativePosition, position);
                assert.ok(replayed.cursor);
                """, "http://127.0.0.1:" + f.port, f.tenant, f.principal,
                packedWork.resolve("lifecycle-ack-replay.json").toString());
        runInstalledLifecycleSdk(packedWork, token, builder);
    }

    private static void runInstalledLifecycleSdk(Path packedWork, String token, ProcessBuilder builder) throws Exception {
        Path output = Files.createTempFile("media-installed-terminal-sdk-", ".log");
        Process process = null;
        try {
            builder.directory(packedWork.resolve("packed-cli/consumer").toFile())
                    .redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().put("MEDIA_LIVE_LIFECYCLE_TOKEN", token);
            process = builder.start();
            assertThat(process.waitFor(25, TimeUnit.SECONDS)).as("installed lifecycle SDK terminal readback").isTrue();
            String diagnostics = Files.readString(output);
            assertThat(diagnostics).doesNotContain(token);
            assertThat(process.exitValue()).as(diagnostics).isZero();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            Files.deleteIfExists(output);
        }
    }

    private static ConsumedTerminalLifecycle consumeCancellationLifecycleEventsAfterRestart(
            Fixture f, String jobId, String cancellationRequestId, String lifecycleOwner) throws Exception {
        String projectionWorkspaceId = workspaceIdForJob(f, jobId);
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                f.environment.get("MEDIA_JOB_RESTART_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
        String expectedAggregateRef = redactor.redact("aggregate", jobId);
        String expectedTenantRef = redactor.redact("tenant", f.tenant);
        String expectedPrincipalRef = redactor.redact("principal", f.principal);
        String expectedCancellationRef = redactor.redact("cancellation-request", cancellationRequestId);
        String expectedAttemptRef = redactor.redact("attempt", MediaAttemptId.fromPersistedKey(f.tenant, jobId, 1));
        String cancellationEventIdentity = "media.job.cancel_requested:" + f.tenant + ":" + jobId + ":"
                + cancellationRequestId;
        String cancellationEventId = "media:media.job.cancel_requested:"
                + UUID.nameUUIDFromBytes(cancellationEventIdentity.getBytes(StandardCharsets.UTF_8));

        try (AutoCloseable installed = TestAwsStateInstall.install(f.environment)) {
            HttpResponse<String> initialCheckpoint = http(f, f.tenant, lifecycleOwner, "GET",
                    "/api/v1/lifecycle-events/checkpoint", null);
            assertThat(initialCheckpoint.statusCode()).as(initialCheckpoint.body()).isEqualTo(200);
            JsonNode initial = JSON.readTree(initialCheckpoint.body());
            assertThat(initial.path("version").asLong()).isZero();
            assertThat(initial.path("nativePosition").asLong()).isZero();
            long expectedPosition = 1;
            long expectedVersion = 0;
            MediaPublicLifecycleEvent cancellationRequested = null;
            MediaPublicLifecycleEvent cancelled = null;
            java.util.concurrent.atomic.AtomicReference<JsonNode> terminalReadbackBody =
                    new java.util.concurrent.atomic.AtomicReference<>();

            MediaLifecycleEventConsumer.Authorization authorization = new MediaLifecycleEventConsumer.Authorization() {
                @Override
                public boolean mayObserve(String consumerPrincipal, String tenantId, String redactedEventPrincipal) {
                    return f.principal.equals(consumerPrincipal) && f.tenant.equals(tenantId)
                            && expectedPrincipalRef.equals(redactedEventPrincipal);
                }

                @Override
                public boolean mayApplyProjection(MediaNativeLifecycleFeedContracts.Scope scope,
                        String subscriptionId, MediaPublicLifecycleEvent event) {
                    return fixtureProjectionScope(scope, f, projectionWorkspaceId)
                            && "media.lifecycle.v1".equals(subscriptionId)
                            && expectedPrincipalRef.equals(event.principalRef());
                }

                @Override
                public boolean mayReadTerminalJob(String consumerPrincipal, String tenantId, String redactedJobRef) {
                    return f.principal.equals(consumerPrincipal) && f.tenant.equals(tenantId)
                            && expectedAggregateRef.equals(redactedJobRef);
                }
            };

            try (PostgresqlMediaLifecycleProjectionStore projection = new PostgresqlMediaLifecycleProjectionStore()) {
                MediaLifecycleEventConsumer consumer = new MediaLifecycleEventConsumer(
                        redactor, authorization, projection, (consumerPrincipal, tenantId, redactedJobRef) -> {
                            if (!expectedAggregateRef.equals(redactedJobRef)) return java.util.Optional.empty();
                            try {
                                HttpResponse<String> response = http(f, tenantId, lifecycleOwner, "GET",
                                        "/api/v1/jobs/by-lifecycle-ref/" + redactedJobRef, null);
                                assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                                JsonNode body = JSON.readTree(response.body());
                                terminalReadbackBody.set(body);
                                return java.util.Optional.of(new MediaLifecycleEventConsumer.TerminalJobSnapshot(
                                        LogicalJobStatus.valueOf(body.path("jobState").asString()),
                                        body.path("aggregateVersion").asLong()));
                            } catch (Exception failure) {
                                throw new IllegalStateException("authorized terminal readback request failed", failure);
                            }
                        });

                for (int delivered = 0; delivered < 20 && cancelled == null; delivered++) {
                    HttpResponse<String> pulled = http(f, f.tenant, lifecycleOwner, "GET",
                            "/api/v1/lifecycle-events?limit=1", null);
                    assertThat(pulled.statusCode()).as(pulled.body()).isEqualTo(200);
                    JsonNode page = JSON.readTree(pulled.body());
                    assertThat(page.path("records")).hasSize(1);
                    assertThat(page.path("deliveryReceipt").asString()).isNotBlank();
                    long pageVersion = page.path("checkpointVersion").asLong();
                    assertThat(pageVersion).isEqualTo(expectedVersion);
                    JsonNode record = page.path("records").get(0);
                    MediaPublicLifecycleEvent event = MediaPublicLifecycleEvent.fromPayload(
                            JSON.convertValue(record.path("event"), Map.class));
                    assertThat(event.tenantRef()).isEqualTo(expectedTenantRef);
                    assertThat(event.principalRef()).isEqualTo(expectedPrincipalRef);
                    if ("job".equals(event.aggregateType())) {
                        assertThat(event.aggregateRef()).isEqualTo(expectedAggregateRef);
                    }
                    assertThat(record.toString()).doesNotContain(jobId).doesNotContain(cancellationRequestId);

                    String aggregateDataField = switch (event.aggregateType()) {
                        case "upload" -> "uploadId";
                        case "artifact" -> "artifactId";
                        case "stream" -> "streamSessionId";
                        default -> "jobId";
                    };
                    assertThat(record.path("data").path(aggregateDataField).asString())
                            .isEqualTo(event.aggregateRef());
                    if ("media.job.cancel_requested".equals(event.eventType().wireName())) {
                        cancellationRequested = event;
                        assertThat(record.path("data").path("cancellationRequestId").asString())
                                .isEqualTo(expectedCancellationRef);
                        assertThat(event.terminalReadbackRequired()).isFalse();
                    } else if ("media.job.cancelled".equals(event.eventType().wireName())) {
                        cancelled = event;
                        assertThat(record.path("data").path("attemptId").asString()).isEqualTo(expectedAttemptRef);
                        assertThat(record.path("data").path("cancellationDisposition").asString())
                                .isEqualTo("CONFIRMED_CANCELLED");
                        assertThat(event.terminalReadbackRequired()).isTrue();
                        assertThat(event.causationRef()).isEqualTo(redactor.redact("causation", cancellationEventId));
                    }

                    EventEnvelope<?> envelope = nativeEnvelope(event, f.tenant);
                    MediaLifecycleEventConsumer.Observation observation = consumer.consume(
                            projectionScope(f, projectionWorkspaceId), "media.lifecycle.v1", envelope);
                    assertThat(observation.appendFinality())
                            .isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
                    assertThat(observation.disposition())
                            .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.APPLIED);
                    assertThat(observation.terminalReadbackRequired()).isEqualTo(event.terminalReadbackRequired());
                    if ("media.job.cancelled".equals(event.eventType().wireName())) {
                        var replay = consumer.consume(
                                projectionScope(f, projectionWorkspaceId), "media.lifecycle.v1", envelope);
                        assertThat(replay.disposition())
                                .isEqualTo(MediaLifecycleEventConsumer.ProjectionDisposition.DUPLICATE);
                        assertThat(replay.appendFinality())
                                .isEqualTo(MediaPublicLifecycleEvent.AppendFinality.NON_FINAL_APPEND);
                    }
                    assertProjectionReceipt(f, event);

                    String receipt = page.path("deliveryReceipt").asString();
                    HttpResponse<String> acknowledged = http(f, f.tenant, lifecycleOwner, "PUT",
                            "/api/v1/lifecycle-events/checkpoint",
                            JSON.writeValueAsString(Map.of(
                                    "expectedVersion", pageVersion,
                                    "deliveryReceipt", receipt)));
                    assertThat(acknowledged.statusCode()).as(acknowledged.body()).isEqualTo(200);
                    JsonNode ack = JSON.readTree(acknowledged.body());
                    assertThat(ack.path("version").asLong()).isEqualTo(expectedVersion + 1);
                    assertThat(ack.path("nativePosition").asLong()).isEqualTo(expectedPosition);
                    if ("media.job.cancelled".equals(event.eventType().wireName())) {
                        HttpResponse<String> replayedAck = http(f, f.tenant, lifecycleOwner, "PUT",
                                "/api/v1/lifecycle-events/checkpoint",
                                JSON.writeValueAsString(Map.of(
                                        "expectedVersion", pageVersion,
                                        "deliveryReceipt", receipt)));
                        assertThat(replayedAck.statusCode()).as(replayedAck.body()).isEqualTo(200);
                        JsonNode replayed = JSON.readTree(replayedAck.body());
                        assertThat(replayed.path("version").asLong()).isEqualTo(ack.path("version").asLong());
                        assertThat(replayed.path("nativePosition").asLong())
                                .isEqualTo(ack.path("nativePosition").asLong());
                    }
                    expectedVersion++;
                    expectedPosition++;
                }
                assertThat(cancellationRequested).as("native feed contains the persisted cancellation request").isNotNull();
                assertThat(cancelled).as("native feed contains provider-confirmed terminal cancellation").isNotNull();
                assertThat(cancellationRequested.aggregateRef()).isEqualTo(expectedAggregateRef);
                assertThat(cancelled.aggregateRef()).isEqualTo(expectedAggregateRef);
                assertThat(cancelled.aggregateVersion()).isGreaterThan(cancellationRequested.aggregateVersion());
                assertThat(cancelled.correlationRef()).isEqualTo(cancellationRequested.correlationRef());

                var terminalReadback = consumer.readTerminalJob(f.principal, f.tenant, jobId);
                assertThat(terminalReadback.disposition())
                        .isEqualTo(MediaLifecycleEventConsumer.TerminalReadbackDisposition.TERMINAL_READBACK_CONFIRMED);
                assertThat(terminalReadback.terminalStatus()).isEqualTo(LogicalJobStatus.CANCELLED);
                assertThat(terminalReadback.version()).isEqualTo(cancelled.aggregateVersion());
                assertThat(terminalReadbackBody.get()).isNotNull();
                assertThat(terminalReadbackBody.get().path("authorityRef").asString()).isNotBlank();
                assertThat(terminalReadbackBody.get().path("aggregateRef").asString()).isEqualTo(expectedAggregateRef);
                assertThat(terminalReadbackBody.get().path("jobState").asString()).isEqualTo("CANCELLED");
                assertThat(terminalReadbackBody.get().path("terminal").asBoolean()).isTrue();
                assertThat(terminalReadbackBody.get().toString()).doesNotContain(jobId);

                HttpResponse<String> finalCheckpoint = http(f, f.tenant, lifecycleOwner, "GET",
                        "/api/v1/lifecycle-events/checkpoint", null);
                assertThat(finalCheckpoint.statusCode()).as(finalCheckpoint.body()).isEqualTo(200);
                JsonNode finalState = JSON.readTree(finalCheckpoint.body());
                assertThat(finalState.path("version").asLong()).isEqualTo(expectedVersion);
                assertThat(finalState.path("nativePosition").asLong()).isEqualTo(expectedPosition - 1);
                return new ConsumedTerminalLifecycle(expectedVersion, expectedPosition - 1);
            }
        }
    }

    private static EventEnvelope<?> nativeEnvelope(MediaPublicLifecycleEvent event, String trustedTenantId) {
        return new EventEnvelope<>(SimpleEventId.of(event.eventRef()), event.toPayload(),
                event.occurredAt().toEpochMilli(), MediaLifecycleEventConsumer.TOPIC,
                event.eventType().wireName(), MediaPublicLifecycleEvent.SCHEMA_VERSION,
                "media-runtime", trustedTenantId, event.correlationRef(), MediaPublicLifecycleEvent.SCHEMA_URI,
                event.aggregateRef(), event.eventRef(), Map.of(), "application/json");
    }

    private static void assertProjectionReceipt(Fixture f, MediaPublicLifecycleEvent event) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement receipts = connection.prepareStatement(
                     "SELECT aggregate_type,aggregate_ref,aggregate_version FROM media_lifecycle_projection_receipts "
                             + "WHERE tenant_id=? AND event_ref=?")) {
            receipts.setString(1, f.tenant);
            receipts.setString(2, event.eventRef());
            try (var rows = receipts.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("aggregate_type")).isEqualTo(event.aggregateType());
                assertThat(rows.getString("aggregate_ref")).isEqualTo(event.aggregateRef());
                assertThat(rows.getLong("aggregate_version")).isEqualTo(event.aggregateVersion());
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static Source upload(Fixture f, String token, int seed) throws Exception {
        return upload(f, token, seed, "job-restart-" + f.run + "-" + seed);
    }

    private static Source upload(Fixture f, String token, int seed, String idempotencyKey) throws Exception {
        byte[] wav = sineWav(seed);
        String digest = sha256(wav);
        String body = """
                {"tenantId":"%s","principalId":"%s","fileName":"tone-%d.wav","contentType":"audio/wav",
                 "expectedSizeBytes":%d,"expectedSha256":"%s","classification":"CONFIDENTIAL","retention":"P30D",
                 "metadata":{"sourceClockId":"fixture-clock","sourceClockMappingEvidenceRef":"fixture-clock-evidence",
                 "sourceClockTicksPerSecond":16000,"sourceDurationTicks":16000}}
                """.formatted(f.tenant, f.principal, seed, wav.length, digest);
        HttpRequest begin = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port + "/api/v1/artifacts/uploads"))
                .header("X-Tenant-Id", f.tenant).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> started = HttpClient.newHttpClient().send(begin, HttpResponse.BodyHandlers.ofString());
        assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
        String uploadId = JSON.readTree(started.body()).path("uploadId").asString();
        HttpRequest chunk = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + f.port
                        + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0"))
                .header("X-Tenant-Id", f.tenant).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(wav)).build();
        HttpResponse<String> ack = HttpClient.newHttpClient().send(chunk, HttpResponse.BodyHandlers.ofString());
        assertThat(ack.statusCode()).as(ack.body()).isEqualTo(200);
        HttpResponse<String> done = http(f, f.tenant, token, "POST", "/api/v1/artifacts/uploads/" + uploadId + "/complete", "");
        assertThat(done.statusCode()).as(done.body()).isEqualTo(201);
        String artifactId = JSON.readTree(done.body()).path("artifactId").asString();
        var stored = MediaDevLiveFixtures.storedArtifact(POSTGRES, f.tenant, f.principal, artifactId);
        assertThat(stored.versionId()).isNotBlank().isNotEqualTo(digest).isNotEqualTo("sha256:" + digest);
        assertThat(stored.sha256()).isEqualTo(digest);
        return new Source(artifactId, stored.versionId(), digest, wav);
    }

    private static JsonNode submit(Fixture f, String token, Source source, String requestId,
                                   Map<String, Object> parameters) throws Exception {
        HttpResponse<String> response = submitRaw(f, token, source, requestId,
                parameters.isEmpty() ? "{\"container\":\"flac\",\"sampleRateHz\":8000,\"channels\":1}"
                        : JSON.writeValueAsString(parameters));
        assertThat(response.statusCode()).as(response.body()).isIn(200, 202);
        return JSON.readTree(response.body());
    }

    private static JsonNode submitWithProvider(
            Fixture f, String token, Source source, String requestId, String providerHint) throws Exception {
        HttpResponse<String> response = submitRaw(f, token, source, requestId,
                "{\"container\":\"flac\",\"sampleRateHz\":8000,\"channels\":1}", providerHint);
        assertThat(response.statusCode()).as(response.body()).isIn(200, 202);
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> submitRaw(Fixture f, String token, Source source, String requestId,
                                                  String parametersJson) throws Exception {
        return submitRaw(f, token, source, requestId, parametersJson, PROVIDER);
    }

    private static HttpResponse<String> submitRaw(Fixture f, String token, Source source, String requestId,
                                                  String parametersJson, String providerHint) throws Exception {
        return http(f, f.tenant, token, "POST", "/api/v1/jobs",
                jobSubmission(f, source, requestId, parametersJson, providerHint).toString());
    }

    private static ObjectNode jobSubmission(
            Fixture f, Source source, String requestId, String parametersJson, String providerHint) throws Exception {
        return JSON.createObjectNode()
                .put("requestId", requestId)
                .put("tenantId", f.tenant)
                .put("principalId", f.principal)
                .put("correlationId", "corr-" + requestId)
                .put("artifactId", source.artifactId())
                .put("expectedArtifactVersion", source.legacyJobVersion())
                .put("jobType", "TRANSCODE")
                .put("providerHint", providerHint)
                .set("parameters", JSON.readTree(parametersJson));
    }

    private static JsonNode get(Fixture f, String token, String jobId) throws Exception {
        HttpResponse<String> response = http(f, f.tenant, token, "GET", "/api/v1/jobs/" + jobId, null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static JsonNode awaitStatus(Fixture f, String token, String jobId, String status, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        JsonNode job = null;
        while (System.nanoTime() < deadline) {
            job = get(f, token, jobId);
            if (status.equals(job.path("status").asString())) return job;
            Thread.sleep(200);
        }
        throw new AssertionError("job " + jobId + " did not reach " + status + ": " + job);
    }

    private static JsonNode awaitTerminal(Fixture f, String token, String jobId, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        JsonNode job = null;
        while (System.nanoTime() < deadline) {
            job = get(f, token, jobId);
            if (List.of("COMPLETED", "FAILED", "CANCELLED", "OUTCOME_UNKNOWN").contains(job.path("status").asString())) return job;
            Thread.sleep(1000);
        }
        throw new AssertionError("job " + jobId + " did not reach a final state: " + job);
    }

    private static JsonNode awaitCanonicalTerminal(Fixture f, String token, String jobId, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        JsonNode job = null;
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = http(f, f.tenant, token, "GET", "/api/v2/jobs/" + jobId, null);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            JsonNode observation = JSON.readTree(response.body());
            job = observation.path("job").isObject() ? observation.path("job") : observation;
            String status = job.path("status").asString();
            if ("COMPLETED".equals(status) || "FAILED".equals(status) || "OUTCOME_UNKNOWN".equals(status)) {
                return job;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("canonical transcode " + jobId + " did not reach a final state: " + job);
    }

    private static Map<String, Object> canonicalTranscodeRequest(Source source, String requestId) {
        return canonicalTranscodeRequest(source, requestId, false);
    }

    private static Map<String, Object> canonicalTranscodeRequest(Source source, String requestId, boolean bindSourceRef) {
        String sourceRef = new MediaArtifactVersionReference(source.artifactId(), source.versionId()).canonicalRef();
        Map<String, Object> sourcePayload = bindSourceRef
                ? Map.of("kind", "accepted-media-artifact", "artifactId", source.artifactId(),
                        "versionId", source.versionId(), "sourceRef", sourceRef)
                : Map.of("kind", "accepted-media-artifact", "artifactId", source.artifactId(),
                        "versionId", source.versionId());
        return Map.ofEntries(
                Map.entry("operationRef", "media.operation.job.submit.v1"), Map.entry("operationVersion", 1),
                Map.entry("capabilityRef", "media.deliver.transcode"),
                Map.entry("targetOperationRef", "media.operation.capability.media-deliver-transcode"),
                Map.entry("targetOperationVersion", 1), Map.entry("requestId", requestId),
                Map.entry("typedInputs", List.of(
                        Map.of("artifactType", "accepted-media-artifact-or-composition",
                                "payload", sourcePayload),
                        Map.of("artifactType", "requested-delivery-profile-and-destination",
                                "payload", Map.of("profileId", "media.dev.transcode.flac-8khz-mono",
                                        "profileVersion", "1")))),
                Map.entry("parameters", Map.of(
                        "destinationRef", "delivery-destination:media.dev.private-artifact-registration:1",
                        "deliveryProfileRef", "delivery-profile:media.dev.transcode.flac-8khz-mono:1",
                        "expectedSourceVersionRefs", List.of(sourceRef))),
                Map.entry("profile", Map.of("profileRef", "codec@v1", "profileVersion", "v1",
                        "profileVersionRef", "codec@v1", "configurationDigest", "sha256:" + "a".repeat(64))),
                Map.entry("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of())),
                Map.entry("deadline", Map.of("maximumDurationMs", 20_000)),
                Map.entry("resourceBudget", Map.of("maximumInputBytes", 1_048_576,
                        "maximumOutputBytes", 1_048_576, "maximumAttempts", 1, "maximumCostUnits", 1)),
                Map.entry("purpose", "delivery"), Map.entry("purposeRef", "delivery-purpose@v1"));
    }

    private static JsonNode cancel(Fixture f, String token, String jobId, String requestId) throws Exception {
        HttpResponse<String> response = http(f, f.tenant, token, "POST", "/dev/v1/jobs/" + jobId + "/cancel",
                "{\"requestId\":\"" + requestId + "\"}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static Path opDir(Fixture f, String jobId) throws Exception {
        return f.spool.resolve(sha256(("local-ffmpeg-transcode:" + jobId + ":1").getBytes(StandardCharsets.UTF_8)).substring(0, 40));
    }

    private static String tag(String phase, Source source) { return phase + "-" + source.sha256().substring(0, 16); }

    private static void hold(Fixture f, String phase, Source source) throws Exception {
        Files.writeString(f.gate.resolve("hold-" + tag(phase, source)), "hold");
    }

    private static void release(Fixture f, String phase, Source source) throws Exception {
        Files.deleteIfExists(f.gate.resolve("hold-" + tag(phase, source)));
    }

    private static void awaitReached(Fixture f, String phase, Source source) throws Exception {
        Path reached = f.gate.resolve("reached-" + tag(phase, source));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!Files.exists(reached)) {
            assertThat(System.nanoTime()).as("fault gate " + phase + " was never reached").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    private static void clearGate(Fixture f) throws Exception {
        try (Stream<Path> files = Files.list(f.gate)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (name.startsWith("hold-") || name.startsWith("reached-")) Files.deleteIfExists(file);
            }
        }
    }

    private static List<String> attemptStates(Fixture f, String jobId) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT state FROM media_processing_attempts WHERE tenant_id=? AND job_id=? ORDER BY attempt_number")) {
            statement.setString(1, f.tenant);
            statement.setString(2, jobId);
            List<String> states = new ArrayList<>();
            try (var rows = statement.executeQuery()) { while (rows.next()) states.add(rows.getString(1)); }
            return states;
        }
    }

    /** The committed output is a real FLAC: fully decodable, with the requested rate and channels, and its digest matches. */
    private static void assertDecodedOutput(Fixture f, String jobId, JsonNode job, Source source) throws Exception {
        assertDecodedOutput(f, jobId, job, source, 8_000);
    }

    private static void assertDecodedOutput(Fixture f, String jobId, JsonNode job, Source source,
                                            int expectedSampleRateHz) throws Exception {
        Path out = opDir(f, jobId).resolve("out.bin");
        assertThat(out).isRegularFile();
        byte[] bytes = Files.readAllBytes(out);
        JsonNode result = job.path("result");
        assertThat(job.path("status").asString()).isEqualTo("COMPLETED");
        assertThat(result.path("outputSha256").asString()).isEqualTo(sha256(bytes));
        assertThat(result.path("outputBytes").asLong()).isEqualTo(bytes.length);
        assertThat(result.path("sourceSha256").asString()).isEqualTo(source.sha256());
        assertThat(result.path("outputContentType").asString()).isEqualTo("audio/flac");
        assertThat(new String(bytes, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("fLaC");
        String ffprobe = System.getenv().getOrDefault("MEDIA_FFPROBE", "/usr/bin/ffprobe");
        String ffmpeg = System.getenv().getOrDefault("MEDIA_FFMPEG", "/usr/bin/ffmpeg");
        Process probe = new ProcessBuilder(ffprobe, "-v", "error", "-select_streams", "a:0",
                "-show_entries", "stream=codec_name,sample_rate,channels,duration", "-of", "json", out.toString())
                .redirectErrorStream(true).start();
        String probeJson = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(probe.waitFor(30, TimeUnit.SECONDS)).isTrue();
        JsonNode stream = JSON.readTree(probeJson).path("streams").path(0);
        assertThat(stream.path("codec_name").asString()).isEqualTo("flac");
        assertThat(stream.path("sample_rate").asString()).isEqualTo(Integer.toString(expectedSampleRateHz));
        assertThat(stream.path("channels").asInt()).isEqualTo(1);
        double sourceDuration = wavDurationSeconds(source.bytes());
        assertThat(Double.parseDouble(stream.path("duration").asString()))
                .isBetween(sourceDuration - 0.05, sourceDuration + 0.05);
        Process decode = new ProcessBuilder(ffmpeg, "-v", "error", "-i", out.toString(), "-f", "null", "-")
                .redirectErrorStream(true).start();
        String decodeOutput = new String(decode.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(decode.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(decode.exitValue()).as(decodeOutput).isZero();
        assertThat(decodeOutput).isBlank();
    }

    private static double wavDurationSeconds(byte[] wav) {
        if (wav.length < 44 || !"RIFF".equals(new String(wav, 0, 4, StandardCharsets.US_ASCII))
                || !"WAVE".equals(new String(wav, 8, 4, StandardCharsets.US_ASCII))) {
            throw new AssertionError("source owner artifact is not a RIFF/WAVE file");
        }
        long byteRate = Integer.toUnsignedLong(littleEndianInt(wav, 28));
        for (int offset = 12; offset + 8 <= wav.length;) {
            int chunkLength = littleEndianInt(wav, offset + 4);
            if (chunkLength < 0 || offset + 8L + chunkLength > wav.length) {
                throw new AssertionError("source owner WAV has an invalid chunk length");
            }
            if ("data".equals(new String(wav, offset, 4, StandardCharsets.US_ASCII))) {
                if (byteRate <= 0) throw new AssertionError("source owner WAV has an invalid byte rate");
                return chunkLength / (double) byteRate;
            }
            offset += 8 + chunkLength + (chunkLength & 1);
        }
        throw new AssertionError("source owner WAV has no data chunk");
    }

    private static int littleEndianInt(byte[] bytes, int offset) {
        return Byte.toUnsignedInt(bytes[offset])
                | Byte.toUnsignedInt(bytes[offset + 1]) << 8
                | Byte.toUnsignedInt(bytes[offset + 2]) << 16
                | Byte.toUnsignedInt(bytes[offset + 3]) << 24;
    }

    private static int indexContaining(List<String> items, String text) {
        for (int index = 0; index < items.size(); index++) if (items.get(index).contains(text)) return index;
        return -1;
    }

    private static Process startBrowser(Fixture f, String oidcIssuer) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("node", "apps/media-experience-explorer/test/dev-job-restart-live-browser.mjs");
        builder.directory(repoRoot().toFile());
        builder.environment().put("MEDIA_DEV_JOB_RESTART_BROWSER_HOST_PORT", Integer.toString(f.port));
        builder.environment().put("MEDIA_DEV_JOB_RESTART_BROWSER_OIDC_ISSUER", oidcIssuer);
        builder.redirectError(ProcessBuilder.Redirect.appendTo(f.log.toFile()));
        return builder.start();
    }

    private static final Map<Process, BufferedReader> READERS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Process, BufferedWriter> WRITERS = new java.util.concurrent.ConcurrentHashMap<>();

    private static JsonNode readBrowser(Process browser) throws Exception {
        BufferedReader reader = READERS.computeIfAbsent(browser,
                p -> new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)));
        String line = reader.readLine();
        assertThat(line).as("browser stdout closed").isNotNull();
        return JSON.readTree(line);
    }

    private static JsonNode browserCommand(Process browser, Map<String, Object> command) throws Exception {
        BufferedWriter writer = WRITERS.computeIfAbsent(browser,
                p -> new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8)));
        writer.write(JSON.writeValueAsString(command));
        writer.newLine();
        writer.flush();
        JsonNode reply = readBrowser(browser);
        assertThat(reply.path("ok").asBoolean()).as("browser command " + command.get("cmd") + ": " + reply).isTrue();
        return reply;
    }

    private static void cleanup(Fixture f) {
        try (S3Client s3 = s3()) {
            var objects = s3.listObjectsV2(builder -> builder.bucket(f.bucket));
            objects.contents().forEach(object -> s3.deleteObject(builder -> builder.bucket(f.bucket).key(object.key())));
            s3.deleteBucket(builder -> builder.bucket(f.bucket));
        } catch (Exception ignored) { }
        for (Path dir : List.of(f.spool, f.gate)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (Exception ignored) { }
        }
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static void installDescriptors(Path root) throws Exception {
        installDescriptors(root, false);
    }

    private static void installDescriptors(Path root, boolean testProfileAuthority) throws Exception {
        Path services = root.resolve("META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve("com.ghatana.governance.PolicyEngine"),
                MediaLauncherProcessFixtures.Policy.class.getName() + "\n");
        Files.writeString(services.resolve("com.ghatana.media.runtime.MediaRuntimeContracts$MediaProcessingProvider"),
                MediaLauncherProcessFixtures.Stt.class.getName() + "\n");
        if (testProfileAuthority) {
            Files.writeString(services.resolve("com.ghatana.media.runtime.MediaTranscodeProfileAuthority"),
                    MediaLauncherProcessFixtures.Pxd291TestProfileAuthority.class.getName() + "\n");
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void installExactTranscodePolicy(Fixture f, Source source, String decision) throws Exception {
        installExactTranscodePolicy(f, source, decision, null, null);
    }

    private static void seedTestTranscodeProfileApproval(Fixture f) throws Exception {
        Instant now = Instant.now();
        String decisionRef = "test-only:pxd-291-profile-v1:" + f.run;
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO media_transcode_profile_approvals (
                         decision_ref,profile_approval_ref,qualification_ref,destination_approval_ref,
                         profile_id,profile_version,provider_profile_ref,provider_profile_version,profile_version_ref,
                         configuration_digest,target_schema_digest,destination_ref,destination_classification,
                         approval_state,qualification_state,destination_state,approved_by_principal_id,approved_at,
                         valid_from,valid_until,maximum_input_bytes,maximum_output_bytes,maximum_attempts,
                         maximum_cost_units,maximum_duration_ms)
                     VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                     """)) {
            insert.setString(1, decisionRef);
            insert.setString(2, decisionRef + ":approval");
            insert.setString(3, decisionRef + ":qualification");
            insert.setString(4, decisionRef + ":destination");
            insert.setString(5, "media.dev.transcode.flac-8khz-mono");
            insert.setString(6, "1");
            insert.setString(7, "codec@v1");
            insert.setString(8, "v1");
            insert.setString(9, "codec@v1");
            insert.setString(10, "sha256:" + "a".repeat(64));
            insert.setString(11, "sha256:" + "c".repeat(64));
            insert.setString(12, "delivery-destination:media.dev.private-artifact-registration:1");
            insert.setString(13, "PRIVATE_MEDIA_IMMUTABLE_ARTIFACT_REGISTRATION");
            insert.setString(14, "APPROVED");
            insert.setString(15, "QUALIFIED");
            insert.setString(16, "APPROVED");
            insert.setString(17, "test-only:approval-issuer");
            insert.setTimestamp(18, Timestamp.from(now.minusSeconds(1)));
            insert.setTimestamp(19, Timestamp.from(now.minusSeconds(1)));
            insert.setTimestamp(20, Timestamp.from(now.plusSeconds(3_600)));
            insert.setLong(21, 1_048_576);
            insert.setLong(22, 1_048_576);
            insert.setInt(23, 1);
            insert.setLong(24, 1);
            insert.setLong(25, 20_000);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }

    private static void installExactTranscodePolicy(
            Fixture f, Source source, String decision, String workspaceId, String terminalJobId) throws Exception {
        if (!"ALLOW".equals(decision) && !"DENY".equals(decision)) {
            throw new IllegalArgumentException("Transcode policy fixture supports only exact ALLOW or DENY");
        }
        Path snapshot = f.gate.resolve("media-transcode-policy.json");
        Map<String, Object> rule = Map.of(
                "id", "exact-source-transcode-" + f.run,
                "name", "Exact source transcode " + f.run,
                "priority", 1,
                "applicableActionClasses", List.of("CALL_EXTERNAL"),
                "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(f.tenant),
                "decision", decision,
                "conditions", Map.ofEntries(
                        Map.entry("actorPrincipalId", f.principal),
                        Map.entry("operation", "TRANSCODE"),
                        Map.entry("policyTargetType", "MEDIA_SOURCE_ARTIFACT"),
                        Map.entry("policyTargetId", source.artifactId()),
                        Map.entry("sourceVersion", source.versionId()),
                        Map.entry("sourceSha256", source.sha256()),
                        Map.entry("purpose", "delivery"),
                        Map.entry("processingRegion", "local"),
                        Map.entry("providerRetention", "TRANSIENT"),
                        Map.entry("providerId", "local-ffmpeg-transcode"),
                        Map.entry("providerVersion", "local-ffmpeg-transcode-v1"),
                        Map.entry("processingBoundary", "LOCAL"),
                        Map.entry("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT")),
                "enabled", true);
        List<Map<String, Object>> rules = new ArrayList<>();
        rules.add(rule);
        if (workspaceId != null) {
            if (!"ALLOW".equals(decision) || terminalJobId == null || terminalJobId.isBlank()) {
                throw new IllegalArgumentException("Lifecycle readback policy requires an exact terminal job");
            }
            rules.addAll(exactLifecyclePolicyRules(f, workspaceId, terminalJobId));
        }
        Files.write(snapshot, JSON.writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:canonical-pxd291-transcode",
                "version", "media-pxd291-transcode-" + f.run + "-" + decision.toLowerCase(java.util.Locale.ROOT)
                        + (workspaceId == null ? "" : "-lifecycle"),
                "rules", rules)));
        f.environment.put("MEDIA_POLICY_SNAPSHOT_PATH", snapshot.toAbsolutePath().toString());
        f.environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(snapshot)));
        Path fixturePolicy = f.gate.resolve("canonical-transcode-policy.flag");
        Files.writeString(fixturePolicy, decision, StandardCharsets.US_ASCII);
        f.environment.put("MEDIA_FIXTURE_TRANSCODE_ARTIFACT_ID", source.artifactId());
        f.environment.put("MEDIA_FIXTURE_TRANSCODE_SOURCE_VERSION", source.versionId());
        f.environment.put("MEDIA_FIXTURE_TRANSCODE_SOURCE_SHA256", source.sha256());
        f.environment.put("MEDIA_FIXTURE_TRANSCODE_POLICY_FLAG", fixturePolicy.toAbsolutePath().toString());
    }

    private static List<Map<String, Object>> exactLifecyclePolicyRules(
            Fixture f, String workspaceId, String terminalJobId) {
        HmacMediaLifecycleIdentifierRedactor redactor = new HmacMediaLifecycleIdentifierRedactor(
                f.environment.get("MEDIA_JOB_RESTART_REDACTION_KEY").getBytes(StandardCharsets.UTF_8));
        String terminalAggregateRef = terminalJobId == null ? "" : redactor.redact("aggregate", terminalJobId);
        List<Map<String, Object>> rules = new ArrayList<>();
        int index = 0;
        List<Operation> operations = terminalJobId == null
                ? List.of(Operation.FEED_READ, Operation.CHECKPOINT_READ, Operation.CHECKPOINT_ACK,
                        Operation.PROJECTION_APPLY)
                : List.of(Operation.FEED_READ, Operation.CHECKPOINT_READ, Operation.CHECKPOINT_ACK,
                        Operation.PROJECTION_APPLY, Operation.TERMINAL_JOB_READBACK);
        for (Operation operation : operations) {
            String targetType = switch (operation) {
                case FEED_READ -> "MEDIA_LIFECYCLE_FEED";
                case CHECKPOINT_READ, CHECKPOINT_ACK -> "MEDIA_LIFECYCLE_CHECKPOINT";
                case PROJECTION_APPLY -> "MEDIA_LIFECYCLE_PROJECTION";
                case TERMINAL_JOB_READBACK -> "MEDIA_JOB";
            };
            String action = operation == Operation.CHECKPOINT_ACK || operation == Operation.PROJECTION_APPLY
                    ? "WRITE_REVERSIBLE" : "READ";
            String targetId = operation == Operation.TERMINAL_JOB_READBACK
                    ? terminalAggregateRef : "media.lifecycle.v1";
            rules.add(Map.of(
                    "id", "pxd291-lifecycle-" + (++index) + "-" + f.run,
                    "name", "Exact PXD-291 workspace lifecycle rule " + index,
                    "priority", 1,
                    "applicableActionClasses", List.of(action),
                    "applicableCriticalities", List.of("HIGH"),
                    "tenantScopes", List.of(f.tenant),
                    "decision", "ALLOW",
                    "conditions", Map.of(
                            "actorPrincipalId", f.principal,
                            "workspaceId", workspaceId,
                            "operation", operation.operationId(),
                            "policyTargetType", targetType,
                            "policyTargetId", targetId),
                    "enabled", true));
        }
        return List.copyOf(rules);
    }

    private static void installWorkspaceLifecyclePolicy(Fixture f, String workspaceId) throws Exception {
        installWorkspaceLifecyclePolicy(f, workspaceId, null);
    }

    private static void installWorkspaceLifecyclePolicy(
            Fixture f, String workspaceId, String terminalJobId) throws Exception {
        Path snapshot = f.gate.resolve("media-transcode-policy.json");
        Files.write(snapshot, JSON.writeValueAsBytes(Map.of(
                "schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:canonical-pxd291-workspace-lifecycle",
                "version", "media-pxd291-lifecycle-bootstrap-" + f.run
                        + (terminalJobId == null ? "" : "-" + terminalJobId),
                "rules", exactLifecyclePolicyRules(f, workspaceId, terminalJobId))));
        f.environment.put("MEDIA_POLICY_SNAPSHOT_PATH", snapshot.toAbsolutePath().toString());
        f.environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(Files.readAllBytes(snapshot)));
    }

    /** One second of a seed-specific 16 kHz mono 16-bit sine tone, so every source has a distinct digest. */
    private static byte[] sineWav(int seed) {
        int samples = 16_000;
        byte[] bytes = new byte[44 + samples * 2];
        putAscii(bytes, 0, "RIFF"); putInt(bytes, 4, bytes.length - 8); putAscii(bytes, 8, "WAVE");
        putAscii(bytes, 12, "fmt "); putInt(bytes, 16, 16); putShort(bytes, 20, 1); putShort(bytes, 22, 1);
        putInt(bytes, 24, 16_000); putInt(bytes, 28, 32_000); putShort(bytes, 32, 2); putShort(bytes, 34, 16);
        putAscii(bytes, 36, "data"); putInt(bytes, 40, samples * 2);
        double frequency = 300 + seed * 70;
        for (int index = 0; index < samples; index++) {
            putShort(bytes, 44 + index * 2, (int) (Math.sin(2 * Math.PI * frequency * index / 16_000.0) * 12_000));
        }
        return bytes;
    }

    private static void putAscii(byte[] bytes, int offset, String value) {
        System.arraycopy(value.getBytes(StandardCharsets.US_ASCII), 0, bytes, offset, value.length());
    }
    private static void putInt(byte[] bytes, int offset, int value) {
        for (int index = 0; index < 4; index++) bytes[offset + index] = (byte) (value >>> (8 * index));
    }
    private static void putShort(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) value; bytes[offset + 1] = (byte) (value >>> 8);
    }
}
