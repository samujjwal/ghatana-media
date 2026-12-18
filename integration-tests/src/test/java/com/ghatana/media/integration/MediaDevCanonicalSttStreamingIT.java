package com.ghatana.media.integration;

import com.ghatana.stt.core.grpc.proto.STTServiceGrpc;
import com.ghatana.stt.core.grpc.proto.*;
import com.ghatana.media.runtime.MediaConsentAdministration;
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

/** Real isolated DEV STT stream recovery over mTLS with a scoped nonhuman consent grant. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevCanonicalSttStreamingIT {
    @Container private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);
    private static final String SOURCE_SHA = "635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef";
    private static final String CATALOG = "media-verified-generated-j03-stock-speech-v1";
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static String transportToken(String secret, String principal, String tenant) throws Exception {
        return transportToken(secret, principal, tenant, "av:user");
    }

    private static String transportToken(String secret, String principal, String tenant, String role) throws Exception {
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .subject(principal).claim("tenantId", tenant).claim("roles", List.of(role))
                .expirationTime(Date.from(Instant.now().plusSeconds(1800))).build());
        jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static void assertRpcRefusal(Runnable call, Status.Code code, String description) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(StatusRuntimeException.class, failure -> {
            assertThat(failure.getStatus().getCode()).isEqualTo(code);
            if (description != null) assertThat(failure.getStatus().getDescription()).isEqualTo(description);
        });
    }

    /** Exercise the real listener's supported queries and its explicitly unadmitted administration methods. */
    private static void assertServiceMethods(ManagedChannel channel, STTServiceGrpc.STTServiceBlockingStub user,
            String adminJwt, String oidc) {
        assertThat(STTServiceGrpc.getServiceDescriptor().getMethods().stream()
                .map(method -> method.getBareMethodName()).toList()).containsExactlyInAnyOrder(
                "Transcribe", "StreamTranscribe", "LoadModel", "UnloadModel", "ListModels", "AdaptModel",
                "GetStatus", "HealthCheck", "CreateProfile", "GetProfile", "UpdateProfile", "SubmitCorrection");
        assertThat(user.getStatus(StatusRequest.newBuilder().setIncludeModelInfo(true).build()).getState())
                .isEqualTo(EngineState.ENGINE_STATE_READY);
        var models = user.listModels(ListModelsRequest.getDefaultInstance());
        assertThat(models.getTotalCount()).isEqualTo(1);
        assertThat(models.getLoadedCount()).isZero();
        assertThat(user.healthCheck(HealthCheckRequest.getDefaultInstance()).getStatus())
                .isEqualTo(HealthStatus.HEALTH_STATUS_HEALTHY);
        var admin = stub(channel, adminJwt, oidc);
        assertRpcRefusal(() -> user.loadModel(LoadModelRequest.getDefaultInstance()), Status.Code.PERMISSION_DENIED, null);
        assertRpcRefusal(() -> user.unloadModel(UnloadModelRequest.getDefaultInstance()), Status.Code.PERMISSION_DENIED, null);
        assertRpcRefusal(() -> user.adaptModel(AdaptRequest.getDefaultInstance()), Status.Code.PERMISSION_DENIED, null);
        assertRpcRefusal(() -> admin.loadModel(LoadModelRequest.getDefaultInstance()), Status.Code.FAILED_PRECONDITION,
                "STT_RESIDENT_MODEL_MANAGEMENT_NOT_ADMITTED");
        assertRpcRefusal(() -> admin.unloadModel(UnloadModelRequest.getDefaultInstance()), Status.Code.FAILED_PRECONDITION,
                "STT_RESIDENT_MODEL_MANAGEMENT_NOT_ADMITTED");
        assertRpcRefusal(() -> admin.adaptModel(AdaptRequest.getDefaultInstance()), Status.Code.FAILED_PRECONDITION,
                "STT_ADAPTATION_NOT_ADMITTED");
        assertRpcRefusal(() -> user.createProfile(CreateProfileRequest.getDefaultInstance()), Status.Code.FAILED_PRECONDITION,
                "STT_SPEAKER_PROFILE_NOT_ADMITTED");
        assertRpcRefusal(() -> user.getProfile(GetProfileRequest.getDefaultInstance()), Status.Code.FAILED_PRECONDITION,
                "STT_SPEAKER_PROFILE_NOT_ADMITTED");
        assertRpcRefusal(() -> user.updateProfile(UpdateProfileRequest.getDefaultInstance()), Status.Code.FAILED_PRECONDITION,
                "STT_SPEAKER_PROFILE_NOT_ADMITTED");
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

    private static Map<String, String> sourcePolicy(String tenant, String principal, String artifact,
            MediaDevLiveFixtures.StoredArtifact source, Path tiny) throws Exception {
        String provenance;
        long epoch;
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = db.prepareStatement("""
                     SELECT provenance_ref,revocation_epoch,source_kind,human_consent_disposition
                     FROM media_source_records WHERE tenant_id=? AND principal_id=? AND artifact_id=?
                       AND source_version=? AND source_sha256=? AND revoked_at IS NULL
                     """)) {
            query.setString(1, tenant); query.setString(2, principal); query.setString(3, artifact);
            query.setString(4, source.versionId()); query.setString(5, source.sha256());
            try (var row = query.executeQuery()) {
                assertThat(row.next()).as("registered exact licensed source").isTrue();
                provenance = row.getString(1); epoch = row.getLong(2);
                assertThat(row.getString(3)).isEqualTo("LICENSED_NONHUMAN");
                assertThat(row.getString(4)).isEqualTo("NOT_APPLICABLE_HUMAN_CONSENT");
                assertThat(row.next()).isFalse();
            }
        }
        var manifest = JSON.readTree(Files.readAllBytes(tiny.resolve("models/whisper-tiny-multilingual/manifest.json")));
        return Map.ofEntries(Map.entry("actorPrincipalId", principal), Map.entry("operation", "SPEECH_TO_TEXT"),
                Map.entry("policyTargetType", "MEDIA_SOURCE_ARTIFACT"), Map.entry("policyTargetId", artifact),
                Map.entry("sourceVersion", source.versionId()), Map.entry("sourceSha256", source.sha256()),
                Map.entry("purpose", "transcription"), Map.entry("processingRegion", "local"),
                Map.entry("providerRetention", "NONE"), Map.entry("processingBoundary", "LOCAL"),
                Map.entry("providerId", "whisper-cpp-local"),
                Map.entry("providerVersion", manifest.path("runtime").path("version").asString()),
                Map.entry("provenanceRef", provenance), Map.entry("revocationEpoch", Long.toString(epoch)),
                Map.entry("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT"));
    }

    private static void installStreamPolicy(Map<String, String> env, Path work, String tenant, String principal,
            Map<String, String> source, String grantId, MediaConsentAdministration.ConsentRecord consent)
            throws Exception {
        var grant = Map.ofEntries(Map.entry("actorPrincipalId", principal),
                Map.entry("operation", MediaConsentAdministration.GRANT_OPERATION),
                Map.entry("policyTargetType", "MEDIA_CONSENT"), Map.entry("policyTargetId", "media.principal/" + principal),
                Map.entry("permission", "media:consent:create"), Map.entry("requestId", grantId),
                Map.entry("requestFingerprint", MediaConsentAdministration.grantFingerprint(
                        Set.of("transcription"), Set.of("local"), false, false, null)),
                Map.entry("purposeSet", "1:13:transcription"), Map.entry("regionSet", "1:5:local"),
                Map.entry("externalProcessingAllowed", "false"), Map.entry("biometricProcessingAllowed", "false"),
                Map.entry("expiresAt", "<never>"));
        List<Map<String, Object>> rules = new java.util.ArrayList<>();
        rules.add(policyRule(tenant, "source", "CALL_EXTERNAL", source));
        rules.add(policyRule(tenant, "grant", "WRITE_IRREVERSIBLE", grant));
        if (consent != null) {
            String ref = MediaConsentAdministration.consentRef(consent);
            var revoke = Map.ofEntries(Map.entry("actorPrincipalId", principal),
                    Map.entry("operation", MediaConsentAdministration.REVOKE_OPERATION),
                    Map.entry("policyTargetType", "MEDIA_CONSENT"), Map.entry("policyTargetId", ref),
                    Map.entry("permission", "media:consent:revoke"),
                    Map.entry("requestId", grantId.replace("stt-grant-", "stt-revoke-")),
                    Map.entry("requestFingerprint", MediaConsentAdministration.revokeFingerprint(
                            consent.consentId(), consent.version(), consent)),
                    Map.entry("consentRef", ref), Map.entry("consentVersion", Long.toString(consent.version())),
                    Map.entry("purposeSet", "1:13:transcription"), Map.entry("regionSet", "1:5:local"),
                    Map.entry("externalProcessingAllowed", "false"), Map.entry("biometricProcessingAllowed", "false"),
                    Map.entry("grantedAt", consent.grantedAt().toString()), Map.entry("expiresAt", "<never>"));
            rules.add(policyRule(tenant, "revoke", "WRITE_IRREVERSIBLE", revoke));
        }
        Path snapshot = work.resolve("stt-stream-policy.json");
        byte[] bytes = JSON.writeValueAsBytes(Map.of("schemaVersion", "media.policy-snapshot.v1",
                "source", "isolated-stt-stream-fixture", "version", grantId + (consent == null ? "-grant" : "-revoke"),
                "rules", rules));
        Files.write(snapshot, bytes);
        env.put("MEDIA_POLICY_SNAPSHOT_PATH", snapshot.toAbsolutePath().toString());
        env.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
    }

    private static Map<String, Object> policyRule(String tenant, String name, String action,
            Map<String, String> conditions) {
        return Map.of("id", "stt-stream-" + name, "name", "Isolated STT stream " + name, "priority", 1,
                "applicableActionClasses", List.of(action), "applicableCriticalities", List.of("HIGH"),
                "tenantScopes", List.of(tenant), "decision", "ALLOW", "conditions", conditions, "enabled", true);
    }

    private static void assertConsentAudit(String decisionId) throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var query = db.prepareStatement("SELECT outcome FROM media_policy_decision_audit WHERE decision_id=?")) {
            query.setString(1, decisionId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("ALLOW");
            }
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
                        "media.operation.transcription-submission.v1", "media.operation.stream-session.v1",
                        "media.operation.caption-draft-write.v1", "media.operation.caption-version-write.v1"))) {
            String reviewerSubject = "stt-stream-reviewer-" + run;
            String reviewer = auth.addMember(tenant, reviewerSubject, Set.of()).principal();
            var permissions = List.of("media:artifact:create", "media:artifact:write",
                    "media:artifact:read", "media:artifact:derive", "media:project:dev:read",
                    "media:project:dev:write", "media:consent:create", "media:consent:revoke");
            String token = auth.token(permissions, 900);
            String reviewerToken = auth.tokenForTenant(tenant, reviewerSubject, permissions, 900);
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
                bucketCreated = true;
            }
            String classpath = services + java.io.File.pathSeparator + System.getProperty("media.child.classpath", "");
            assertThat(System.getProperty("media.child.classpath", "")).isNotBlank();
            var env = environment(POSTGRES, LOCALSTACK, bucket, port, schema);
            env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            env.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            env.put("MEDIA_DEV_REVIEW_ENABLED", "true");
            env.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            env.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "postgresql-media-source-authorization");
            env.put("MEDIA_WHISPER_MODEL_ROOT", tiny.toString());
            env.put("MEDIA_WHISPER_DEV_MODEL_KEY", "whisper-tiny-multilingual");
            env.put("MEDIA_WHISPER_CPP_BIN", tiny.resolve("runtimes/whisper-tiny-v1/whisper-cli").toString());
            env.put("MEDIA_WHISPER_CPP_THREADS", "4");
            env.put("MEDIA_DEV_SPEECH_TIMEOUT_SECONDS", "90");
            env.put("MEDIA_DEV_REQUEST_LEDGER", "postgresql");
            env.put("MEDIA_DEV_SPEECH_STREAM_ENABLED", "true");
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
            stopLauncher(launcher);
            var sourcePolicy = sourcePolicy(tenant, auth.principal(), sourceId, source, tiny);
            String grantRequest = "stt-grant-" + run;
            installStreamPolicy(env, work, tenant, auth.principal(), sourcePolicy, grantRequest, null);
            builder.environment().putAll(env);
            launcher = builder.start();
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);
            var granted = post(port, tenant, token, "/api/v1/consents", Map.of("requestId", grantRequest,
                    "purposes", List.of("transcription"), "allowedRegions", List.of("local"),
                    "externalProcessingAllowed", false, "biometricProcessingAllowed", false), 201);
            assertConsentAudit(granted.path("authorityRef").asString());
            var consentRecord = new MediaConsentAdministration.ConsentRecord(tenant,
                    granted.path("consentId").asString(), auth.principal(), Set.of("transcription"), Set.of("local"),
                    false, false, Instant.parse(granted.path("grantedAt").asString()), null, null,
                    granted.path("version").asLong());
            stopLauncher(launcher);
            installStreamPolicy(env, work, tenant, auth.principal(), sourcePolicy, grantRequest, consentRecord);
            env.put("MEDIA_DEV_SPEECH_STREAM_CONSENT_ID", consentRecord.consentId());
            builder.environment().putAll(env);
            launcher = builder.start();
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);
            channel = Grpc.newChannelBuilderForAddress("localhost", grpcPort,
                    TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                            .keyManager(cert.toFile(), key.toFile()).build()).build();
            var client = stub(channel, transportToken(secret, auth.principal(), tenant), token);
            assertServiceMethods(channel, client, transportToken(secret, auth.principal(), tenant, "av:admin"), token);
            var unary = client.transcribe(TranscribeRequest.newBuilder().setTenantId(tenant)
                    .setWorkspaceId(auth.workspace()).setRequestId("stt-unary-census-" + run)
                    .setArtifactId(sourceId).setArtifactVersionId(source.versionId()).setLanguage("en").build());
            assertThat(unary.getText()).isNotBlank();
            assertThat(unary.getTranscriptVersionId()).isNotBlank();
            assertThat(unary.getCaptionsVersionId()).isNotBlank();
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
            var partialResult = partial.first.get(120, TimeUnit.SECONDS);
            assertThat(partialResult.getIsFinal()).isFalse();
            assertThat(partialResult.getDurableResumeEnabled()).isTrue();
            assertThat(partialResult.getSessionId()).isEqualTo(stream);
            assertThat(partialResult.getAcceptedSequenceSnapshot()).isEqualTo(1);
            assertThat(partialResult.getRevision()).isEqualTo(1);
            partial.cancel();
            assertThat(streamOutcomes(tenant, stream)).isEqualTo(Map.of("ACK", 1L));

            stopLauncher(launcher);
            launcher = builder.start();
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);
            // A missing sequence must fail without appending a frame or finalizing the session.
            var gap = new StreamCall(client);
            gap.requests.onNext(first);
            gap.requests.onNext(second.toBuilder().setSequence(3).setTimestampMs(10_000).build());
            gap.requests.onCompleted();
            assertThatThrownBy(() -> gap.done.get(120, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(StatusRuntimeException.class)
                    .satisfies(error -> assertThat(((StatusRuntimeException) error.getCause()).getStatus().getCode())
                            .isEqualTo(Status.Code.INVALID_ARGUMENT));
            assertThat(streamOutcomes(tenant, stream)).isEqualTo(Map.of("ACK", 1L));
            var resumed = new StreamCall(client);
            resumed.requests.onNext(first);
            resumed.requests.onNext(second);
            resumed.requests.onCompleted();
            var finalResult = resumed.done.get(180, TimeUnit.SECONDS);
            assertThat(finalResult).hasSize(1);
            assertThat(finalResult.getFirst().getIsFinal()).isTrue();
            assertThat(finalResult.getFirst().getDurableResumeEnabled()).isTrue();
            assertThat(finalResult.getFirst().getSessionId()).isEqualTo(stream);
            assertThat(finalResult.getFirst().getAcceptedSequenceSnapshot()).isEqualTo(2);
            assertThat(finalResult.getFirst().getRevision()).isEqualTo(3);
            assertThat(finalResult.getFirst().getFinality())
                    .isEqualTo(com.ghatana.stt.core.grpc.proto.StreamFinality.STREAM_FINALITY_ACKNOWLEDGED);
            assertThat(finalResult.getFirst().getText()).isNotBlank();
            var receipts = streamOutcomes(tenant, stream);
            assertThat(receipts).isEqualTo(Map.of("ACK", 2L, "EOS", 1L));

            var replay = new StreamCall(client);
            replay.requests.onNext(first); replay.requests.onNext(second); replay.requests.onCompleted();
            assertThat(replay.done.get(180, TimeUnit.SECONDS)).containsExactly(finalResult.getFirst());
            assertThat(streamOutcomes(tenant, stream)).isEqualTo(receipts);

            // Read the exact registered outputs from this stream's finalization ledger. The replay-only
            // endpoint cannot create another transcription, even if the ledger entry is absent.
            String identity = String.join("\u0000", tenant, auth.principal(), stream,
                    "artifact:" + sourceId + "@" + source.versionId());
            String finalRequestId = "stt-stream-" + sha256(identity.getBytes(StandardCharsets.UTF_8));
            var finalRequest = Map.of("requestId", finalRequestId, "artifactId", sourceId,
                    "artifactVersionId", source.versionId(), "language", "en");
            var registered = post(port, tenant, token, "/dev/v1/speech/transcriptions/replay", finalRequest, 200);
            assertThat(registered.path("replayed").asBoolean()).isTrue();
            assertThat(registered.path("text").asString()).isEqualTo(finalResult.getFirst().getText());
            String machineId = registered.path("captions").path("artifact").path("artifactId").asString();
            String machineVersion = registered.path("captions").path("artifact").path("artifactVersionId").asString();
            var machine = get(port, tenant, token, "/dev/v1/captions/" + machineId, 200);
            var lineage = machine.path("lineage");
            assertThat(lineage.path("source").path("artifactVersionId").asString()).isEqualTo(source.versionId());
            assertThat(lineage.path("source").path("sha256").asString()).isEqualTo(source.sha256());
            assertThat(lineage.path("transcript").path("artifactVersionId").asString())
                    .isEqualTo(registered.path("transcript").path("artifact").path("artifactVersionId").asString());
            assertThat(lineage.path("language").asString()).isEqualTo("en");
            assertThat(machine.path("review").path("acceptedByAssignedReviewer").asBoolean()).isFalse();
            var clock = lineage.path("sourceClockEvidence");
            assertThat(clock.path("source").path("artifactVersionId").asString()).isEqualTo(source.versionId());
            assertThat(clock.path("ticksPerSecond").asLong()).isEqualTo(24_000);
            assertThat(clock.path("durationTicks").asLong()).isEqualTo(144_000);
            String reference = JSON.readTree(Files.readAllBytes(root.resolve(
                    "examples/media-reference-pack/j03-generated-stock-v1/manifest.json")))
                    .path("referenceText").asString();
            String corrected = reference.equals(finalResult.getFirst().getText()) ? reference + " Thank you." : reference;
            var correction = Map.of("requestId", "stream-caption-" + run, "baseArtifactId", machineId,
                    "expectedVersionId", machineVersion, "correctedText", corrected);
            var wire = CorrectionRequest.newBuilder().setTextOnlyRevision(true).setRequestId("stream-caption-" + run)
                    .setTenantId(tenant).setWorkspaceId(auth.workspace())
                    .setBaseCaptionArtifactId(machineId).setBaseCaptionVersionId(machineVersion)
                    .setParentTranscriptVersionRef(registered.path("transcript").path("artifact").path("artifactVersionId").asString())
                    .setExpectedSourceVersionId(source.versionId()).setOriginalText(finalResult.getFirst().getText())
                    .setCorrectedText(corrected).build();
            assertRpcRefusal(() -> client.submitCorrection(wire.toBuilder().setParentTranscriptVersionRef("wrong-parent").build()),
                    Status.Code.FAILED_PRECONDITION, null);
            assertRpcRefusal(() -> client.submitCorrection(wire.toBuilder().setExpectedSourceVersionId("wrong-source").build()),
                    Status.Code.FAILED_PRECONDITION, null);
            var correctedRpc = client.submitCorrection(wire);
            assertThat(correctedRpc.getAccepted()).isTrue();
            assertThat(correctedRpc.getAdmissionStatus()).isEqualTo("CANDIDATE");
            assertThat(correctedRpc.getVocabularyUpdates()).isZero();
            var revised = post(port, tenant, token, "/dev/v1/captions/transcript-revisions", correction, 200);
            assertThat(revised.path("lineage").path("transcript").path("artifactId").asString())
                    .isEqualTo(correctedRpc.getTranscriptId());
            assertThat(client.submitCorrection(wire).getTranscriptId()).isEqualTo(correctedRpc.getTranscriptId());
            String captionId = revised.path("captionId").asString();
            String captionVersion = revised.path("artifact").path("artifactVersionId").asString();
            var openedReview = post(port, tenant, token, "/dev/v1/reviews", Map.of("subject", Map.of(
                    "kind", "ARTIFACT_VERSION", "artifactId", captionId, "artifactVersionId", captionVersion)), 201);
            String reviewCase = openedReview.path("reviewCaseId").asString();
            post(port, tenant, token, "/dev/v1/reviews/" + reviewCase + "/assignments", Map.of(
                    "requestId", "stream-review-assign-" + run, "expectedCaseRevision", 0,
                    "reviewerPrincipalId", reviewer, "scopes", List.of("QUALITY"),
                    "expiresAt", Instant.now().plusSeconds(600).toString()), 201);
            var decision = post(port, tenant, reviewerToken, "/dev/v1/reviews/" + reviewCase + "/decisions", Map.of(
                    "requestId", "stream-review-" + run, "expectedCaseRevision", 0, "decision", "ACCEPT",
                    "reason", "Isolated DEV reviewer decision for this exact caption version", "scope", "QUALITY",
                    "confirmed", true), 201);
            assertThat(decision.path("establishesApproval").asBoolean()).isFalse();
            var reread = get(port, tenant, token, "/dev/v1/captions/" + captionId, 200);
            assertThat(reread.path("lineage").path("parent").path("artifactVersionId").asString()).isEqualTo(machineVersion);
            assertThat(reread.path("lineage").path("sourceClockEvidence")).isEqualTo(clock);
            assertThat(reread.path("cues").get(0).path("text").asString()).isEqualTo(corrected);
            assertThat(reread.path("review").path("acceptedByAssignedReviewer").asBoolean()).isTrue();
            assertThat(get(port, tenant, token, "/dev/v1/reviews/" + reviewCase, 200)
                    .path("reviewState").path("humanReviewApproval").asBoolean()).isFalse();
            assertThat(streamOutcomes(tenant, stream)).isEqualTo(receipts);
            var revoke = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/consents/"
                            + consentRecord.consentId())).header("X-Tenant-Id", tenant)
                    .header("Authorization", "Bearer " + token).header("If-Match", "\"1\"")
                    .header("Idempotency-Key", "stt-revoke-" + run).DELETE().build();
            var revokedConsent = HttpClient.newHttpClient().send(revoke, HttpResponse.BodyHandlers.ofString());
            assertThat(revokedConsent.statusCode()).as(revokedConsent.body()).isEqualTo(200);
            assertConsentAudit(JSON.readTree(revokedConsent.body()).path("authorityRef").asString());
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
