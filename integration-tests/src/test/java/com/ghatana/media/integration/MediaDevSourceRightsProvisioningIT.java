package com.ghatana.media.integration;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffmpeg;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.ffprobe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Ephemeral Postgres/S3 fixture persistence for the checked-in DEV master and source-rights core provisioner. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevSourceRightsProvisioningIT {
    private static final String OPERATOR_PERMISSION = "media:source-rights:dev:provision";
    private static final String AUDIENCE = "ghatana-media";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void coreProvisionerPlansAppliesReplaysAndReadsBackExactOwnedProceduralMaster() throws Exception {
        Assumptions.assumeTrue(ffmpeg() != null,
                "FFmpeg is required to generate the procedural master fixture");
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-source-rights-" + run;
        String subject = "owner-source-rights-" + run;
        String bucket = "media-rights-" + run.substring(0, 16);
        String schema = "media_dev_rights_provision_" + run;
        String principal = "";
        int mediaPort;
        try (var socket = new java.net.ServerSocket(0)) { mediaPort = socket.getLocalPort(); }
        Path commandLog = Files.createTempFile("media-source-rights-core-", ".log");
        HttpServer idp = null;
        try {
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("source-rights-" + run).generate();
            idp = oidcJwksServer(signingKey);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);

            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved launcher test runtime classpath").isNotBlank();
            String launcherClasspath = childClasspath;
            Map<String, String> environment = new HashMap<>(
                    environment(POSTGRES, LOCALSTACK, bucket, mediaPort, schema));
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_MAX_BODY_BYTES", Integer.toString(16 * 1024 * 1024));
            environment.put("MEDIA_MAX_CHUNK_BYTES", Integer.toString(16 * 1024 * 1024));
            if (ffmpeg() != null) environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg());
            if (ffprobe() != null) environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            environment.put("MEDIA_OIDC_ISSUER", issuer);
            environment.put("MEDIA_OIDC_AUDIENCE", AUDIENCE);
            environment.put("MEDIA_OIDC_JWKS_URI", jwksUri);
            environment.put("MEDIA_OIDC_TENANT_CLAIM", "tenant_id");
            environment.put("MEDIA_OIDC_PERMISSION_CLAIMS", "permissions");
            environment.put("MEDIA_OIDC_REQUIRED", "true");
            environment.put("MEDIA_DEV_SOURCE_RIGHTS_OPERATOR_PERMISSION", OPERATOR_PERMISSION);
            String token = issueOwnerToken(signingKey, issuer, tenant, subject);

            CommandResult generated = runCoreProvisioner(launcherClasspath, environment, token, commandLog,
                    "master", List.of(run));
            assertThat(generated.exitCode()).as(generated.output()).isZero();
            JsonNode master = JSON.readTree(generated.output());
            JsonNode wavView = master.path("wav");
            JsonNode reportView = master.path("reportArtifact");
            String wavId = wavView.path("artifactId").asString();
            String wavVersion = wavView.path("artifactVersionId").asString();
            String wavSha = wavView.path("sha256").asString();
            String reportId = reportView.path("artifactId").asString();
            String reportVersion = reportView.path("artifactVersionId").asString();
            String reportSha = reportView.path("sha256").asString();
            String clockEvidenceRef = master.path("report").path("sourceClockEvidence")
                    .path("evidenceRef").asString();
            assertThat(master.path("scope").asString()).isEqualTo("DEV_ONLY");
            assertThat(clockEvidenceRef).matches("sha256:[0-9a-f]{64}");
            var storedWav = storedArtifact(POSTGRES, tenant, principal, wavId);
            assertThat(storedWav.versionId()).isEqualTo(wavVersion);
            assertThat(storedWav.contentType()).isEqualTo("audio/wav");
            assertThat(storedWav.sha256()).isEqualTo(wavSha);
            assertThat(sha256(s3Bytes(LOCALSTACK, bucket,
                    storedWav))).isEqualTo(wavSha);
            var storedReport = storedArtifact(POSTGRES, tenant, principal, reportId);
            assertThat(storedReport.versionId()).isEqualTo(reportVersion);
            assertThat(storedReport.contentType()).isEqualTo("application/json");
            assertThat(storedReport.sha256()).isEqualTo(reportSha);
            byte[] reportBytes = s3Bytes(LOCALSTACK, bucket, storedReport);
            assertThat(sha256(reportBytes)).isEqualTo(reportSha);
            assertThat(JSON.readTree(reportBytes)).isEqualTo(master.path("report"));

            List<String> commonArgs = List.of("--report-artifact-id", reportId,
                    "--report-version-id", reportVersion, "--operation", "master",
                    "--purpose", "dev.sound-design", "--region", "local-dev",
                    "--provider-retention", "NONE", "--expires-at",
                    Instant.now().plus(Duration.ofMinutes(20)).toString(),
                    "--correlation-id", "source-rights-" + run);

            CommandResult plan = runCoreProvisioner(launcherClasspath, environment, token, commandLog, "plan", commonArgs);
            assertThat(plan.exitCode()).as(plan.output()).isZero();
            assertThat(JSON.readTree(plan.output()).path("status").asString()).isEqualTo("PLAN_VALID");
            assertThat(JSON.readTree(plan.output()).path("rightsRecordPersisted").asBoolean()).isFalse();
            assertThat(sourceRecordCount(tenant, wavId, wavVersion)).isZero();

            CommandResult apply = runCoreProvisioner(launcherClasspath, environment, token, commandLog, "apply", commonArgs);
            assertThat(apply.exitCode()).as(apply.output()).isZero();
            JsonNode applied = JSON.readTree(apply.output());
            assertThat(applied.path("status").asString()).isEqualTo("APPLIED");
            assertThat(applied.path("source").asString())
                    .isEqualTo(new MediaArtifactVersionReference(wavId, wavVersion).canonicalRef());
            assertThat(applied.path("sourceSha256").asString()).isEqualTo(wavSha);
            assertThat(applied.path("provenance").asString())
                    .isEqualTo(new MediaArtifactVersionReference(reportId, reportVersion).canonicalRef());
            assertThat(applied.path("sourceClockEvidenceRef").asString()).isEqualTo(clockEvidenceRef);
            assertThat(applied.path("rightsRecordPersisted").asBoolean()).isTrue();
            assertThat(sourceRecordCount(tenant, wavId, wavVersion)).isEqualTo(1);
            assertPersistedSourceRecord(tenant, principal, wavId, wavVersion, wavSha,
                    new MediaArtifactVersionReference(reportId, reportVersion).canonicalRef(), clockEvidenceRef);

            CommandResult replay = runCoreProvisioner(launcherClasspath, environment, token, commandLog, "apply", commonArgs);
            assertThat(replay.exitCode()).as(replay.output()).isZero();
            assertThat(JSON.readTree(replay.output()).path("status").asString()).isEqualTo("APPLIED_EXACT_REPLAY");
            assertThat(sourceRecordCount(tenant, wavId, wavVersion)).isEqualTo(1);

            List<String> changedScope = new java.util.ArrayList<>(commonArgs);
            changedScope.set(changedScope.indexOf("master"), "render");
            CommandResult conflict = runCoreProvisioner(launcherClasspath, environment, token, commandLog,
                    "apply", changedScope);
            assertThat(conflict.exitCode()).as(conflict.output()).isNotZero();
            assertThat(conflict.output()).contains("SOURCE_RIGHTS_REPLAY_CONFLICT");
            assertThat(sourceRecordCount(tenant, wavId, wavVersion)).isEqualTo(1);
        } finally {
            if (idp != null) idp.stop(0);
            Files.deleteIfExists(commandLog);
        }
    }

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

    private static String issueOwnerToken(RSAKey key, String issuer, String tenant, String subject) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).audience(AUDIENCE).subject(subject)
                .issueTime(java.util.Date.from(now)).expirationTime(java.util.Date.from(now.plusSeconds(300)))
                .claim("typ", "Bearer").claim("tenant_id", tenant)
                .claim("permissions", List.of("media:artifact:create", "media:artifact:read", OPERATOR_PERMISSION))
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        signed.sign(new RSASSASigner(key));
        return signed.serialize();
    }

    private static CommandResult runCoreProvisioner(String classpath, Map<String, String> environment, String token,
            Path output, String mode, List<String> options) throws Exception {
        java.util.ArrayList<String> args = new java.util.ArrayList<>();
        args.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        args.add("-cp");
        args.add(classpath);
        args.add("com.ghatana.media.launcher.MediaDevSourceRightsProvisioningIntegrationHarness");
        args.add(mode);
        args.addAll(options);
        ProcessBuilder builder = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().putAll(environment);
        Process process = builder.start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write((token + "\n").getBytes(StandardCharsets.UTF_8));
        }
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Core source-rights provisioner did not terminate after timeout");
            }
            throw new AssertionError("Core source-rights provisioner timed out");
        }
        return new CommandResult(process.exitValue(), Files.readString(output));
    }

    private static long sourceRecordCount(String tenant, String artifactId, String version) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT COUNT(*) FROM media_source_records "
                        + "WHERE tenant_id=? AND artifact_id=? AND source_version=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, version);
            try (var row = statement.executeQuery()) { row.next(); return row.getLong(1); }
        }
    }

    private static void assertPersistedSourceRecord(String tenant, String principal, String artifactId,
            String version, String sha, String provenance, String clockEvidence) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT source_sha256, principal_id, source_owner_id, "
                        + "source_kind, human_consent_disposition, consent_decision_id, allowed_operations_csv, "
                        + "allowed_purposes_csv, allowed_regions_csv, allowed_provider_retentions_csv, "
                        + "source_clock_evidence_ref, provenance_ref, registered_by, revocation_epoch, revoked_at "
                        + "FROM media_source_records WHERE tenant_id=? AND artifact_id=? AND source_version=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, version);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("source_sha256")).isEqualTo(sha);
                assertThat(row.getString("principal_id")).isEqualTo(principal);
                assertThat(row.getString("source_owner_id")).isEqualTo(principal);
                assertThat(row.getString("source_kind")).isEqualTo("ORIGINAL_NONHUMAN");
                assertThat(row.getString("human_consent_disposition")).isEqualTo("NOT_APPLICABLE_HUMAN_CONSENT");
                assertThat(row.getString("consent_decision_id")).isEmpty();
                assertThat(row.getString("allowed_operations_csv")).isEqualTo("master");
                assertThat(row.getString("allowed_purposes_csv")).isEqualTo("dev.sound-design");
                assertThat(row.getString("allowed_regions_csv")).isEqualTo("local-dev");
                assertThat(row.getString("allowed_provider_retentions_csv")).isEqualTo("NONE");
                assertThat(row.getString("source_clock_evidence_ref")).isEqualTo(clockEvidence);
                assertThat(row.getString("provenance_ref")).isEqualTo(provenance);
                assertThat(row.getString("registered_by")).isEqualTo(principal);
                assertThat(row.getLong("revocation_epoch")).isZero();
                assertThat(row.getObject("revoked_at")).isNull();
                assertThat(row.next()).isFalse();
            }
        }
    }

    private record CommandResult(int exitCode, String output) { }
}
