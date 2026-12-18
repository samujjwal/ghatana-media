package com.ghatana.media.integration;

import com.ghatana.stt.core.grpc.proto.STTServiceGrpc;
import com.ghatana.stt.core.grpc.proto.TranscribeRequest;
import com.ghatana.stt.core.grpc.proto.TranscribeResponse;
import com.google.protobuf.ByteString;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.grpc.ClientInterceptors;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.stub.MetadataUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Real isolated DEV unary STT over mTLS, with exact source, current rights and durable replay. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevCanonicalSttUnaryIT {
    @Container private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);
    private static final String SOURCE_SHA = "635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef";
    private static final String CATALOG = "media-verified-generated-j03-stock-speech-v1";

    private static String transportToken(String secret, String principal, String tenant) throws Exception {
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .subject(principal).claim("tenantId", tenant).claim("roles", List.of("av:user"))
                .expirationTime(Date.from(Instant.now().plusSeconds(1800))).build());
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static STTServiceGrpc.STTServiceBlockingStub stub(ManagedChannel channel, String jwt, String oidc) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + jwt);
        headers.put(Metadata.Key.of("x-media-oidc-authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + oidc);
        return STTServiceGrpc.newBlockingStub(ClientInterceptors.intercept(channel,
                MetadataUtils.newAttachHeadersInterceptor(headers))).withDeadlineAfter(120, TimeUnit.SECONDS);
    }

    private static void denied(STTServiceGrpc.STTServiceBlockingStub stub, TranscribeRequest request,
            Status.Code expected) {
        assertThatThrownBy(() -> stub.transcribe(request)).isInstanceOfSatisfying(StatusRuntimeException.class,
                error -> assertThat(error.getStatus().getCode()).isEqualTo(expected));
    }

    private record Publication(String state, long fence, int attempts, String outputs, long artifactCount) { }

    private static Publication publication(String tenant, String principal, String requestId) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("SELECT state,lease_token,attempts,outputs_json "
                     + "FROM media_dev_request_ledger WHERE tenant_id=? AND principal_id=? "
                     + "AND lane='speech.transcribe' AND request_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, requestId);
            String state, outputs;
            long fence;
            int attempts;
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("exact durable STT request").isTrue();
                state = row.getString(1);
                fence = row.getLong(2);
                attempts = row.getInt(3);
                outputs = row.getString(4);
                assertThat(row.next()).isFalse();
            }
            try (var count = connection.prepareStatement(
                    "SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=?")) {
                count.setString(1, tenant);
                count.setString(2, principal);
                try (var row = count.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    return new Publication(state, fence, attempts, outputs, row.getLong(1));
                }
            }
        }
    }

    private static String productRegistrarToken(Map<String, String> env) throws Exception {
        String secret = Files.readString(Path.of(env.get("MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE")));
        String form = "grant_type=client_credentials&client_id=media-license-registrar&client_secret="
                + java.net.URLEncoder.encode(secret, StandardCharsets.UTF_8);
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create(env.get("MEDIA_LICENSE_REGISTRAR_TOKEN_URL")))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("isolated product registrar token").isEqualTo(200);
        return JSON.readTree(response.body()).path("access_token").asString();
    }

    @Test
    void exactLicensedSourcePublishesOnceAndRevocationDeniesReplay() throws Exception {
        String tinyRoot = System.getenv("MEDIA_WHISPER_TINY_ROOT");
        assumeTrue(tinyRoot != null && !tinyRoot.isBlank(), "Set the verified private DEV Tiny bundle root");
        Path tiny = Path.of(tinyRoot).toRealPath();
        assertThat(Files.isRegularFile(tiny.resolve("models/whisper-tiny-multilingual/manifest.json"))).isTrue();
        assertThat(Files.isExecutable(tiny.resolve("runtimes/whisper-tiny-v1/whisper-cli"))).isTrue();
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve(
                "examples/media-reference-pack/j03-generated-stock-v1/manifest.json"))) root = root.getParent();
        assertThat(root).as("media repository root").isNotNull();
        byte[] wav = Files.readAllBytes(root.resolve("examples/media-reference-pack/j03-generated-stock-v1/stock-speech.wav"));
        assertThat(sha256(wav)).isEqualTo(SOURCE_SHA);

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-stt-unary-" + run;
        String bucket = "media-stt-unary-" + run;
        String schema = "media_dev_stt_unary_" + run;
        Path work = Files.createTempDirectory("media-stt-unary-");
        Path services = Files.createDirectories(work.resolve("services"));
        Process launcher = null;
        ManagedChannel channel = null;
        boolean bucketCreated = false;
        boolean passed = false;
        try (var httpSocket = new java.net.ServerSocket(0); var grpcSocket = new java.net.ServerSocket(0);
             var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services.resolve("shared-auth"),
                run, tenant, "stt-unary-owner-" + run, Set.of("media.operation.artifact.derive.v1",
                        "media.operation.transcription-submission.v1"))) {
            int port = httpSocket.getLocalPort(), grpcPort = grpcSocket.getLocalPort();
            String token = auth.token(List.of("media:artifact:create", "media:artifact:write",
                    "media:artifact:read", "media:artifact:derive", "media:project:dev:read",
                    "media:project:dev:write"), 900);
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
                bucketCreated = true;
            }
            installDescriptors(services);
            String classpath = services + java.io.File.pathSeparator + System.getProperty("media.child.classpath", "");
            assertThat(System.getProperty("media.child.classpath", "")).isNotBlank();
            var env = environment(POSTGRES, LOCALSTACK, bucket, port, schema);
            env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            env.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            env.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            env.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "postgresql-media-source-authorization");
            env.put("MEDIA_WHISPER_MODEL_ROOT", tiny.toString());
            env.put("MEDIA_WHISPER_DEV_MODEL_KEY", "whisper-tiny-multilingual");
            env.put("MEDIA_WHISPER_CPP_BIN", tiny.resolve("runtimes/whisper-tiny-v1/whisper-cli").toString());
            env.put("MEDIA_WHISPER_CPP_THREADS", "4");
            env.put("MEDIA_DEV_SPEECH_TIMEOUT_SECONDS", "90");
            env.put("MEDIA_DEV_REQUEST_LEDGER", "postgresql");
            env.put("MEDIA_LICENSE_SOURCE_CATALOG_FILE", root.resolve("config/development/verified-source-license-catalog.json").toString());
            env.put("MEDIA_LICENSE_EVIDENCE_ROOT", root.toString());
            Path cert = root.resolve("libs/common/src/test/resources/tls/rotation-a-cert.pem");
            Path key = Files.copy(root.resolve("libs/common/src/test/resources/tls/rotation-a-key.pem"),
                    services.resolve("speech-test-key.pem"));
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
            String secret = UUID.randomUUID() + "-" + UUID.randomUUID();
            env.put("AV_JWT_SECRET", secret);
            env.put("MEDIA_DEV_SPEECH_GRPC_PORT", Integer.toString(grpcPort));
            env.put("MEDIA_DEV_SPEECH_GRPC_TRUST_ROOTS", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_CERT", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_KEY", key.toString());
            auth.configure(env);
            auth.configureProductLicenseRegistrar(env, "stt-unary-registrar-" + run, work.resolve("registrar.secret"));
            auth.configureLicenseRegistrar(env, "stt-unary-derived-registrar-" + run,
                    work.resolve("derived-registrar.secret"));
            Path options = auth.writeJavaOptionsArgFile(services.resolve("launcher-private.jvmargs"));
            env.remove("JAVA_TOOL_OPTIONS");
            Path log = work.resolve("launcher.log");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var builder = new ProcessBuilder(java, "@" + options, "-cp", classpath,
                    "com.ghatana.media.launcher.MediaLauncher").redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            builder.environment().putAll(env);
            for (String name : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
                builder.environment().remove(name);
            }
            httpSocket.close();
            grpcSocket.close();
            launcher = builder.start();
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);
            String sourceId = upload(port, tenant, auth.principal(), token, run, "stock-speech.wav", "audio/wav", wav);
            var source = storedArtifact(POSTGRES, tenant, auth.principal(), sourceId);
            assertThat(source.sha256()).isEqualTo(SOURCE_SHA);
            var rights = get(port, tenant, token, "/dev/v1/rights/artifacts/" + sourceId
                    + "/versions/" + source.versionId() + "/attestations", 200);
            assertThat(rights.path("processingAdmissionByPurpose").path("transcription").path("verdict").asString())
                    .isEqualTo("ADMITTED");
            String attestation = rights.path("attestations").get(0).path("attestationId").asString();
            channel = Grpc.newChannelBuilderForAddress("localhost", grpcPort,
                    TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                            .keyManager(cert.toFile(), key.toFile()).build()).build();
            var client = stub(channel, transportToken(secret, auth.principal(), tenant), token);
            var request = TranscribeRequest.newBuilder().setTenantId(tenant).setWorkspaceId(auth.workspace())
                    .setRequestId("stt-unary-" + run).setArtifactId(sourceId)
                    .setArtifactVersionId(source.versionId()).setLanguage("en").build();
            denied(client, request.toBuilder().setTenantId("other-tenant").build(), Status.Code.PERMISSION_DENIED);
            denied(client, request.toBuilder().setWorkspaceId("other-workspace").build(), Status.Code.PERMISSION_DENIED);
            denied(client, request.toBuilder().setArtifactVersionId("missing-version").build(), Status.Code.NOT_FOUND);
            denied(client, request.toBuilder().clearRequestId().build(), Status.Code.INVALID_ARGUMENT);
            denied(client, request.toBuilder().setAudioData(ByteString.copyFrom(wav)).build(), Status.Code.INVALID_ARGUMENT);
            TranscribeResponse result = client.transcribe(request);
            assertThat(result.getText()).isNotBlank();
            assertThat(result.getModelUsed()).isNotBlank();
            assertThat(result.getLanguage()).isEqualTo("en");
            assertThat(result.getWordTimingsCount()).isZero();
            assertThat(result.getTranscriptArtifactId()).isNotBlank();
            assertThat(result.getTranscriptVersionId()).isNotBlank();
            assertThat(result.getCaptionsArtifactId()).isNotBlank();
            assertThat(result.getCaptionsVersionId()).isNotBlank();
            assertThat(result.getTranscriptArtifactId()).isNotEqualTo(result.getCaptionsArtifactId());
            var transcript = storedArtifact(POSTGRES, tenant, auth.principal(), result.getTranscriptArtifactId());
            var captions = storedArtifact(POSTGRES, tenant, auth.principal(), result.getCaptionsArtifactId());
            assertThat(transcript.versionId()).isEqualTo(result.getTranscriptVersionId());
            assertThat(captions.versionId()).isEqualTo(result.getCaptionsVersionId());
            byte[] transcriptBytes = s3Bytes(LOCALSTACK, bucket, transcript);
            byte[] captionBytes = s3Bytes(LOCALSTACK, bucket, captions);
            assertThat(sha256(transcriptBytes)).isEqualTo(transcript.sha256());
            assertThat(sha256(captionBytes)).isEqualTo(captions.sha256());
            assertThat(JSON.readTree(transcriptBytes).path("text").asString()).isEqualTo(result.getText());
            assertThat(new String(captionBytes, StandardCharsets.UTF_8)).startsWith("WEBVTT");
            var captionView = get(port, tenant, token, "/dev/v1/captions/" + result.getCaptionsArtifactId(), 200);
            var lineage = captionView.path("lineage");
            assertThat(lineage.path("source").path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(lineage.path("source").path("artifactVersionId").asString()).isEqualTo(source.versionId());
            assertThat(lineage.path("source").path("sha256").asString()).isEqualTo(SOURCE_SHA);
            assertThat(lineage.path("transcript").path("artifactId").asString()).isEqualTo(result.getTranscriptArtifactId());
            assertThat(lineage.path("transcript").path("artifactVersionId").asString()).isEqualTo(result.getTranscriptVersionId());
            assertThat(lineage.path("transcript").path("sha256").asString()).isEqualTo(transcript.sha256());
            assertThat(lineage.path("rightsDecision").asString()).contains(attestation);
            assertThat(captionView.path("review").path("acceptedByAssignedReviewer").asBoolean()).isFalse();
            Publication published = publication(tenant, auth.principal(), request.getRequestId());
            assertThat(published.state()).isEqualTo("COMPLETED");
            assertThat(published.attempts()).isEqualTo(1);
            assertThat(published.outputs()).contains(result.getTranscriptArtifactId(), result.getTranscriptVersionId(),
                    result.getCaptionsArtifactId(), result.getCaptionsVersionId());
            assertThat(published.artifactCount()).isEqualTo(3);
            var replay = client.transcribe(request);
            assertThat(replay.toBuilder().clearProcessingTimeMs().build())
                    .isEqualTo(result.toBuilder().clearProcessingTimeMs().build());
            assertThat(publication(tenant, auth.principal(), request.getRequestId())).isEqualTo(published);
            var revoked = post(port, tenant, productRegistrarToken(env),
                    "/api/v1/rights/verified-license-registrations/" + attestation + "/revoke",
                    Map.of("catalogEntryId", CATALOG, "artifactId", sourceId, "artifactVersionId", source.versionId(),
                            "reason", "Isolated STT unary replay revocation test"), 200);
            assertThat(revoked.path("status").asString()).isEqualTo("REVOKED");
            denied(client, request, Status.Code.PERMISSION_DENIED);
            assertThat(publication(tenant, auth.principal(), request.getRequestId())).isEqualTo(published);
            passed = true;
        } finally {
            if (channel != null) { channel.shutdownNow(); channel.awaitTermination(5, TimeUnit.SECONDS); }
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            Path log = work.resolve("launcher.log");
            if (!passed && Files.isRegularFile(log)) {
                // Report only fixed exception class names. Never copy launcher log lines into test output.
                var pattern = java.util.regex.Pattern.compile(
                        "STT unary failed failureType=([A-Za-z0-9_$]{1,100}) causeType=([A-Za-z0-9_$]{1,100})");
                try (var lines = Files.lines(log)) {
                    lines.map(pattern::matcher).filter(java.util.regex.Matcher::find)
                            .forEach(match -> System.out.println("STT unary failure type=" + match.group(1)
                                    + " cause=" + match.group(2)));
                }
            }
            dropSchema(POSTGRES, schema);
            if (bucketCreated) deleteBucket(LOCALSTACK, bucket);
            deleteTree(work);
        }
    }
}
