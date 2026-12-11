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

/** Ephemeral Postgres/S3 source-rights journey through the harness or the explicitly selected installed command. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevSourceRightsProvisioningIT {
    private static final String OPERATOR_PERMISSION = "media:source-rights:dev:provision";
    private static final String AUDIENCE = "ghatana-media";
    private static final String INSTALLED_TEST_BUCKET = "media-source-rights-it";
    private static final boolean USE_INSTALLED_SCRIPT = Boolean.getBoolean("media.sourceRights.installedScript");

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = postgresContainer();
    @Container
    private static final LocalStackContainer LOCALSTACK = localStackContainer();

    private static PostgreSQLContainer<?> postgresContainer() {
        FixedPortPostgreSQLContainer container = new FixedPortPostgreSQLContainer(
                DockerImageName.parse("postgres:16-alpine"));
        if (USE_INSTALLED_SCRIPT) {
            container.withDatabaseName("media_source_rights_it");
            container.bindFixedHostPort(requiredPort("media.sourceRights.postgresPort"), 5432);
        }
        return container;
    }

    private static LocalStackContainer localStackContainer() {
        FixedPortLocalStackContainer container = new FixedPortLocalStackContainer(
                DockerImageName.parse("localstack/localstack:3.8"));
        container.withServices(S3);
        if (USE_INSTALLED_SCRIPT) {
            container.bindFixedHostPort(requiredPort("media.sourceRights.s3Port"), 4566);
        }
        return container;
    }

    private static final class FixedPortPostgreSQLContainer
            extends PostgreSQLContainer<FixedPortPostgreSQLContainer> {
        private FixedPortPostgreSQLContainer(DockerImageName image) {
            super(image);
        }

        private void bindFixedHostPort(int hostPort, int containerPort) {
            addFixedExposedPort(hostPort, containerPort);
        }
    }

    private static final class FixedPortLocalStackContainer extends LocalStackContainer {
        private FixedPortLocalStackContainer(DockerImageName image) {
            super(image);
        }

        private void bindFixedHostPort(int hostPort, int containerPort) {
            addFixedExposedPort(hostPort, containerPort);
        }
    }

    private static int requiredPort(String property) {
        String value = System.getProperty(property);
        try {
            int port = Integer.parseInt(value);
            if (port >= 1 && port <= 65_535) return port;
        } catch (RuntimeException ignored) { }
        throw new IllegalStateException("Installed source-rights distribution test requires " + property
                + " to be a fixed host port matching the root-managed allowlist");
    }

    @Test
    void sourceRightsJourneyPlansAppliesReplaysAndReadsBackExactOwnedProceduralMaster() throws Exception {
        Assumptions.assumeTrue(ffmpeg() != null,
                "FFmpeg is required to generate the procedural master fixture");
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-source-rights-" + run;
        String subject = "owner-source-rights-" + run;
        String bucket = USE_INSTALLED_SCRIPT
                ? requiredEnvironment("MEDIA_SOURCE_RIGHTS_IT_BUCKET")
                : "media-rights-" + run.substring(0, 16);
        if (USE_INSTALLED_SCRIPT) {
            assertThat(bucket).as("dedicated disposable test bucket").isEqualTo(INSTALLED_TEST_BUCKET);
        }
        String schema = "media_dev_rights_provision_" + run;
        String workspaceId = "workspace-source-rights-" + run;
        String principal = "";
        int mediaPort;
        try (var socket = new java.net.ServerSocket(0)) { mediaPort = socket.getLocalPort(); }
        Path commandLog = Files.createTempFile("media-source-rights-it-", ".log");
        HttpServer idp = null;
        try {
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("source-rights-" + run).generate();
            idp = oidcJwksServer(signingKey);
            String issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/issuer";
            String jwksUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/jwks";
            principal = MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject);

            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved fixture harness runtime classpath").isNotBlank();
            String launcherClasspath = childClasspath;
            Map<String, String> environment = new HashMap<>(
                    environment(POSTGRES, LOCALSTACK, bucket, mediaPort, schema));
            if (USE_INSTALLED_SCRIPT) {
                environment.put("MEDIA_POSTGRES_JDBC_URL", "jdbc:postgresql://localhost:"
                        + requiredPort("media.sourceRights.postgresPort") + "/" + POSTGRES.getDatabaseName());
                environment.put("MEDIA_S3_ENDPOINT", "http://localhost:"
                        + requiredPort("media.sourceRights.s3Port"));
                environment.put("MEDIA_S3_PREFIX", "media-runtime");
                environment.put("MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE",
                        requiredEnvironment("MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE"));
            }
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
            environment.put("MEDIA_FIXTURE_EXPECTED_WORKSPACE_ID", workspaceId);
            String token = issueOwnerToken(signingKey, issuer, tenant, subject);

            CommandResult generated = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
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

            CommandResult plan = runSourceRightsCommand(launcherClasspath, environment, token, commandLog, "plan", commonArgs);
            assertThat(plan.exitCode()).as(plan.output()).isZero();
            assertThat(JSON.readTree(plan.output()).path("status").asString()).isEqualTo("PLAN_VALID");
            assertThat(JSON.readTree(plan.output()).path("rightsRecordPersisted").asBoolean()).isFalse();
            assertThat(sourceRecordCount(tenant, wavId, wavVersion)).isZero();

            CommandResult apply = runSourceRightsCommand(launcherClasspath, environment, token, commandLog, "apply", commonArgs);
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

            CommandResult replay = runSourceRightsCommand(launcherClasspath, environment, token, commandLog, "apply", commonArgs);
            assertThat(replay.exitCode()).as(replay.output()).isZero();
            assertThat(JSON.readTree(replay.output()).path("status").asString()).isEqualTo("APPLIED_EXACT_REPLAY");
            assertThat(sourceRecordCount(tenant, wavId, wavVersion)).isEqualTo(1);

            List<String> changedScope = new java.util.ArrayList<>(commonArgs);
            changedScope.set(changedScope.indexOf("master"), "render");
            CommandResult conflict = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "apply", changedScope);
            assertThat(conflict.exitCode()).as(conflict.output()).isNotZero();
            assertThat(conflict.output()).contains("SOURCE_RIGHTS_REPLAY_CONFLICT");
            assertThat(sourceRecordCount(tenant, wavId, wavVersion)).isEqualTo(1);

            CommandResult uploadedImage = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "image-upload", List.of(run));
            assertThat(uploadedImage.exitCode()).as(uploadedImage.output()).isZero();
            JsonNode imageView = JSON.readTree(uploadedImage.output());
            String imageId = imageView.path("artifactId").asString();
            String imageVersion = imageView.path("artifactVersionId").asString();
            String imageSha = imageView.path("sha256").asString();
            assertThat(imageView.path("workspaceId").asString()).isEqualTo(workspaceId);
            assertThat(imageView.path("contentType").asString()).isEqualTo("image/png");
            var storedImage = storedArtifact(POSTGRES, tenant, principal, imageId);
            assertThat(storedImage.versionId()).isEqualTo(imageVersion);
            assertThat(storedImage.contentType()).isEqualTo("image/png");
            assertThat(storedImage.sha256()).isEqualTo(imageSha);
            assertThat(sha256(s3Bytes(LOCALSTACK, bucket, storedImage))).isEqualTo(imageSha);
            assertThat(artifactWorkspaceId(tenant, principal, imageId, imageVersion)).isEqualTo(workspaceId);

            String consentReference = "synthetic-consent-reference-" + run;
            String clockReference = "synthetic-owner-clock-" + run;
            String provenanceReference = "synthetic-owner-provenance-" + run;
            String expiry = Instant.now().plus(Duration.ofMinutes(20)).toString();
            List<String> sourceOptions = List.of(
                    "--source-artifact-id", imageId,
                    "--source-version-id", imageVersion,
                    "--source-kind", "THIRD_PARTY",
                    "--human-consent-disposition", "REQUIRED",
                    "--consent-decision-id", consentReference,
                    "--source-clock-evidence-ref", clockReference,
                    "--provenance-ref", provenanceReference,
                    "--operation", "vision.inspect.v1",
                    "--purpose", "dev.vision-inspection",
                    "--region", "local-dev",
                    "--provider-retention", "NONE",
                    "--expires-at", expiry,
                    "--correlation-id", "source-rights-owner-image-" + run);

            List<String> artifactPermissions = List.of("media:artifact:create", "media:artifact:read");
            String missingOperatorScope = issueToken(signingKey, issuer, tenant, subject, artifactPermissions);
            CommandResult missingOperator = runSourceRightsCommand(launcherClasspath, environment, missingOperatorScope,
                    commandLog, "apply", sourceOptions);
            assertThat(missingOperator.exitCode()).as(missingOperator.output()).isNotZero();
            assertThat(missingOperator.output()).contains("VERIFIED_SOURCE_OWNER_OPERATOR_REQUIRED");
            assertThat(sourceRecordCount(tenant, imageId, imageVersion)).isZero();

            List<String> ownerPermissions = List.of("media:artifact:create", "media:artifact:read", OPERATOR_PERMISSION);
            String foreignTenant = tenant + "-foreign";
            String foreignTenantToken = issueToken(signingKey, issuer, foreignTenant,
                    subject + "-foreign-tenant", ownerPermissions);
            CommandResult wrongTenant = runSourceRightsCommand(launcherClasspath, environment, foreignTenantToken,
                    commandLog, "apply", sourceOptions);
            assertThat(wrongTenant.exitCode()).as(wrongTenant.output()).isNotZero();
            assertThat(wrongTenant.output()).contains("EXACT_SOURCE_ARTIFACT_UNAVAILABLE");
            assertThat(sourceRecordCount(tenant, imageId, imageVersion)).isZero();
            assertThat(sourceRecordCount(foreignTenant, imageId, imageVersion)).isZero();

            String foreignPrincipalToken = issueToken(signingKey, issuer, tenant,
                    subject + "-foreign-principal", ownerPermissions);
            CommandResult wrongPrincipal = runSourceRightsCommand(launcherClasspath, environment,
                    foreignPrincipalToken, commandLog, "apply", sourceOptions);
            assertThat(wrongPrincipal.exitCode()).as(wrongPrincipal.output()).isNotZero();
            assertThat(wrongPrincipal.output()).contains("EXACT_SOURCE_OWNER_OR_VERSION_MISMATCH");
            assertThat(sourceRecordCount(tenant, imageId, imageVersion)).isZero();

            // Synthetic fixture reference only; this test creates no real consent or rights decision.
            CommandResult sourcePlan = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "plan", sourceOptions);
            assertThat(sourcePlan.exitCode()).as(sourcePlan.output()).isZero();
            JsonNode plannedSource = JSON.readTree(sourcePlan.output());
            assertThat(plannedSource.path("status").asString()).isEqualTo("PLAN_VALID");
            assertThat(plannedSource.path("source").asString())
                    .isEqualTo(new MediaArtifactVersionReference(imageId, imageVersion).canonicalRef());
            assertThat(plannedSource.path("sourceSha256").asString()).isEqualTo(imageSha);
            assertThat(plannedSource.path("authorizationBundle").asString()).isEqualTo("single-operation-v1");
            assertThat(plannedSource.path("allowedOperationPurposePairs")).isEqualTo(JSON.readTree("""
                    [{"operation":"vision.inspect.v1","purpose":"dev.vision-inspection"}]
                    """));
            assertThat(plannedSource.path("sourceKind").asString()).isEqualTo("THIRD_PARTY");
            assertThat(plannedSource.path("consentDecisionId").asString()).isEqualTo(consentReference);
            assertThat(plannedSource.path("rightsRecordPersisted").asBoolean()).isFalse();
            assertThat(sourceRecordCount(tenant, imageId, imageVersion)).isZero();

            CommandResult sourceApply = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "apply", sourceOptions);
            assertThat(sourceApply.exitCode()).as(sourceApply.output()).isZero();
            JsonNode appliedSource = JSON.readTree(sourceApply.output());
            assertThat(appliedSource.path("status").asString()).isEqualTo("APPLIED");
            assertThat(appliedSource.path("source").asString()).isEqualTo(plannedSource.path("source").asString());
            assertThat(appliedSource.path("sourceSha256").asString()).isEqualTo(imageSha);
            assertThat(appliedSource.path("sourceKind").asString()).isEqualTo("THIRD_PARTY");
            assertThat(appliedSource.path("consentDecisionId").asString()).isEqualTo(consentReference);
            assertThat(sourceRecordCount(tenant, imageId, imageVersion)).isEqualTo(1);
            assertPersistedOwnerImageRecord(tenant, principal, imageId, imageVersion, imageSha,
                    workspaceId, consentReference, clockReference, provenanceReference);

            CommandResult sourceReplay = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "apply", sourceOptions);
            assertThat(sourceReplay.exitCode()).as(sourceReplay.output()).isZero();
            assertThat(JSON.readTree(sourceReplay.output()).path("status").asString())
                    .isEqualTo("APPLIED_EXACT_REPLAY");
            assertThat(sourceRecordCount(tenant, imageId, imageVersion)).isEqualTo(1);

            List<String> changedSourceScope = new java.util.ArrayList<>(sourceOptions);
            changedSourceScope.set(changedSourceScope.indexOf("dev.vision-inspection"), "dev.other-purpose");
            CommandResult sourceConflict = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "apply", changedSourceScope);
            assertThat(sourceConflict.exitCode()).as(sourceConflict.output()).isNotZero();
            assertThat(sourceConflict.output()).contains("SOURCE_RIGHTS_REPLAY_CONFLICT");
            assertThat(sourceRecordCount(tenant, imageId, imageVersion)).isEqualTo(1);

            String bundleRun = UUID.randomUUID().toString().replace("-", "");
            CommandResult uploadedBundleImage = runSourceRightsCommand(launcherClasspath, environment, token,
                    commandLog, "image-upload", List.of(bundleRun));
            assertThat(uploadedBundleImage.exitCode()).as(uploadedBundleImage.output()).isZero();
            JsonNode bundleImage = JSON.readTree(uploadedBundleImage.output());
            String bundleImageId = bundleImage.path("artifactId").asString();
            String bundleImageVersion = bundleImage.path("artifactVersionId").asString();
            String bundleImageSha = bundleImage.path("sha256").asString();
            String bundleConsent = "synthetic-bundle-consent-" + bundleRun;
            String bundleClock = "synthetic-bundle-clock-" + bundleRun;
            String bundleProvenance = "synthetic-bundle-provenance-" + bundleRun;
            String bundleExpiry = Instant.now().plus(Duration.ofMinutes(20)).toString();
            Instant persistedBundleExpiry = Instant.ofEpochMilli(Instant.parse(bundleExpiry).toEpochMilli());
            String bundleCorrelation = "source-rights-j18-bundle-" + bundleRun;
            List<String> bundleOptions = List.of(
                    "--source-artifact-id", bundleImageId,
                    "--source-version-id", bundleImageVersion,
                    "--source-kind", "THIRD_PARTY",
                    "--human-consent-disposition", "REQUIRED",
                    "--consent-decision-id", bundleConsent,
                    "--source-clock-evidence-ref", bundleClock,
                    "--provenance-ref", bundleProvenance,
                    "--authorization-bundle", "j18-composition-v1",
                    "--region", "local-dev",
                    "--provider-retention", "NONE",
                    "--expires-at", bundleExpiry,
                    "--correlation-id", bundleCorrelation);

            List<String> crossedBundleOptions = new java.util.ArrayList<>(bundleOptions);
            crossedBundleOptions.addAll(List.of("--operation", "media.operation.action.submit-render",
                    "--purpose", "media.project.source-asset.attach"));
            CommandResult crossedBundle = runSourceRightsCommand(launcherClasspath, environment, token,
                    commandLog, "plan", crossedBundleOptions);
            assertThat(crossedBundle.exitCode()).as(crossedBundle.output()).isNotZero();
            assertThat(crossedBundle.output()).contains("EXACT_OPTIONS_REQUIRED");
            assertThat(sourceRecordCount(tenant, bundleImageId, bundleImageVersion)).isZero();

            List<String> unsupportedBundleOptions = new java.util.ArrayList<>(bundleOptions);
            unsupportedBundleOptions.set(unsupportedBundleOptions.indexOf("j18-composition-v1"),
                    "j18-composition-v2");
            CommandResult unsupportedBundle = runSourceRightsCommand(launcherClasspath, environment, token,
                    commandLog, "plan", unsupportedBundleOptions);
            assertThat(unsupportedBundle.exitCode()).as(unsupportedBundle.output()).isNotZero();
            assertThat(unsupportedBundle.output()).contains("UNSUPPORTED_SOURCE_AUTHORIZATION_BUNDLE");
            assertThat(sourceRecordCount(tenant, bundleImageId, bundleImageVersion)).isZero();

            CommandResult bundlePlan = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "plan", bundleOptions);
            assertThat(bundlePlan.exitCode()).as(bundlePlan.output()).isZero();
            JsonNode plannedBundle = JSON.readTree(bundlePlan.output());
            assertThat(plannedBundle.path("status").asString()).isEqualTo("PLAN_VALID");
            assertThat(plannedBundle.path("authorizationBundle").asString()).isEqualTo("j18-composition-v1");
            assertThat(plannedBundle.path("source").asString()).isEqualTo(
                    new MediaArtifactVersionReference(bundleImageId, bundleImageVersion).canonicalRef());
            assertThat(plannedBundle.path("sourceSha256").asString()).isEqualTo(bundleImageSha);
            assertThat(plannedBundle.path("tenantId").asString()).isEqualTo(tenant);
            assertThat(plannedBundle.path("principalId").asString()).isEqualTo(principal);
            assertThat(plannedBundle.path("sourceOwnerId").asString()).isEqualTo(principal);
            assertThat(plannedBundle.path("sourceWorkspaceId").asString()).isEqualTo(workspaceId);
            assertThat(plannedBundle.path("allowedOperationPurposePairs")).isEqualTo(JSON.readTree("""
                    [
                      {"operation":"media.operation-slice.attach-source-asset","purpose":"media.project.source-asset.attach"},
                      {"operation":"media.operation.action.submit-render","purpose":"media.recording.render"}
                    ]
                    """));
            assertThat(plannedBundle.path("allowedRegions")).isEqualTo(JSON.readTree("[\"local-dev\"]"));
            assertThat(plannedBundle.path("providerRetention").asString()).isEqualTo("NONE");
            assertThat(plannedBundle.path("expiresAt").asString()).isEqualTo(persistedBundleExpiry.toString());
            assertThat(plannedBundle.path("correlationId").asString()).isEqualTo(bundleCorrelation);
            assertThat(plannedBundle.path("provenance").asString()).isEqualTo(bundleProvenance);
            assertThat(plannedBundle.path("sourceClockEvidenceRef").asString()).isEqualTo(bundleClock);
            assertThat(plannedBundle.path("sourceKind").asString()).isEqualTo("THIRD_PARTY");
            assertThat(plannedBundle.path("humanConsentDisposition").asString()).isEqualTo("REQUIRED");
            assertThat(plannedBundle.path("consentDecisionId").asString()).isEqualTo(bundleConsent);
            assertThat(plannedBundle.path("rightsRecordPersisted").asBoolean()).isFalse();
            assertThat(sourceRecordCount(tenant, bundleImageId, bundleImageVersion)).isZero();

            CommandResult bundleApply = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "apply", bundleOptions);
            assertThat(bundleApply.exitCode()).as(bundleApply.output()).isZero();
            JsonNode appliedBundle = JSON.readTree(bundleApply.output());
            assertThat(appliedBundle.path("status").asString()).isEqualTo("APPLIED");
            assertThat(appliedBundle.path("allowedOperationPurposePairs")).isEqualTo(
                    plannedBundle.path("allowedOperationPurposePairs"));
            assertThat(sourceRecordCount(tenant, bundleImageId, bundleImageVersion)).isEqualTo(1);
            assertPersistedBundleRecord(tenant, principal, workspaceId, bundleImageId, bundleImageVersion,
                    bundleImageSha, bundleConsent, bundleClock, bundleProvenance, persistedBundleExpiry);

            CommandResult bundleReplay = runSourceRightsCommand(launcherClasspath, environment, token, commandLog,
                    "apply", bundleOptions);
            assertThat(bundleReplay.exitCode()).as(bundleReplay.output()).isZero();
            assertThat(JSON.readTree(bundleReplay.output()).path("status").asString())
                    .isEqualTo("APPLIED_EXACT_REPLAY");
            assertThat(sourceRecordCount(tenant, bundleImageId, bundleImageVersion)).isEqualTo(1);

            List<String> narrowedBundle = new java.util.ArrayList<>(bundleOptions);
            int bundleFlag = narrowedBundle.indexOf("--authorization-bundle");
            narrowedBundle.remove(bundleFlag + 1);
            narrowedBundle.remove(bundleFlag);
            narrowedBundle.addAll(List.of("--operation", "media.operation.action.submit-render",
                    "--purpose", "media.recording.render"));
            CommandResult bundleConflict = runSourceRightsCommand(launcherClasspath, environment, token,
                    commandLog, "apply", narrowedBundle);
            assertThat(bundleConflict.exitCode()).as(bundleConflict.output()).isNotZero();
            assertThat(bundleConflict.output()).contains("SOURCE_RIGHTS_REPLAY_CONFLICT");
            assertThat(sourceRecordCount(tenant, bundleImageId, bundleImageVersion)).isEqualTo(1);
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
        return issueToken(key, issuer, tenant, subject,
                List.of("media:artifact:create", "media:artifact:read", OPERATOR_PERMISSION));
    }

    private static String issueToken(RSAKey key, String issuer, String tenant, String subject,
            List<String> permissions) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).audience(AUDIENCE).subject(subject)
                .issueTime(java.util.Date.from(now)).expirationTime(java.util.Date.from(now.plusSeconds(300)))
                .claim("typ", "Bearer").claim("tenant_id", tenant)
                .claim("permissions", permissions)
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        signed.sign(new RSASSASigner(key));
        return signed.serialize();
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalStateException("Installed source-rights distribution test requires " + name
                    + " for its exact disposable target; it will not fall back to the core harness");
        }
        return value;
    }

    private static CommandResult runSourceRightsCommand(String classpath, Map<String, String> environment, String token,
            Path output, String mode, List<String> options) throws Exception {
        java.util.ArrayList<String> args = new java.util.ArrayList<>();
        // Master rendering and source-image upload are test fixture preparation supported only by the harness.
        // All owner-command plan/apply operations use the packaged script in the explicit installed mode.
        if (USE_INSTALLED_SCRIPT && !List.of("master", "image-upload").contains(mode)) {
            String scriptPath = System.getProperty("media.sourceRights.installedScriptPath", "");
            assertThat(scriptPath).as("generated media-dev-source-rights distribution script").isNotBlank();
            Path script = Path.of(scriptPath);
            assertThat(Files.isExecutable(script)).as("generated distribution command at %s", script).isTrue();
            args.add(script.toString());
        } else {
            args.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            args.add("-cp");
            args.add(classpath);
            args.add("com.ghatana.media.launcher.MediaDevSourceRightsProvisioningIntegrationHarness");
        }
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
                throw new AssertionError("Source-rights command did not terminate after timeout");
            }
            throw new AssertionError("Source-rights command timed out");
        }
        String captured = Files.readString(output);
        String result = captured.lines().filter(line -> !line.isBlank() && !line.contains("\"instant\""))
                .reduce((first, last) -> last).orElse("");
        return new CommandResult(process.exitValue(), result);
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
                var statement = connection.prepareStatement("SELECT source_version, source_sha256, principal_id, source_owner_id, "
                        + "source_kind, human_consent_disposition, consent_decision_id, allowed_operations_csv, "
                        + "allowed_purposes_csv, allowed_operation_purpose_pairs_csv, allowed_regions_csv, allowed_provider_retentions_csv, "
                        + "source_clock_evidence_ref, provenance_ref, "
                        + "registered_by, revocation_epoch, revoked_at "
                        + "FROM media_source_records WHERE tenant_id=? AND artifact_id=? AND source_version=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, version);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("source_version")).isEqualTo(version);
                assertThat(row.getString("source_sha256")).isEqualTo(sha);
                assertThat(row.getString("principal_id")).isEqualTo(principal);
                assertThat(row.getString("source_owner_id")).isEqualTo(principal);
                assertThat(row.getString("source_kind")).isEqualTo("ORIGINAL_NONHUMAN");
                assertThat(row.getString("human_consent_disposition")).isEqualTo("NOT_APPLICABLE_HUMAN_CONSENT");
                assertThat(row.getString("consent_decision_id")).isEmpty();
                assertThat(row.getString("allowed_operations_csv")).isEqualTo("master");
                assertThat(row.getString("allowed_purposes_csv")).isEqualTo("dev.sound-design");
                assertThat(row.getString("allowed_operation_purpose_pairs_csv"))
                        .isEqualTo("PAIR_V1:master=dev.sound-design");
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

    private static String artifactWorkspaceId(String tenant, String principal, String artifactId,
            String version) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT workspace_id FROM media_artifacts "
                        + "WHERE tenant_id=? AND principal_id=? AND artifact_id=? AND version_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, artifactId);
            statement.setString(4, version);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                String workspace = row.getString(1);
                assertThat(row.next()).isFalse();
                return workspace;
            }
        }
    }

    private static void assertPersistedOwnerImageRecord(String tenant, String principal, String artifactId,
            String version, String sha, String workspace, String consentReference,
            String clockReference, String provenanceReference) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT source_sha256, principal_id, source_owner_id, "
                        + "source_kind, human_consent_disposition, consent_decision_id, source_workspace_id, "
                        + "source_clock_evidence_ref, provenance_ref, allowed_operation_purpose_pairs_csv, "
                        + "registered_by, revocation_epoch, revoked_at "
                        + "FROM media_source_records WHERE tenant_id=? AND artifact_id=? AND source_version=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, version);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("source_sha256")).isEqualTo(sha);
                assertThat(row.getString("principal_id")).isEqualTo(principal);
                assertThat(row.getString("source_owner_id")).isEqualTo(principal);
                assertThat(row.getString("source_kind")).isEqualTo("THIRD_PARTY");
                assertThat(row.getString("human_consent_disposition")).isEqualTo("REQUIRED");
                assertThat(row.getString("consent_decision_id")).isEqualTo(consentReference);
                assertThat(row.getString("source_workspace_id")).isEqualTo(workspace);
                assertThat(row.getString("source_clock_evidence_ref")).isEqualTo(clockReference);
                assertThat(row.getString("provenance_ref")).isEqualTo(provenanceReference);
                assertThat(row.getString("allowed_operation_purpose_pairs_csv"))
                        .isEqualTo("PAIR_V1:vision.inspect.v1=dev.vision-inspection");
                assertThat(row.getString("registered_by")).isEqualTo(principal);
                assertThat(row.getLong("revocation_epoch")).isZero();
                assertThat(row.getObject("revoked_at")).isNull();
                assertThat(row.next()).isFalse();
            }
        }
    }

    private static void assertPersistedBundleRecord(String tenant, String principal, String workspace,
            String artifactId, String version, String sha, String consent, String clock, String provenance,
            Instant expiry) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.prepareStatement("SELECT source_version,source_sha256,principal_id,"
                        + "source_owner_id,source_workspace_id,source_kind,human_consent_disposition,"
                        + "consent_decision_id,allowed_operations_csv,allowed_purposes_csv,"
                        + "allowed_operation_purpose_pairs_csv,allowed_regions_csv,allowed_provider_retentions_csv,"
                        + "source_clock_evidence_ref,provenance_ref,expires_at,registered_by,revocation_epoch,revoked_at "
                        + "FROM media_source_records WHERE tenant_id=? AND artifact_id=? AND source_version=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, version);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("source_version")).isEqualTo(version);
                assertThat(row.getString("source_sha256")).isEqualTo(sha);
                assertThat(row.getString("principal_id")).isEqualTo(principal);
                assertThat(row.getString("source_owner_id")).isEqualTo(principal);
                assertThat(row.getString("source_workspace_id")).isEqualTo(workspace);
                assertThat(row.getString("source_kind")).isEqualTo("THIRD_PARTY");
                assertThat(row.getString("human_consent_disposition")).isEqualTo("REQUIRED");
                assertThat(row.getString("consent_decision_id")).isEqualTo(consent);
                assertThat(row.getString("allowed_operations_csv").split(","))
                        .containsExactlyInAnyOrder("media.operation-slice.attach-source-asset",
                                "media.operation.action.submit-render");
                assertThat(row.getString("allowed_purposes_csv").split(","))
                        .containsExactlyInAnyOrder("media.project.source-asset.attach", "media.recording.render");
                assertThat(row.getString("allowed_operation_purpose_pairs_csv")).isEqualTo("PAIR_V1:"
                        + "media.operation-slice.attach-source-asset=media.project.source-asset.attach,"
                        + "media.operation.action.submit-render=media.recording.render");
                assertThat(row.getString("allowed_regions_csv")).isEqualTo("local-dev");
                assertThat(row.getString("allowed_provider_retentions_csv")).isEqualTo("NONE");
                assertThat(row.getString("source_clock_evidence_ref")).isEqualTo(clock);
                assertThat(row.getString("provenance_ref")).isEqualTo(provenance);
                assertThat(row.getLong("expires_at")).isEqualTo(expiry.toEpochMilli());
                assertThat(row.getString("registered_by")).isEqualTo(principal);
                assertThat(row.getLong("revocation_epoch")).isZero();
                assertThat(row.getObject("revoked_at")).isNull();
                assertThat(row.next()).isFalse();
            }
        }
    }

    private record CommandResult(int exitCode, String output) { }
}
