package com.ghatana.media.integration;

import com.ghatana.stt.core.grpc.proto.STTServiceGrpc;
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

/** Real isolated DEV STT stream recovery over mTLS. The nonhuman session consent is a test fixture. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevCanonicalSttStreamingIT {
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

    private static com.ghatana.stt.core.grpc.proto.AudioChunk chunk(String stream, String token, long sequence,
            long timestamp, byte[] pcm) {
        return com.ghatana.stt.core.grpc.proto.AudioChunk.newBuilder().setSessionId(stream)
                .setSequenceToken(ByteString.copyFromUtf8(token)).setSequence(sequence).setSampleRate(16_000)
                .setTimestampMs(timestamp).setAudioData(ByteString.copyFrom(pcm)).build();
    }

    private static final class StreamCall implements io.grpc.stub.ClientResponseObserver<
            com.ghatana.stt.core.grpc.proto.AudioChunk, com.ghatana.stt.core.grpc.proto.Transcription> {
        final java.util.concurrent.CompletableFuture<com.ghatana.stt.core.grpc.proto.Transcription> first =
                new java.util.concurrent.CompletableFuture<>();
        final java.util.concurrent.CompletableFuture<List<com.ghatana.stt.core.grpc.proto.Transcription>> done =
                new java.util.concurrent.CompletableFuture<>();
        final List<com.ghatana.stt.core.grpc.proto.Transcription> values = new java.util.ArrayList<>();
        final io.grpc.stub.StreamObserver<com.ghatana.stt.core.grpc.proto.AudioChunk> requests;
        io.grpc.stub.ClientCallStreamObserver<com.ghatana.stt.core.grpc.proto.AudioChunk> control;
        StreamCall(STTServiceGrpc.STTServiceBlockingStub stub) {
            requests = STTServiceGrpc.newStub(stub.getChannel()).withDeadlineAfter(180, TimeUnit.SECONDS)
                    .streamTranscribe(this);
        }
        public void beforeStart(io.grpc.stub.ClientCallStreamObserver<com.ghatana.stt.core.grpc.proto.AudioChunk> stream) {
            control = stream;
        }
        public void onNext(com.ghatana.stt.core.grpc.proto.Transcription value) { values.add(value); first.complete(value); }
        public void onError(Throwable failure) { first.completeExceptionally(failure); done.completeExceptionally(failure); }
        public void onCompleted() { done.complete(List.copyOf(values)); }
        void cancel() { control.cancel("test disconnect after partial", null); }
    }

    private static Map<String, Long> streamOutcomes(String tenant, String stream) throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = db.prepareStatement("SELECT outcome,count(*) FROM media_stream_frame_outcomes "
                     + "WHERE tenant_id=? AND session_id=? GROUP BY outcome")) {
            query.setString(1, tenant); query.setString(2, stream);
            var result = new java.util.HashMap<String, Long>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) result.put(rows.getString(1), rows.getLong(2));
            }
            return Map.copyOf(result);
        }
    }

    @Test
    void reconnectAndTerminalReplayUseExactCommittedFramesAndCurrentConsent() throws Exception {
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
        int port, grpcPort;
        try (var httpSocket = new java.net.ServerSocket(0); var grpcSocket = new java.net.ServerSocket(0)) {
            port = httpSocket.getLocalPort();
            grpcPort = grpcSocket.getLocalPort();
        }
        Path work = Files.createTempDirectory("media-stt-unary-");
        Path services = Files.createDirectories(work.resolve("services"));
        Process launcher = null;
        ManagedChannel channel = null;
        boolean bucketCreated = false;
        boolean passed = false;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services.resolve("shared-auth"),
                run, tenant, "stt-unary-owner-" + run, Set.of("media.operation.artifact.derive.v1",
                        "media.operation.transcription-submission.v1", "media.operation.stream-session.v1"))) {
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
            env.put("MEDIA_DEV_SPEECH_STREAM_ENABLED", "true");
            env.put("MEDIA_DEV_SPEECH_STREAM_CONSENT_ID", "nonhuman-stt-test-" + run);
            env.put("MEDIA_CONSENT_AUTHORITY_ID", "postgresql-media-consent");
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
            auth.configureProductLicenseRegistrar(env, "stt-stream-registrar-" + run, work.resolve("registrar.secret"));
            auth.configureLicenseRegistrar(env, "stt-stream-derived-" + run, work.resolve("derived.secret"));
            Path options = auth.writeJavaOptionsArgFile(services.resolve("launcher-private.jvmargs"));
            env.remove("JAVA_TOOL_OPTIONS");
            Path log = work.resolve("launcher.log");
            String javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var builder = new ProcessBuilder(javaExecutable, "@" + options, "-cp", classpath,
                    "com.ghatana.media.launcher.MediaLauncher").redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            builder.environment().putAll(env);
            for (String name : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
                builder.environment().remove(name);
            }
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
            String consent = "nonhuman-stt-test-" + run;
            // Test-only machine principal and generated nonhuman audio. No human consent is asserted.
            try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var insert = db.prepareStatement("""
                     INSERT INTO media_consents (tenant_id,consent_id,principal_id,purposes_csv,allowed_regions_csv,
                         external_processing_allowed,biometric_processing_allowed,granted_at,expires_at,revoked_at,version)
                     VALUES (?,?,?,?,?,false,false,?,?,NULL,1)
                     """)) {
                insert.setString(1, tenant); insert.setString(2, consent); insert.setString(3, auth.principal());
                insert.setString(4, "transcription"); insert.setString(5, "local");
                insert.setLong(6, Instant.now().minusSeconds(1).toEpochMilli());
                insert.setLong(7, Instant.now().plusSeconds(3600).toEpochMilli());
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }
            var opened = post(port, tenant, token, "/dev/v1/speech/transcriptions/stream/open",
                    Map.of("artifactId", sourceId, "artifactVersionId", source.versionId(), "language", "en"), 201);
            String stream = opened.path("streamId").asString(), connection = opened.path("connectionToken").asString();
            assertThat(stream).isNotBlank();
            assertThat(connection).isNotBlank();
            var pcm = com.ghatana.stt.local.PcmWav.resample(com.ghatana.stt.local.PcmWav.decode(wav), 16_000).samples();
            var bytes = java.nio.ByteBuffer.allocate(pcm.length * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (short sample : pcm) bytes.putShort(sample);
            byte[] audio = bytes.array();
            int frameBytes = 16_000 * 2 * 5;
            assertThat(audio.length).isBetween(frameBytes + 2, frameBytes * 2);
            var first = chunk(stream, connection, 1, 0, java.util.Arrays.copyOfRange(audio, 0, frameBytes));
            var second = chunk(stream, connection, 2, 5000, java.util.Arrays.copyOfRange(audio, frameBytes, audio.length));
            var partial = new StreamCall(client);
            partial.requests.onNext(first);
            assertThat(partial.first.get(120, TimeUnit.SECONDS).getIsFinal()).isFalse();
            partial.cancel();
            assertThat(streamOutcomes(tenant, stream)).isEqualTo(Map.of("ACK", 1L));

            stopLauncher(launcher);
            launcher = builder.start();
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);
            var resumed = new StreamCall(client);
            resumed.requests.onNext(first);
            resumed.requests.onNext(second);
            resumed.requests.onCompleted();
            var finalResult = resumed.done.get(180, TimeUnit.SECONDS);
            assertThat(finalResult).hasSize(1);
            assertThat(finalResult.getFirst().getIsFinal()).isTrue();
            assertThat(finalResult.getFirst().getText()).isNotBlank();
            var receipts = streamOutcomes(tenant, stream);
            assertThat(receipts).isEqualTo(Map.of("ACK", 2L, "EOS", 1L));

            var replay = new StreamCall(client);
            replay.requests.onNext(first); replay.requests.onNext(second); replay.requests.onCompleted();
            assertThat(replay.done.get(180, TimeUnit.SECONDS)).containsExactly(finalResult.getFirst());
            assertThat(streamOutcomes(tenant, stream)).isEqualTo(receipts);
            try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var revoke = db.prepareStatement("UPDATE media_consents SET revoked_at=?,version=version+1 "
                         + "WHERE tenant_id=? AND principal_id=? AND consent_id=?")) {
                revoke.setLong(1, Instant.now().toEpochMilli()); revoke.setString(2, tenant);
                revoke.setString(3, auth.principal()); revoke.setString(4, consent);
                assertThat(revoke.executeUpdate()).isEqualTo(1);
            }
            var revoked = new StreamCall(client);
            revoked.requests.onNext(first); revoked.requests.onCompleted();
            assertThatThrownBy(() -> revoked.done.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(StatusRuntimeException.class)
                    .satisfies(error -> assertThat(((StatusRuntimeException) error.getCause()).getStatus().getCode())
                            .isEqualTo(Status.Code.PERMISSION_DENIED));
            assertThat(streamOutcomes(tenant, stream)).isEqualTo(receipts);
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
                    var streamPattern = java.util.regex.Pattern.compile(
                            "STT stream failure stage=(open|frame|finish) failureType=([A-Za-z0-9_$]{1,100})"
                                    + " causeType=([A-Za-z0-9_$]{1,100}) code=([A-Z0-9_]{1,100})");
                    var replayPattern = java.util.regex.Pattern.compile(
                            "STT stream source replay refused reason=(FRAME_ORDER|FRAME_BYTES_OR_CLOCK|HEAD_RANGE|HISTORY|HEAD_CHANGED)(?:\\s|$)");
                    lines.forEach(line -> {
                        var replay = replayPattern.matcher(line);
                        if (replay.find()) System.out.println("STT stream source replay refused reason=" + replay.group(1));
                        var unary = pattern.matcher(line);
                        if (unary.find()) System.out.println("STT unary failure type=" + unary.group(1)
                                + " cause=" + unary.group(2));
                        var stream = streamPattern.matcher(line);
                        if (stream.find()) System.out.println("STT stream failure stage=" + stream.group(1)
                                + " type=" + stream.group(2) + " cause=" + stream.group(3) + " code=" + stream.group(4));
                    });
                }
            }
            dropSchema(POSTGRES, schema);
            if (bucketCreated) deleteBucket(LOCALSTACK, bucket);
            deleteTree(work);
        }
    }
}
