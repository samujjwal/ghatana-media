package com.ghatana.media.integration;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-06 fail-closed real-process slice: a real launcher process (Testcontainers PostgreSQL + LocalStack S3) receives
 * an exact-version, catalog-licensed Big Buck Bunny request while no Document Intelligence v1 gateway is configured.
 * A scoped product OIDC registrar registers the source only from its exact digest and catalog provenance; the journey
 * then verifies typed DI UNAVAILABLE without local fallback or answer registration, including after launcher restart.
 * The companion test separately preserves the synthetic-identity denial regression. These local TEST identities do
 * not establish production qualification.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevGroundedAnswerRestartIT {
    private static final String LICENSE_CATALOG = "config/development/verified-source-license-catalog.json";
    private static final String BBB_CATALOG_ENTRY = "blender-big-buck-bunny-j19-degraded-source";
    private static final String BBB_PREPARED_SOURCE =
            "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/prepared/"
                    + "big-buck-bunny-02401-02448-24fps-h264-crf32.mp4";
    private static final String ANSWERS = "/dev/v1/grounded-answers";
    private static final String QUESTION = "What title is printed on the slide?";
    private static final String BBB_QUESTION = "Describe the visible scene.";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void missingDocumentIntelligenceFailsClosedAcrossLauncherRestart() throws Exception {
        String ffprobe = System.getenv("MEDIA_DEV_RENDER_FFPROBE");
        Assumptions.assumeTrue(ffprobe != null && !ffprobe.isBlank(),
                "SKIPPED: MEDIA_DEV_RENDER_FFPROBE absent");

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-licensed-grounded-" + run;
        String ownerSubject = "licensed-grounded-owner-" + run;
        String bucket = "media-dev-grounded-" + run;
        String schema = "media_dev_grounded_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-grounded-services-");
        Path log = Files.createTempFile("media-dev-grounded-process-", ".log");
        Path work = Files.createTempDirectory("media-grounded-di-unavailable-it-");
        Path repo = mediaRepositoryRoot();
        Path catalogFile = repo.resolve(LICENSE_CATALOG);
        Path sourceFile = repo.resolve(BBB_PREPARED_SOURCE);
        Path registrarSecret = work.resolve("product-license-registrar.secret");
        Process launcher = null;
        MediaDevIssuerHeadlessAuthFixture auth = null;
        try {
            assertThat(catalogFile).isRegularFile();
            assertThat(sourceFile).isRegularFile();
            JsonNode catalog = JSON.readTree(Files.readAllBytes(catalogFile));
            JsonNode catalogEntry = findCatalogEntry(catalog, BBB_CATALOG_ENTRY);
            byte[] mp4 = Files.readAllBytes(sourceFile);
            String sourceSha256 = sha256(mp4);
            assertThat(sourceSha256).isEqualTo(catalogEntry.path("preparedArtifactSha256").asString());
            assertThat(catalogEntry.path("catalogVersion").asString()).isEqualTo("1.3");
            assertThat(catalogEntry.path("sourceOwner").asString()).isEqualTo("Blender Foundation");
            assertThat(catalogEntry.path("licenseId").asString()).isEqualTo("CC-BY-3.0");
            assertThat(catalogEntry.path("allowedProcessingPurposes").toString()).contains("grounded-answer");

            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }

            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, work.resolve("shared-auth"), run, tenant,
                    ownerSubject, java.util.Set.of("media.operation.multimodal-analysis.v1"));
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "postgresql-media-source-authorization");
            environment.put("MEDIA_LICENSE_SOURCE_CATALOG_FILE", catalogFile.toAbsolutePath().toString());
            environment.put("MEDIA_LICENSE_EVIDENCE_ROOT", repo.toAbsolutePath().toString());
            environment.put("MEDIA_LOCAL_VISION_MODELS_ROOT",
                    work.resolve("unavailable-models").toAbsolutePath().toString());
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_URL", "http://127.0.0.1:1");
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_TOKEN", "unused-test-token-for-local-guard");
            environment.put("MEDIA_LOCAL_VISION_TIMEOUT_SECONDS", "480");
            environment.put("MEDIA_LOCAL_MODEL_ROOT", work.resolve("unavailable-stt-models").toAbsolutePath().toString());
            environment.put("MEDIA_WHISPER_CPP_BIN", work.resolve("unavailable-whisper").toAbsolutePath().toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe);
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            auth.configure(environment);
            String registrarSubject = "grounded-product-license-registrar-" + run;
            assertThat(registrarSubject).isNotEqualTo(ownerSubject);
            auth.configureProductLicenseRegistrar(environment, registrarSubject, registrarSecret);

            String token = auth.token(List.of("media:artifact:create", "media:artifact:write",
                    "media:artifact:read", "media:job:create", "media:job:read",
                    "media:project:dev:create", "media:project:dev:read", "media:project:dev:write"));
            launcher = startLicensedProductLauncher(classpath, environment, log);
            awaitLauncher(launcher, port, log);
            auth.selectWorkspaceContext(port, token);

            String sourceId = uploadLicensedSource(port, tenant, auth.principal(), token, run,
                    "big-buck-bunny.mp4", mp4, BBB_CATALOG_ENTRY, "1.3");
            StoredArtifact source = storedArtifact(POSTGRES, tenant, auth.principal(), sourceId);
            assertThat(source.versionId()).isNotBlank();
            assertThat(source.sha256()).isEqualTo(sourceSha256);
            assertThat(s3Bytes(LOCALSTACK, bucket, source)).containsExactly(mp4);
            SideEffectCounts before = sideEffectCounts(tenant, bucket);
            assertThat(before).isEqualTo(new SideEffectCounts(1, 0, 0, 0, 1));

            JsonNode rights = get(port, tenant, token, "/dev/v1/rights/artifacts/" + sourceId
                    + "/versions/" + source.versionId() + "/attestations", 200);
            String attestationId = assertLicensedSourceRights(rights, sourceId, source.versionId(), sourceSha256,
                    catalogEntry, auth, "grounded-product-license-registrar-" + run);
            String requestId = "grounded-" + run;
            Map<String, Object> body = Map.of("requestId", requestId, "artifactId", sourceId,
                    "artifactVersionId", source.versionId(), "question", BBB_QUESTION);

            // The independently verified public-license registration admits this exact version/purpose. With no DI
            // gateway configured, the request must fail closed before local OCR/model dispatch or answer storage.
            HttpResponse<String> unavailable = send(port, tenant, token, "POST", ANSWERS,
                    JSON.writeValueAsString(body));
            assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
            assertThat(unavailable.body()).contains("GROUNDED_UNAVAILABLE", "DOCUMENT_INTELLIGENCE",
                    "UNAVAILABLE", "no local OCR fallback");
            assertThat(sideEffectCounts(tenant, bucket))
                    .as("missing DI must not create output artifacts, jobs, attempts, or S3 objects").isEqualTo(before);
            assertThat(groundedRows(tenant)).as("missing DI never registers a grounded answer").isZero();

            // Both the exact license admission and the missing DI binding survive a real launcher restart.
            stopLauncher(launcher);
            launcher = startLicensedProductLauncher(classpath, environment, log);
            awaitLauncher(launcher, port, log);
            token = auth.token(List.of("media:artifact:create", "media:artifact:write",
                    "media:artifact:read", "media:job:create", "media:job:read",
                    "media:project:dev:create", "media:project:dev:read", "media:project:dev:write"));
            auth.selectWorkspaceContext(port, token);
            JsonNode restartedRights = get(port, tenant, token, "/dev/v1/rights/artifacts/" + sourceId
                    + "/versions/" + source.versionId() + "/attestations", 200);
            assertThat(assertLicensedSourceRights(restartedRights, sourceId, source.versionId(), sourceSha256,
                    catalogEntry, auth, "grounded-product-license-registrar-" + run)).isEqualTo(attestationId);
            assertExactSource(POSTGRES, LOCALSTACK, bucket, tenant, auth.principal(), sourceId, source, mp4);
            HttpResponse<String> retried = send(port, tenant, token, "POST", ANSWERS, JSON.writeValueAsString(body));
            assertThat(retried.statusCode()).as(retried.body()).isEqualTo(503);
            assertThat(retried.body()).contains("GROUNDED_UNAVAILABLE", "DOCUMENT_INTELLIGENCE", "UNAVAILABLE");
            assertThat(sideEffectCounts(tenant, bucket)).isEqualTo(before);
            assertThat(groundedRows(tenant)).as("retry after restart still has no answer side effect").isZero();
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (auth != null) auth.close();
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            deleteTree(work);
            Files.deleteIfExists(log);
        }
    }

    @Test
    void syntheticDevIdentityCannotAttestSourceAndDenialSurvivesLauncherRestart() throws Exception {
        String ffmpeg = System.getenv("MEDIA_DEV_RENDER_FFMPEG");
        String ffprobe = System.getenv("MEDIA_DEV_RENDER_FFPROBE");
        Assumptions.assumeTrue(ffmpeg != null && !ffmpeg.isBlank() && ffprobe != null && !ffprobe.isBlank(),
                "SKIPPED: MEDIA_DEV_RENDER_FFMPEG/FFPROBE absent");

        Path work = Files.createTempDirectory("media-grounded-rights-denial-it-");
        writeSceneFrame(work.resolve("frame.png"));
        byte[] sourceBytes = videoOnly(ffmpeg, work, "source.mp4");
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-grounded-denial-" + run;
        String principal = "media-dev-grounded-denial-" + run;
        String bucket = "media-dev-grounded-denial-" + run;
        String schema = "media_dev_grounded_denial_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-grounded-denial-services-");
        Path log = Files.createTempFile("media-dev-grounded-denial-process-", ".log");
        Process launcher = null;
        try {
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }

            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_OIDC_REQUIRED", "false");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg);
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe);
            environment.put("MEDIA_LOCAL_VISION_MODELS_ROOT",
                    work.resolve("unavailable-models").toAbsolutePath().toString());
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_URL", "http://127.0.0.1:1");
            environment.put("MEDIA_LOCAL_VISION_SIDECAR_TOKEN", "unused-test-token-for-local-guard");
            environment.put("MEDIA_LOCAL_VISION_TIMEOUT_SECONDS", "480");
            environment.put("MEDIA_LOCAL_MODEL_ROOT", work.resolve("unavailable-stt-models").toAbsolutePath().toString());
            environment.put("MEDIA_WHISPER_CPP_BIN", work.resolve("unavailable-whisper").toAbsolutePath().toString());
            launcher = startDevOnlyLauncher(classpath, environment, log);
            awaitLauncher(launcher, port, log);

            // This DEV token is deliberately not a verified human Explorer OIDC session.
            String token = issueDevToken(tenant, principal);
            String sourceId = upload(port, tenant, principal, token, run + "-source", "source.mp4", "video/mp4",
                    sourceBytes);
            StoredArtifact sourceBefore = storedArtifact(POSTGRES, tenant, principal, sourceId);
            assertThat(sourceBefore.sha256()).isEqualTo(sha256(sourceBytes));
            SideEffectCounts before = sideEffectCounts(tenant, bucket);
            assertThat(before.artifacts()).as("only the uploaded source exists before the denied request").isEqualTo(1);
            assertThat(before.jobs()).isZero();
            assertThat(before.attempts()).isZero();
            assertThat(before.answers()).isZero();
            assertThat(before.objects()).isPositive();

            Map<String, Object> declaration = Map.of("artifactId", sourceId,
                    "artifactVersionId", sourceBefore.versionId(), "statementKind", "MEDIA_RIGHTS",
                    "scopes", List.of("PROCESSING"),
                    "basis", "TEST: generated integration source; this synthetic DEV identity asserts no ownership");
            assertSyntheticAttestationRefused(port, tenant, token, declaration);
            assertRightsRemainDenied(port, tenant, token, sourceId, sourceBefore.versionId());
            assertThat(sideEffectCounts(tenant, bucket)).as("rejected attestation and denied request have no effects")
                    .isEqualTo(before);
            assertExactSource(POSTGRES, LOCALSTACK, bucket, tenant, principal, sourceId, sourceBefore, sourceBytes);

            // Restart the actual launcher over the same PostgreSQL/S3 state and read back the exact denial.
            stopLauncher(launcher);
            launcher = startDevOnlyLauncher(classpath, environment, log);
            awaitLauncher(launcher, port, log);
            token = issueDevToken(tenant, principal);
            assertRightsRemainDenied(port, tenant, token, sourceId, sourceBefore.versionId());
            assertSyntheticAttestationRefused(port, tenant, token, declaration);
            assertRightsRemainDenied(port, tenant, token, sourceId, sourceBefore.versionId());
            assertThat(sideEffectCounts(tenant, bucket)).as("denial remains side-effect-free after restart")
                    .isEqualTo(before);
            assertExactSource(POSTGRES, LOCALSTACK, bucket, tenant, principal, sourceId, sourceBefore, sourceBytes);
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            deleteTree(work);
            Files.deleteIfExists(log);
        }
    }

    // ---- helpers ----

    private static String uploadLicensedSource(int port, String tenant, String principal, String token,
            String run, String fileName, byte[] bytes, String catalogEntryId, String catalogVersion) throws Exception {
        String digest = sha256(bytes);
        Map<String, Object> requestBody = Map.of(
                "tenantId", tenant, "principalId", principal, "fileName", fileName,
                "contentType", "video/mp4", "expectedSizeBytes", bytes.length, "expectedSha256", digest,
                "classification", "INTERNAL", "retention", "P30D",
                "metadata", Map.of("fixture", "licensed-product-ingestion-integration"));
        HttpResponse<String> begin = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/v1/artifacts/uploads"))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                .header("Idempotency-Key", "grounded-licensed-source-" + run)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(requestBody),
                        java.nio.charset.StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(begin.statusCode()).as(begin.body()).isEqualTo(201);
        String uploadId = JSON.readTree(begin.body()).path("uploadId").asString();
        assertThat(uploadId).isNotBlank();

        HttpResponse<String> chunk = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/api/v1/artifacts/uploads/" + uploadId + "/chunks/0"))
                .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(chunk.statusCode()).as(chunk.body()).isEqualTo(200);

        HttpResponse<String> completed = send(port, tenant, token, "POST",
                "/api/v1/artifacts/uploads/" + uploadId + "/complete", "");
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(201);
        JsonNode artifact = JSON.readTree(completed.body());
        assertThat(artifact.path("sha256").asString()).isEqualTo(digest);
        return artifact.path("artifactId").asString();
    }

    private static String assertLicensedSourceRights(JsonNode rights, String artifactId, String versionId,
            String digest, JsonNode catalogEntry, MediaDevIssuerHeadlessAuthFixture auth, String registrarSubject) {
        assertThat(rights.path("attestations")).hasSize(1);
        JsonNode attestation = rights.path("attestations").get(0);
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("artifactId").asString()).isEqualTo(artifactId);
        assertThat(attestation.path("artifactVersionId").asString()).isEqualTo(versionId);
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(digest);
        assertThat(attestation.path("scopes").toString()).contains("PROCESSING");
        String registrarPrincipal = com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(
                auth.issuer(), registrarSubject);
        assertThat(attestation.path("attestingPrincipalId").asString()).isEqualTo(registrarPrincipal);
        assertThat(registrarPrincipal).isNotEqualTo(auth.principal());

        JsonNode provenance = attestation.path("licenseProvenance");
        assertThat(provenance.path("catalogEntryId").asString()).isEqualTo(catalogEntry.path("id").asString());
        assertThat(provenance.path("catalogVersion").asString())
                .isEqualTo(catalogEntry.path("catalogVersion").asString());
        assertThat(provenance.path("artifactOwnerPrincipalId").asString()).isEqualTo(auth.principal());
        assertThat(provenance.path("workspaceId").asString()).isEqualTo(auth.workspace());
        assertThat(provenance.path("sourceOwner").asString()).isEqualTo("Blender Foundation");
        assertThat(provenance.path("publisher").asString()).isEqualTo("Xiph.org");
        assertThat(provenance.path("licenseId").asString()).isEqualTo("CC-BY-3.0");
        assertThat(provenance.path("licenseVersion").asString()).isEqualTo("3.0 Unported");
        assertThat(provenance.path("sourceUrl").asString()).isEqualTo(catalogEntry.path("sourceUrl").asString());
        assertThat(provenance.path("verificationEvidenceRef").asString())
                .isEqualTo(catalogEntry.path("verificationEvidenceRef").asString());
        assertThat(provenance.path("verificationEvidenceSha256").asString())
                .isEqualTo(catalogEntry.path("verificationEvidenceSha256").asString());
        assertThat(provenance.path("preparationManifestRef").asString())
                .isEqualTo(catalogEntry.path("preparationManifestRef").asString());
        assertThat(provenance.path("preparationManifestSha256").asString())
                .isEqualTo(catalogEntry.path("preparationManifestSha256").asString());
        assertThat(provenance.path("preparedArtifactSha256").asString()).isEqualTo(digest);
        assertThat(provenance.path("requiredAttribution").asString())
                .contains("Blender Foundation", "CC BY 3.0", "Changes made");
        assertThat(provenance.path("allowedProcessingPurposes").toString()).contains("grounded-answer");
        assertThat(rights.path("processingAdmissionByPurpose").path("grounded-answer")
                .path("verdict").asString()).isEqualTo("ADMITTED");
        return attestation.path("attestationId").asString();
    }

    private static JsonNode findCatalogEntry(JsonNode catalog, String entryId) {
        for (JsonNode entry : catalog.path("entries")) {
            if (entryId.equals(entry.path("id").asString())) return entry;
        }
        throw new AssertionError("verified source-license catalog lacks expected entry " + entryId);
    }

    private static Process startLicensedProductLauncher(String classpath, Map<String, String> environment, Path log)
            throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath,
                "com.ghatana.media.launcher.MediaLauncher");
        builder.environment().keySet().removeIf(name -> name.startsWith("MEDIA_DEV_LICENSE_")
                || name.startsWith("MEDIA_LICENSE_"));
        builder.environment().putAll(environment);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        return builder.start();
    }

    private static Process startDevOnlyLauncher(String classpath, Map<String, String> environment, Path log)
            throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath,
                "com.ghatana.media.launcher.MediaLauncher");
        builder.environment().keySet().removeIf(name -> name.startsWith("MEDIA_OIDC_")
                || name.startsWith("MEDIA_LICENSE_") || name.startsWith("MEDIA_DEV_LICENSE_"));
        builder.environment().putAll(environment);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        return builder.start();
    }

    private static Path mediaRepositoryRoot() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(root.resolve(LICENSE_CATALOG))) {
            root = root.getParent();
            if (root == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return root;
    }

    private static String attest(int port, String tenant, String token, String artifactId, String version, String label)
            throws Exception {
        return post(port, tenant, token, "/dev/v1/rights/attestations", Map.of("artifactId", artifactId,
                "artifactVersionId", version, "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                "basis", "TEST: synthetic source generated by the integration test (" + label + ")"), 201)
                .path("attestationId").asString();
    }

    private static int groundedRows(String tenant) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND metadata_json LIKE '%groundedSchema%'")) {
            statement.setString(1, tenant);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private record SideEffectCounts(int artifacts, int jobs, int attempts, int answers, int objects) { }

    private static int tenantRows(String tenant, String table) throws Exception {
        if (!List.of("media_artifacts", "media_processing_jobs", "media_processing_attempts").contains(table)) {
            throw new IllegalArgumentException("unsupported integration readback table");
        }
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var statement = connection.prepareStatement("SELECT count(*) FROM " + table + " WHERE tenant_id=?")) {
            statement.setString(1, tenant);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static SideEffectCounts sideEffectCounts(String tenant, String bucket) throws Exception {
        return new SideEffectCounts(tenantRows(tenant, "media_artifacts"),
                tenantRows(tenant, "media_processing_jobs"), tenantRows(tenant, "media_processing_attempts"),
                groundedRows(tenant), bucketObjectCount(bucket));
    }

    private static int bucketObjectCount(String bucket) {
        try (var s3 = s3(LOCALSTACK)) {
            return Math.toIntExact(s3.listObjectsV2(builder -> builder.bucket(bucket)).contents().size());
        }
    }

    private static void assertSyntheticAttestationRefused(int port, String tenant, String token,
            Map<String, Object> declaration) throws Exception {
        HttpResponse<String> response = send(port, tenant, token, "POST", "/dev/v1/rights/attestations",
                JSON.writeValueAsString(declaration));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asString())
                .isEqualTo("HUMAN_ATTESTER_REQUIRED");
    }

    private static void assertRightsRemainDenied(int port, String tenant, String token, String artifactId,
            String version) throws Exception {
        JsonNode rights = get(port, tenant, token,
                "/dev/v1/rights/artifacts/" + artifactId + "/versions/" + version + "/attestations", 200);
        assertThat(rights.path("attestations")).isEmpty();
        assertThat(rights.path("admission").path("PROCESSING").path("verdict").asString()).isEqualTo("DENIED");
        HttpResponse<String> answer = send(port, tenant, token, "POST", ANSWERS,
                JSON.writeValueAsString(Map.of("requestId", "denied-grounded-" + artifactId,
                        "artifactId", artifactId, "artifactVersionId", version, "question", QUESTION)));
        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(403);
        assertThat(answer.body()).contains("RIGHTS_DENIED");
    }

    private static void assertExactSource(PostgreSQLContainer<?> postgres, LocalStackContainer localstack,
            String bucket, String tenant, String principal, String artifactId, StoredArtifact expected,
            byte[] expectedBytes) throws Exception {
        StoredArtifact readback;
        readback = storedArtifact(postgres, tenant, principal, artifactId);
        assertThat(readback).isEqualTo(expected);
        assertThat(readback.sha256()).isEqualTo(sha256(expectedBytes));
        assertThat(s3Bytes(localstack, bucket, readback)).containsExactly(expectedBytes);
    }

    private static byte[] videoOnly(String ffmpeg, Path work, String name) throws Exception {
        Path output = work.resolve(name);
        Process process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-y", "-loop", "1",
                "-framerate", "5", "-i", work.resolve("frame.png").toString(), "-t", "2", "-c:v", "libx264",
                "-pix_fmt", "yuv420p", output.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(process.waitFor(2, TimeUnit.MINUTES)).isTrue();
        assertThat(process.exitValue()).as("ffmpeg must build the video fixture").isZero();
        return Files.readAllBytes(output);
    }

    /** A title in text plus a red square and a blue circle, rendered with Java2D. */
    private static void writeSceneFrame(Path out) throws Exception {
        var image = new java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, 640, 360);
            g.setColor(new java.awt.Color(220, 30, 30));
            g.fillRect(50, 150, 200, 170);
            g.setColor(new java.awt.Color(30, 60, 220));
            g.fillOval(360, 150, 200, 170);
            g.setColor(java.awt.Color.BLACK);
            g.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 54));
            g.drawString("QUARTERLY REPORT", 50, 90);
        } finally {
            g.dispose();
        }
        javax.imageio.ImageIO.write(image, "png", out.toFile());
    }

    /** Bounded launcher startup wait with a log tail on failure. */
    private static void awaitLauncher(Process process, int port, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) break;
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health/ready")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (java.io.IOException ignored) { }
            Thread.sleep(500);
        }
        List<String> lines = Files.readAllLines(log);
        System.out.println("GROUNDED-IT launcher not ready (alive=" + process.isAlive() + "); log tail:\n"
                + String.join("\n", lines.subList(Math.max(0, lines.size() - 60), lines.size())));
        throw new AssertionError("MediaLauncher did not become ready");
    }


}
