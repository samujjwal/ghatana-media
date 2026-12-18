package com.ghatana.media.integration;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Source-free J-06 boundary check. Synthetic bytes establish no source rights or model qualification. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevMultimodalAdmissionIT {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void unqualifiedCanonicalCrossModalRequestCreatesNoEffectsAcrossRestart() throws Exception {
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-mm-admission-" + run;
        String bucket = "media-mm-admission-" + run;
        String schema = "media_dev_mm_admission_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path work = Files.createTempDirectory("media-mm-admission-");
        Path services = Files.createTempDirectory("media-mm-services-");
        Path log = Files.createTempFile("media-mm-process-", ".log");
        Process launcher = null;
        MediaDevIssuerHeadlessAuthFixture auth = null;
        try {
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            String operation = "media.operation.capability.media-multimodal-analyze-cross-modal";
            auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, work, run, tenant, "mm-owner-" + run,
                    Set.of());
            Map<String, String> env = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            auth.configure(env);
            String token = auth.ownerToken();
            launcher = startLauncher(classpath, env, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);
            byte[] bytes = solidPng(0xff336699);
            String artifactId = upload(port, tenant, auth.principal(), token, run, "source.png", "image/png", bytes);
            var source = storedArtifact(POSTGRES, tenant, auth.principal(), artifactId);
            String digest = sha256(bytes);
            assertThat(source.sha256()).isEqualTo(digest);
            var children = List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("speech", JobType.SPEECH_TO_TEXT,
                            artifactId, "sha256:" + digest, digest, "", Map.of()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            artifactId, "sha256:" + digest, digest, "", Map.of()));
            var spec = new MultimodalOperationSpec(MultimodalOperationSpec.SPEC_VERSION,
                    "media.multimodal.analyze.cross-modal", operation, 1, artifactId, "sha256:" + digest,
                    digest, children, new MultimodalOperationSpec.SourceClockBinding(
                            "fixture-clock-evidence", 16000, 0, "fixture-clock", 16000),
                    Map.of("sourceVersionId", source.versionId(),
                            "childVersionIds", Map.of("speech", source.versionId(), "vision", source.versionId()),
                            "analysisRequest", Map.of("dimensions", List.of("speech", "vision"),
                                    "criteria", Map.of("subjectRefs", List.of("fixture-subject"),
                                            "analysisMethodRef", "fixture-method", "profileRef", "fixture-profile",
                                            "configurationDigest", "sha256:" + "a".repeat(64),
                                            "purposeRef", "fixture-purpose"))));
            var body = new HashMap<String, Object>();
            body.put("requestId", "mm-refusal-" + run);
            body.put("tenantId", tenant);
            body.put("principalId", auth.principal());
            body.put("correlationId", "corr-" + run);
            body.put("artifactId", artifactId);
            body.put("expectedArtifactVersion", "sha256:" + digest);
            body.put("jobType", "MULTIMODAL");
            body.put("providerHint", "");
            body.put("parameters", Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()));
            body.put("canonicalTargetOperationRef", operation);
            body.put("canonicalTargetOperationVersion", 1);
            for (int pass = 0; pass < 2; pass++) {
                var response = send(port, tenant, token, "POST", "/api/v1/jobs", JSON.writeValueAsString(body));
                assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
                assertThat(response.body()).contains("MEDIA_CAPABILITY_NOT_ADMITTED");
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                     var statement = connection.prepareStatement(
                             "SELECT (SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=?), "
                             + "(SELECT COUNT(*) FROM media_processing_attempts WHERE tenant_id=?), "
                             + "(SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=?)")) {
                    for (int index = 1; index <= 3; index++) statement.setString(index, tenant);
                    try (var rows = statement.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getInt(1)).isZero();
                        assertThat(rows.getInt(2)).isZero();
                        assertThat(rows.getInt(3)).isEqualTo(1);
                    }
                }
                if (pass == 0) {
                    stopLauncher(launcher);
                    launcher = startLauncher(classpath, env, log);
                    awaitReady(launcher, port, log);
                    token = auth.ownerToken();
                    auth.selectWorkspaceContext(port, token);
                }
            }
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
}
