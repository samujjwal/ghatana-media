package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-03 exercises real Whisper, immutable source-bound corrections, durable replay and review using
 * the pinned generated-stock speech and its verified catalog license. Test OIDC principals exercise
 * assignment and decision mechanics without claiming human approval.
 *
 * <p>The stock license covers transcription and correction, so project source attachment remains
 * blocked. Faults cover revoked rights, a killed worker, conflicting corrections and restart.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevCaptionJourneyIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private static Path stockAudioPath() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("examples/media-reference-pack/j03-generated-stock-v1/stock-speech.wav"))) {
            root = root.getParent();
        }
        assertThat(root).as("Media repository root").isNotNull();
        return root.resolve("examples/media-reference-pack/j03-generated-stock-v1/stock-speech.wav");
    }

    static byte[] stockAudio() throws Exception {
        byte[] audio = Files.readAllBytes(stockAudioPath());
        assertThat(sha256(audio)).isEqualTo("635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef");
        return audio;
    }

    private static String vttTimestamp(long millis) {
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d.%03d", millis / 3_600_000,
                millis / 60_000 % 60, millis / 1_000 % 60, millis % 1_000);
    }

    // ---- the whole journey ----

    /** Real generated stock, with an isolated test principal's explicit rights statement. No review is claimed. */
    private static String correctionJwt(String secret, String principal, String tenant) throws Exception {
        var jwt = new com.nimbusds.jwt.SignedJWT(new com.nimbusds.jose.JWSHeader(com.nimbusds.jose.JWSAlgorithm.HS256),
                new com.nimbusds.jwt.JWTClaimsSet.Builder().subject(principal).claim("tenantId", tenant)
                        .claim("roles", List.of("av:user")).expirationTime(java.util.Date.from(
                                Instant.now().plusSeconds(1800))).build());
        jwt.sign(new com.nimbusds.jose.crypto.MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static Process startCorrectionLauncher(String classpath, Map<String, String> environment,
            Path options, Path log) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var builder = new ProcessBuilder(java, "@" + options, "-cp", classpath,
                "com.ghatana.media.launcher.MediaLauncher").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        builder.environment().putAll(environment);
        for (String name : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            builder.environment().remove(name);
        }
        return builder.start();
    }

    private static String correctionRegistrarToken(Map<String, String> environment) throws Exception {
        String secret = Files.readString(Path.of(environment.get("MEDIA_LICENSE_REGISTRAR_CLIENT_SECRET_FILE")));
        String form = "grant_type=client_credentials&client_id=media-license-registrar&client_secret="
                + java.net.URLEncoder.encode(secret, StandardCharsets.UTF_8);
        var response = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(environment.get("MEDIA_LICENSE_REGISTRAR_TOKEN_URL")))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("isolated product registrar token").isEqualTo(200);
        return JSON.readTree(response.body()).path("access_token").asString();
    }

    private static com.ghatana.stt.core.grpc.proto.STTServiceGrpc.STTServiceBlockingStub correctionStub(
            io.grpc.ManagedChannel channel, String jwt, String oidc) {
        var headers = new io.grpc.Metadata();
        headers.put(io.grpc.Metadata.Key.of("authorization", io.grpc.Metadata.ASCII_STRING_MARSHALLER), "Bearer " + jwt);
        headers.put(io.grpc.Metadata.Key.of("x-media-oidc-authorization", io.grpc.Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + oidc);
        return com.ghatana.stt.core.grpc.proto.STTServiceGrpc.newBlockingStub(io.grpc.ClientInterceptors.intercept(
                channel, io.grpc.stub.MetadataUtils.newAttachHeadersInterceptor(headers)))
                .withWaitForReady().withDeadlineAfter(180, TimeUnit.SECONDS);
    }

    private static io.grpc.Status.Code correctionStatus(
            com.ghatana.stt.core.grpc.proto.STTServiceGrpc.STTServiceBlockingStub stub,
            com.ghatana.stt.core.grpc.proto.CorrectionRequest request) {
        try {
            stub.submitCorrection(request);
            throw new AssertionError("expected correction refusal");
        } catch (io.grpc.StatusRuntimeException failure) {
            return failure.getStatus().getCode();
        }
    }

    @Test
    void licensedStockSpeechProducesReviewableExactSourceCaptionWithoutApproval() throws Exception {
        String tinyRoot = System.getenv("MEDIA_WHISPER_TINY_ROOT");
        assumeTrue(tinyRoot != null && !tinyRoot.isBlank(), "Set the verified private DEV Tiny bundle root");
        Path tiny = Path.of(tinyRoot).toRealPath();
        assertThat(Files.isRegularFile(tiny.resolve("models/whisper-tiny-multilingual/manifest.json"))).isTrue();
        assertThat(Files.isExecutable(tiny.resolve("runtimes/whisper-tiny-v1/whisper-cli"))).isTrue();
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("examples/media-reference-pack/j03-generated-stock-v1/manifest.json"))) {
            root = root.getParent();
        }
        assertThat(root).as("Media repository root").isNotNull();
        Path pack = root.resolve("examples/media-reference-pack/j03-generated-stock-v1");
        byte[] audio = Files.readAllBytes(pack.resolve("stock-speech.wav"));
        assertThat(sha256(audio)).isEqualTo("635b236f3eb05dbe1e5fcf81114df0d3c3388091bcf4ac68ec8183b4485bddef");
        String reference = JSON.readTree(Files.readAllBytes(pack.resolve("manifest.json")))
                .path("referenceText").asString();
        // The source is PCM16 mono; obtain the duration from its actual sample count.
        ByteBuffer wav = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(wav.getShort(20)).isEqualTo((short) 1);
        assertThat(wav.getShort(22)).isEqualTo((short) 1);
        assertThat(wav.getShort(34)).isEqualTo((short) 16);
        long durationMillis = wav.getInt(40) / 2L * 1_000 / wav.getInt(24);

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-j03-stock-" + run;
        String bucket = "media-j03-stock-" + run;
        String schema = "media_dev_j03_stock_" + run;
        int port, grpcPort;
        try (var httpSocket = new java.net.ServerSocket(0); var grpcSocket = new java.net.ServerSocket(0)) {
            port = httpSocket.getLocalPort();
            grpcPort = grpcSocket.getLocalPort();
        }
        Path work = Files.createTempDirectory("media-j03-stock-");
        Path services = Files.createDirectories(work.resolve("services"));
        Process launcher = null;
        io.grpc.ManagedChannel grpcChannel = null;
        boolean bucketCreated = false;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services.resolve("shared-auth"),
                run, tenant, "j03-stock-owner-" + run, java.util.Set.of(
                        "media.operation.artifact.derive.v1", "media.operation.transcription-submission.v1",
                        "media.operation.caption-draft-write.v1", "media.operation.caption-version-write.v1"))) {
            String principal = auth.principal();
            String reviewerSubject = "j03-stock-reviewer-" + run;
            String reviewer = auth.addMember(tenant, reviewerSubject, Set.of()).principal();
            List<String> permissions = List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:artifact:derive", "media:project:dev:read", "media:project:dev:write");
            String token = auth.token(permissions, 900);
            String reviewerToken = auth.tokenForTenant(tenant, reviewerSubject, permissions, 900);
            try (var s3 = s3(LOCALSTACK)) {
                s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
                bucketCreated = true;
            }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> env = environment(POSTGRES, LOCALSTACK, bucket, port, schema);
            env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            env.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            env.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            env.put("MEDIA_DEV_REVIEW_ENABLED", "true");
            env.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "postgresql-media-source-authorization");
            env.put("MEDIA_WHISPER_MODEL_ROOT", tiny.toString());
            env.put("MEDIA_WHISPER_DEV_MODEL_KEY", "whisper-tiny-multilingual");
            env.put("MEDIA_WHISPER_CPP_BIN", tiny.resolve("runtimes/whisper-tiny-v1/whisper-cli").toString());
            env.put("MEDIA_WHISPER_CPP_THREADS", "4");
            env.put("MEDIA_DEV_SPEECH_TIMEOUT_SECONDS", "90");
            env.put("MEDIA_LICENSE_SOURCE_CATALOG_FILE", root.resolve(
                    "config/development/verified-source-license-catalog.json").toString());
            env.put("MEDIA_LICENSE_EVIDENCE_ROOT", root.toString());
            auth.configure(env);
            Path options = auth.writeJavaOptionsArgFile(services.resolve("launcher-private.jvmargs"));
            env.remove("JAVA_TOOL_OPTIONS");
            String grpcSecret = UUID.randomUUID() + "-" + UUID.randomUUID();
            env.put("AV_JWT_SECRET", grpcSecret);
            Path cert = root.resolve("libs/common/src/test/resources/tls/rotation-a-cert.pem");
            Path key = Files.copy(root.resolve("libs/common/src/test/resources/tls/rotation-a-key.pem"),
                    services.resolve("speech-test-key.pem"));
            Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            env.put("MEDIA_DEV_SPEECH_GRPC_PORT", Integer.toString(grpcPort));
            env.put("MEDIA_DEV_SPEECH_GRPC_TRUST_ROOTS", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_CERT", cert.toString());
            env.put("MEDIA_DEV_SPEECH_GRPC_SERVER_KEY", key.toString());
            auth.configureProductLicenseRegistrar(env, "j03-product-registrar-" + run, work.resolve("registrar.secret"));
            auth.configureLicenseRegistrar(env, "j03-derived-registrar-" + run, work.resolve("derived-registrar.secret"));
            Path log = work.resolve("launcher.log");
            launcher = startCorrectionLauncher(classpath, env, options, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);

            String sourceId = upload(port, tenant, principal, token, run, "stock-speech.wav", "audio/wav", audio);
            StoredArtifact source = storedArtifact(POSTGRES, tenant, principal, sourceId);
            assertThat(source.sha256()).isEqualTo(sha256(audio));
            JsonNode rights = get(port, tenant, token, "/dev/v1/rights/artifacts/" + sourceId
                    + "/versions/" + source.versionId() + "/attestations", 200);
            assertThat(rights.path("processingAdmissionByPurpose").path("transcription").path("verdict").asString())
                    .isEqualTo("ADMITTED");
            assertThat(rights.path("processingAdmissionByPurpose").path("caption-correction").path("verdict").asString())
                    .isEqualTo("ADMITTED");
            assertThat(rights.path("attestations").get(0).path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            String attestation = rights.path("attestations").get(0).path("attestationId").asString();
            var request = Map.of("requestId", "stock-stt-" + run, "artifactId", sourceId,
                    "artifactVersionId", source.versionId(), "language", "en");
            JsonNode stt = post(port, tenant, token, "/dev/v1/speech/transcriptions", request, 201);
            JsonNode machine = stt.path("captions").path("artifact");
            String machineId = machine.path("artifactId").asString();
            String machineVersion = machine.path("artifactVersionId").asString();
            JsonNode base = get(port, tenant, token, "/dev/v1/captions/" + machineId, 200);
            assertThat(base.path("lineage").path("source").path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(base.path("lineage").path("source").path("artifactVersionId").asString()).isEqualTo(source.versionId());
            assertThat(base.path("lineage").path("source").path("sha256").asString()).isEqualTo(source.sha256());
            assertThat(base.path("lineage").path("language").asString()).isEqualTo("en");
            assertThat(base.path("lineage").path("rightsDecision").asString()).contains(attestation);
            assertThat(base.path("lineage").path("model").path("weightsSha256").asString()).isNotBlank();
            JsonNode clock = base.path("lineage").path("sourceClockEvidence");
            assertThat(clock.path("source").path("artifactVersionId").asString()).isEqualTo(source.versionId());
            assertThat(clock.path("source").path("sha256").asString()).isEqualTo(source.sha256());
            assertThat(clock.path("ticksPerSecond").asLong()).isEqualTo(24_000);
            assertThat(clock.path("durationTicks").asLong()).isEqualTo(144_000);
            assertThat(clock.path("evidenceRef").asString()).matches("sha256:[0-9a-f]{64}");
            assertThat(base.path("review").path("acceptedByAssignedReviewer").asBoolean()).isFalse();

            List<String> machineTexts = new ArrayList<>();
            for (JsonNode cue : base.path("cues")) machineTexts.add(cue.path("text").asString());
            String corrected = reference.equals(String.join(" ", machineTexts)) ? reference.replaceFirst(" ", "\n") : reference;
            var correction = Map.of("requestId", "stock-correction-" + run, "baseArtifactId", machineId,
                    "expectedVersionId", machineVersion, "correctedText", corrected);
            grpcChannel = io.grpc.Grpc.newChannelBuilderForAddress("localhost", grpcPort,
                    io.grpc.TlsChannelCredentials.newBuilder().trustManager(cert.toFile())
                            .keyManager(cert.toFile(), key.toFile()).build()).build();
            String jwt = correctionJwt(grpcSecret, principal, tenant);
            var stub = correctionStub(grpcChannel, jwt, token);
            var wire = com.ghatana.stt.core.grpc.proto.CorrectionRequest.newBuilder()
                    .setTextOnlyRevision(true).setRequestId("stock-correction-" + run)
                    .setTenantId(tenant).setWorkspaceId(auth.workspace())
                    .setBaseCaptionArtifactId(machineId).setBaseCaptionVersionId(machineVersion)
                    .setParentTranscriptVersionRef(stt.path("transcript").path("artifact").path("artifactVersionId").asString())
                    .setExpectedSourceVersionId(source.versionId()).setOriginalText(stt.path("text").asString())
                    .setCorrectedText(corrected).build();
            assertThat(correctionStatus(stub, wire.toBuilder().setExpectedSourceVersionId("wrong-source").build()))
                    .isEqualTo(io.grpc.Status.Code.FAILED_PRECONDITION);
            assertThat(correctionStatus(stub, wire.toBuilder().setParentTranscriptVersionRef("wrong-transcript").build()))
                    .isEqualTo(io.grpc.Status.Code.FAILED_PRECONDITION);
            assertThat(correctionStatus(stub, wire.toBuilder().setOriginalText("wrong original").build()))
                    .isEqualTo(io.grpc.Status.Code.ABORTED);
            assertThat(correctionStatus(stub, wire.toBuilder().setProfileId("adaptation").build()))
                    .isEqualTo(io.grpc.Status.Code.INVALID_ARGUMENT);
            assertThat(correctionStatus(stub, wire.toBuilder().setTenantId("other").build()))
                    .isEqualTo(io.grpc.Status.Code.PERMISSION_DENIED);
            var grpcCreated = stub.submitCorrection(wire);
            assertThat(grpcCreated.getAccepted()).isTrue();
            assertThat(grpcCreated.getRevision()).isEqualTo(1);
            assertThat(grpcCreated.getAdmissionStatus()).isEqualTo("CANDIDATE");
            assertThat(grpcCreated.getVocabularyUpdates()).isZero();
            JsonNode created = post(port, tenant, token, "/dev/v1/captions/transcript-revisions", correction, 200);
            assertThat(created.path("lineage").path("transcript").path("artifactId").asString())
                    .isEqualTo(grpcCreated.getTranscriptId());
            assertThat(stub.submitCorrection(wire).getTranscriptId()).isEqualTo(grpcCreated.getTranscriptId());
            JsonNode replay = post(port, tenant, token, "/dev/v1/captions/transcript-revisions", correction, 200);
            String captionId = created.path("captionId").asString();
            assertThat(replay.path("captionId").asString()).isEqualTo(captionId);
            assertThat(replay.path("replayed").asBoolean()).isTrue();
            // The isolated assigned test identity exercises review state only. It does not
            // establish human approval or grant project source rights.
            String captionVersion = created.path("artifact").path("artifactVersionId").asString();
            JsonNode opened = post(port, tenant, token, "/dev/v1/reviews", Map.of("subject", Map.of(
                    "kind", "ARTIFACT_VERSION", "artifactId", captionId, "artifactVersionId", captionVersion)), 201);
            String reviewCase = opened.path("reviewCaseId").asString();
            post(port, tenant, token, "/dev/v1/reviews/" + reviewCase + "/assignments", Map.of(
                    "requestId", "stock-review-assignment-" + run, "expectedCaseRevision", 0,
                    "reviewerPrincipalId", reviewer, "scopes", List.of("QUALITY"),
                    "expiresAt", Instant.now().plusSeconds(600).toString()), 201);
            JsonNode decision = post(port, tenant, reviewerToken, "/dev/v1/reviews/" + reviewCase + "/decisions",
                    decision("stock-review-" + run, "ACCEPT"), 201);
            assertThat(decision.path("establishesApproval").asBoolean()).isFalse();
            stopLauncher(launcher);
            launcher = startCorrectionLauncher(classpath, env, options, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, token);
            JsonNode reread = get(port, tenant, token, "/dev/v1/captions/" + captionId, 200);
            assertThat(reread.path("lineage")).isEqualTo(created.path("lineage"));
            assertThat(reread.path("cues")).isEqualTo(created.path("cues"));
            JsonNode lineage = reread.path("lineage");
            assertThat(lineage.path("parent").path("artifactId").asString()).isEqualTo(machineId);
            assertThat(lineage.path("parent").path("artifactVersionId").asString()).isEqualTo(machineVersion);
            assertThat(lineage.path("source").path("artifactVersionId").asString()).isEqualTo(source.versionId());
            assertThat(lineage.path("correctedByPrincipalId").asString()).isEqualTo(principal);
            assertThat(lineage.path("rightsDecision").asString()).contains(attestation);
            assertThat(lineage.path("language").asString()).isEqualTo("en");
            assertThat(lineage.path("sourceClockEvidence")).isEqualTo(clock);
            assertThat(reread.path("review").path("acceptedByAssignedReviewer").asBoolean()).isTrue();
            assertThat(reread.path("review").path("establishesApproval").asBoolean()).isFalse();
            JsonNode reviewReadback = get(port, tenant, token, "/dev/v1/reviews/" + reviewCase, 200);
            assertThat(reviewReadback.path("reviewState").path("status").asString())
                    .isEqualTo("IDP_VERIFIED_REVIEWER_ACCEPT_CURRENT");
            assertThat(reviewReadback.path("reviewState").path("humanReviewApproval").asBoolean()).isFalse();
            assertThat(reread.path("cues").size()).isEqualTo(1);
            JsonNode cue = reread.path("cues").get(0);
            assertThat(cue.path("text").asString()).isEqualTo(corrected);
            JsonNode machineCues = base.path("cues");
            assertThat(machineCues.size()).isPositive();
            long startMillis = machineCues.get(0).path("startMillis").asLong(-1);
            long endMillis = machineCues.get(machineCues.size() - 1).path("endMillis").asLong(-1);
            // Text-only correction retains the enclosing recognizer interval exactly.
            assertThat(cue.path("startMillis").asLong()).isEqualTo(startMillis);
            assertThat(cue.path("endMillis").asLong()).isEqualTo(endMillis);
            assertThat(cue.path("startMillis").asLong()).isGreaterThanOrEqualTo(0);
            assertThat(cue.path("endMillis").asLong()).isGreaterThan(cue.path("startMillis").asLong())
                    .isLessThanOrEqualTo(durationMillis);
            StoredArtifact caption = storedArtifact(POSTGRES, tenant, principal, captionId);
            byte[] vtt = s3Bytes(LOCALSTACK, bucket, caption);
            assertThat(sha256(vtt)).isEqualTo(caption.sha256());
            assertThat(new String(vtt, StandardCharsets.UTF_8)).isEqualTo("WEBVTT\n\n1\n"
                    + vttTimestamp(startMillis) + " --> " + vttTimestamp(endMillis) + "\n" + corrected + "\n\n");
            Instant now = Instant.now();
            auth.reviseOwnerMembership(run, 2, Set.of("media.operation.caption-draft-write.v1"),
                    now.minusSeconds(1), now.plusSeconds(600));
            assertThat(correctionStatus(stub, wire)).isEqualTo(io.grpc.Status.Code.PERMISSION_DENIED);
            auth.reviseOwnerMembership(run, 3, Set.of("media.operation.artifact.derive.v1",
                    "media.operation.transcription-submission.v1", "media.operation.caption-draft-write.v1",
                    "media.operation.caption-version-write.v1"), now.minusSeconds(1), now.plusSeconds(600));
            JsonNode revoked = post(port, tenant, correctionRegistrarToken(env),
                    "/api/v1/rights/verified-license-registrations/" + attestation + "/revoke",
                    Map.of("catalogEntryId", "media-verified-generated-j03-stock-speech-v1", "artifactId", sourceId,
                            "artifactVersionId", source.versionId(), "reason", "Isolated correction source revocation"), 200);
            assertThat(revoked.path("status").asString()).isEqualTo("REVOKED");
            assertThat(correctionStatus(stub, wire)).isEqualTo(io.grpc.Status.Code.PERMISSION_DENIED);
        } finally {
            if (grpcChannel != null) grpcChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            if (bucketCreated) deleteBucket(LOCALSTACK, bucket);
            deleteTree(work);
        }
    }

    @Test
    void licensedAudioProducesVersionSpecificReviewButCannotAttachWithoutSourceAuthority() throws Exception {
        try (Live live = Live.start("journey")) {
            byte[] audio = stockAudio();
            byte[] unlicensed = trim(audio, 5);
            String unlicensedId = live.upload("unlicensed.wav", "audio/wav", unlicensed);
            String unlicensedVersion = storedArtifact(POSTGRES, live.tenant, live.owner, unlicensedId).versionId();
            HttpResponse<String> denied = live.owner("POST", "/dev/v1/speech/transcriptions", Map.of(
                    "requestId", "stt-unlicensed-" + live.run, "artifactId", unlicensedId,
                    "artifactVersionId", unlicensedVersion, "language", "en"));
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            assertThat(denied.body()).contains("RIGHTS_DECISION_DENIED");
            String audioId = live.upload("stock-speech.wav", "audio/wav", audio);
            String audioVersion = storedArtifact(POSTGRES, live.tenant, live.owner, audioId).versionId();
            Map<String, Object> transcribe = Map.of("requestId", "stt-" + live.run, "artifactId", audioId,
                    "artifactVersionId", audioVersion, "language", "en");

            // Verify the catalog-issued license before real Whisper transcribes the exact audio version.
            String attestationId = live.attest(audioId, audioVersion);
            long started = System.nanoTime();
            JsonNode stt = live.ownerPost("/dev/v1/speech/transcriptions", transcribe, 201);
            long sttMillis = (System.nanoTime() - started) / 1_000_000;
            String machineText = stt.path("text").asString();
            System.out.println("J03_REAL_WHISPER_TRANSCRIPT millis=" + sttMillis + " text=\"" + machineText + "\"");
            assertThat(normalize(machineText)).contains("big buck bunny is by the blender foundation");
            assertThat(stt.path("transcript").path("lineage").path("rightsDecision").asString()).contains(attestationId);
            String machineId = stt.path("captions").path("artifact").path("artifactId").asString();
            String machineVersion = stt.path("captions").path("artifact").path("artifactVersionId").asString();
            assertThat(stt.path("captions").path("lineage").path("kind").asString())
                    .isEqualTo("LOCAL_STT_WEBVTT_UNREVIEWED");
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 1).containsEntry("application/json", 1);

            JsonNode machine = live.ownerGet("/dev/v1/captions/" + machineId, 200);
            assertThat(machine.path("kind").asString()).isEqualTo("LOCAL_STT_WEBVTT_UNREVIEWED");
            assertThat(machine.path("review").path("acceptedByAssignedReviewer").asBoolean()).isFalse();
            List<Map<String, Object>> corrected = correctedCues(machine);

            // 3. Faults on the correction: wrong principal, missing permission, assigned-reviewer principal, stale
            //    expected version. Each refused with nothing registered.
            Map<String, Object> correction = correction("corr-1-" + live.run, machineId, machineVersion, corrected);
            HttpResponse<String> foreign = live.send(live.otherToken(), "POST", "/dev/v1/captions/corrections", correction);
            assertThat(foreign.statusCode()).as(foreign.body()).isEqualTo(404);
            assertThat(foreign.body()).doesNotContain(machineText, "Big Buck Bunny", machineId);
            assertThat(live.send(live.otherToken(), "GET", "/dev/v1/captions/" + machineId, null).statusCode()).isEqualTo(404);
            HttpResponse<String> reviewerAttempt = live.send(live.reviewerToken(), "POST",
                    "/dev/v1/captions/corrections", correction);
            assertThat(reviewerAttempt.statusCode()).as(reviewerAttempt.body()).isEqualTo(404);
            HttpResponse<String> readOnly = live.send(live.readOnlyToken(), "POST", "/dev/v1/captions/corrections", correction);
            assertThat(readOnly.statusCode()).as(readOnly.body()).isEqualTo(403);
            HttpResponse<String> stale = live.owner("POST", "/dev/v1/captions/corrections",
                    correction("corr-stale-" + live.run, machineId, "sha256:" + "0".repeat(64), corrected));
            assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
            assertThat(stale.body()).contains("CAPTION_VERSION_CONFLICT").contains(machineVersion);
            assertThat(live.artifactCounts()).as("refused corrections registered nothing").containsEntry("text/vtt", 1);

            // 4. The correction: a NEW version with lineage; the machine version is untouched.
            JsonNode created = live.ownerPost("/dev/v1/captions/corrections", correction, 201);
            String correctedId = created.path("captionId").asString();
            String correctedVersion = created.path("artifact").path("artifactVersionId").asString();
            assertThat(correctedId).isNotEqualTo(machineId);
            JsonNode lineage = created.path("lineage");
            assertThat(lineage.path("kind").asString()).isEqualTo("LOCAL_CAPTION_USER_CORRECTED");
            assertThat(lineage.path("parent").path("artifactId").asString()).isEqualTo(machineId);
            assertThat(lineage.path("parent").path("artifactVersionId").asString()).isEqualTo(machineVersion);
            assertThat(lineage.path("machineVersion").path("artifactId").asString()).isEqualTo(machineId);
            assertThat(lineage.path("correctedByPrincipalId").asString()).isEqualTo(live.owner);
            assertThat(lineage.path("source").path("artifactVersionId").asString()).isEqualTo(audioVersion);
            assertThat(lineage.path("rightsDecision").asString()).contains(attestationId);
            assertThat(lineage.path("edit").path("textChanged").asInt()).isGreaterThan(0);
            assertThat(created.path("review").path("acceptedByAssignedReviewer").asBoolean()).isFalse();
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 2);
            StoredArtifact machineRow = storedArtifact(POSTGRES, live.tenant, live.owner, machineId);
            assertThat(machineRow.versionId()).isEqualTo(machineVersion);
            assertThat(live.ownerGet("/dev/v1/captions/" + machineId, 200).path("artifact").path("sha256").asString())
                    .as("the machine version digest is read back separately from its opaque ID").isEqualTo(machineRow.sha256());

            // Idempotency and no fork: same request replays; another correction of the same parent conflicts.
            JsonNode replay = live.ownerPost("/dev/v1/captions/corrections", correction, 200);
            assertThat(replay.path("captionId").asString()).isEqualTo(correctedId);
            assertThat(replay.path("replayed").asBoolean()).isTrue();
            HttpResponse<String> fork = live.owner("POST", "/dev/v1/captions/corrections",
                    correction("corr-fork-" + live.run, machineId, machineVersion, tweak(corrected, " (fork)")));
            assertThat(fork.statusCode()).as(fork.body()).isEqualTo(409);
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 2);

            // 5. Mid-journey launcher restart: the corrected version, its lineage and the replay read back.
            live.restart();
            JsonNode reread = live.ownerGet("/dev/v1/captions/" + correctedId, 200);
            assertThat(reread.path("lineage")).isEqualTo(created.path("lineage"));
            assertThat(reread.path("cues")).isEqualTo(created.path("cues"));
            assertThat(live.ownerPost("/dev/v1/captions/corrections", correction, 200)
                    .path("captionId").asString()).isEqualTo(correctedId);
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 2);

            // Source attachment requires a separate grant. The transcription/correction
            // license does not authorize attaching this caption to a project.
            Timeline timeline = live.timeline(machineId, machineVersion);
            timeline.useCaption(live, machineId, machineVersion);
            timeline.useCaption(live, correctedId, correctedVersion);
            assertThat(live.artifactCounts()).doesNotContainKey("video/mp4");

            // 7. Review: the owner opens a case on the exact corrected version and assigns a different reviewer.
            JsonNode opened = live.ownerPost("/dev/v1/reviews", Map.of("subject", Map.of("kind", "ARTIFACT_VERSION",
                    "artifactId", correctedId, "artifactVersionId", correctedVersion)), 201);
            String caseId = opened.path("reviewCaseId").asString();
            live.ownerPost("/dev/v1/reviews/" + caseId + "/assignments", Map.of("requestId", "assign-" + live.run,
                    "expectedCaseRevision", 0, "reviewerPrincipalId", live.reviewer, "scopes", List.of("QUALITY"),
                    "expiresAt", java.time.Instant.now().plus(java.time.Duration.ofMinutes(25)).toString()), 201);
            // The owner may not decide, and an unrelated principal may not either.
            HttpResponse<String> ownerDecides = live.owner("POST", "/dev/v1/reviews/" + caseId + "/decisions",
                    decision("owner-" + live.run, "ACCEPT"));
            assertThat(ownerDecides.statusCode()).as(ownerDecides.body()).isEqualTo(403);
            assertThat(live.send(live.otherToken(), "POST", "/dev/v1/reviews/" + caseId + "/decisions",
                    decision("other-" + live.run, "ACCEPT")).statusCode()).isIn(403, 404);
            JsonNode accepted = live.post(live.reviewerToken(), "/dev/v1/reviews/" + caseId + "/decisions",
                    decision("accept-" + live.run, "ACCEPT"), 201);
            assertThat(accepted.path("establishesApproval").asBoolean()).isFalse();
            JsonNode reviewed = live.ownerGet("/dev/v1/captions/" + correctedId, 200);
            assertThat(reviewed.path("review").path("acceptedByAssignedReviewer").asBoolean()).isTrue();
            assertThat(reviewed.path("review").path("establishesApproval").asBoolean()).isFalse();

            // Acceptance of this exact version does not grant source-attachment rights.
            timeline.useCaption(live, correctedId, correctedVersion);
            assertThat(live.artifactCounts()).doesNotContainKey("video/mp4");

            // 9. A further correction makes a new, unreviewed version: the reviewed version stays accepted and
            //    accepted, the new one is not (review binds the exact version, never "latest"). Rendering remains blocked.
            JsonNode next = live.ownerPost("/dev/v1/captions/corrections", correction("corr-2-" + live.run, correctedId,
                    correctedVersion, tweak(corrected, " (second pass)")), 201);
            assertThat(next.path("lineage").path("correctionNumber").asInt()).isEqualTo(2);
            assertThat(next.path("lineage").path("machineVersion").path("artifactId").asString()).isEqualTo(machineId);
            assertThat(next.path("review").path("acceptedByAssignedReviewer").asBoolean()).isFalse();
            assertThat(live.ownerGet("/dev/v1/captions/" + correctedId, 200).path("review")
                    .path("acceptedByAssignedReviewer").asBoolean()).isTrue();
            timeline.useCaption(live, next.path("captionId").asString(), next.path("artifact").path("artifactVersionId").asString());

            // 10. Restart again: review reads back; render remains blocked and no output is registered.
            live.restart();
            JsonNode afterRestart = live.ownerGet("/dev/v1/captions/" + correctedId, 200);
            assertThat(afterRestart.path("review").path("acceptedByAssignedReviewer").asBoolean()).isTrue();
            assertThat(afterRestart.path("lineage").path("parent").path("artifactId").asString()).isEqualTo(machineId);
            JsonNode reviewCase = live.ownerGet("/dev/v1/reviews/" + caseId, 200);
            assertThat(reviewCase.path("reviewState").path("status").asString())
                    .isEqualTo("IDP_VERIFIED_REVIEWER_ACCEPT_CURRENT");
            assertThat(reviewCase.path("reviewState").path("humanReviewApproval").asBoolean()).isFalse();
            timeline.useCaption(live, correctedId, correctedVersion);
            assertThat(live.artifactCounts()).doesNotContainKey("video/mp4");

            // 11. Rights revocation blocks correction; render stays unavailable because workspace-scoped authority
            //     is still not bound, including after restart.
            live.revoke(attestationId, "TEST: revoked");
            HttpResponse<String> revokedCorrection = live.owner("POST", "/dev/v1/captions/corrections", correction(
                    "corr-after-revoke-" + live.run, next.path("captionId").asString(),
                    next.path("artifact").path("artifactVersionId").asString(), tweak(corrected, " (after revoke)")));
            assertThat(revokedCorrection.statusCode()).as(revokedCorrection.body()).isEqualTo(403);
            assertThat(revokedCorrection.body()).contains("RIGHTS_DECISION_REVOKED");
            live.restart();
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 3).doesNotContainKey("video/mp4");
        }
    }

    // ---- faults with their own real processes ----

    @Test
    void revokedRightsBeforeTranscriptionAreRefusedWithNoEffectAcrossRestart() throws Exception {
        try (Live live = Live.start("revoked-before")) {
            byte[] audio = stockAudio();
            String audioId = live.upload("stock-speech.wav", "audio/wav", audio);
            String version = storedArtifact(POSTGRES, live.tenant, live.owner, audioId).versionId();
            String attestationId = live.attest(audioId, version);
            live.revoke(attestationId, "TEST: revoked first");
            Map<String, Object> request = Map.of("requestId", "stt-revoked-" + live.run, "artifactId", audioId,
                    "artifactVersionId", version, "language", "en");
            HttpResponse<String> refused = live.owner("POST", "/dev/v1/speech/transcriptions", request);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
            assertThat(refused.body()).contains("RIGHTS_DECISION_REVOKED");
            assertThat(live.artifactCounts()).as("no transcript, no WebVTT, nothing but the audio")
                    .containsOnlyKeys("audio/wav");
            live.restart();
            HttpResponse<String> after = live.owner("POST", "/dev/v1/speech/transcriptions", request);
            assertThat(after.statusCode()).as(after.body()).isEqualTo(403);
            assertThat(after.body()).contains("RIGHTS_DECISION_REVOKED");
            assertThat(live.artifactCounts()).containsOnlyKeys("audio/wav");
        }
    }

    @Test
    void rightsRevokedBetweenTheMachineAndTheCorrectedVersionRefuseTheCorrectionAcrossRestart() throws Exception {
        try (Live live = Live.start("revoked-between")) {
            byte[] audio = stockAudio();
            String audioId = live.upload("stock-speech.wav", "audio/wav", audio);
            String version = storedArtifact(POSTGRES, live.tenant, live.owner, audioId).versionId();
            String attestationId = live.attest(audioId, version);
            JsonNode stt = live.ownerPost("/dev/v1/speech/transcriptions", Map.of("requestId", "stt-between-" + live.run,
                    "artifactId", audioId, "artifactVersionId", version, "language", "en"), 201);
            String machineId = stt.path("captions").path("artifact").path("artifactId").asString();
            String machineVersion = stt.path("captions").path("artifact").path("artifactVersionId").asString();
            JsonNode machine = live.ownerGet("/dev/v1/captions/" + machineId, 200);
            live.revoke(attestationId, "TEST: revoked between");
            Map<String, Object> request = correction("corr-between-" + live.run, machineId, machineVersion, correctedCues(machine));
            HttpResponse<String> refused = live.owner("POST", "/dev/v1/captions/corrections", request);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
            assertThat(refused.body()).contains("RIGHTS_DECISION_REVOKED");
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 1);
            live.restart();
            HttpResponse<String> after = live.owner("POST", "/dev/v1/captions/corrections", request);
            assertThat(after.statusCode()).as(after.body()).isEqualTo(403);
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 1);
            // The immutable machine artifact remains stored, but revoked source rights block disclosure.
            HttpResponse<String> readback = live.owner("GET", "/dev/v1/captions/" + machineId, null);
            assertThat(readback.statusCode()).as(readback.body()).isEqualTo(403);
            assertThat(readback.body()).contains("RIGHTS_DECISION_REVOKED");
        }
    }

    @Test
    void killedWhisperWorkerFencesTheRequestAndFreshSubmissionReplaysDurably() throws Exception {
        try (Live live = Live.start("unknown")) {
            byte[] audio = stockAudio();
            String audioId = live.upload("stock-speech.wav", "audio/wav", audio);
            String version = storedArtifact(POSTGRES, live.tenant, live.owner, audioId).versionId();
            live.attest(audioId, version);
            Map<String, Object> request = Map.of("requestId", "stt-unknown-" + live.run, "artifactId", audioId,
                    "artifactVersionId", version, "language", "en");

            // SIGKILL the real whisper-cli worker (a descendant of THIS launcher only) as soon as it appears.
            AtomicBoolean killed = new AtomicBoolean();
            AtomicBoolean stop = new AtomicBoolean();
            Path runtime = Path.of(System.getenv("MEDIA_WHISPER_TINY_ROOT")).resolve("runtimes/whisper-tiny-v1");
            Thread killer = new Thread(() -> {
                while (!stop.get() && !killed.get()) {
                    live.launcher.toHandle().descendants()
                            .filter(handle -> handle.info().command().map(command ->
                                    command.equals(runtime.resolve("whisper-cli").toString())
                                    || (command.equals(runtime.resolve("ld-linux-x86-64.so.2").toString())
                                    && handle.info().arguments().map(arguments -> java.util.Arrays.asList(arguments)
                                            .contains(runtime.resolve("whisper-cli").toString())).orElse(false)))
                                    .orElse(false))
                            .findFirst().ifPresent(worker -> killed.set(worker.destroyForcibly()));
                    try { Thread.sleep(5); } catch (InterruptedException interrupted) { return; }
                }
            }, "j03-whisper-killer");
            killer.setDaemon(true);
            killer.start();
            HttpResponse<String> unknown;
            try {
                unknown = live.owner("POST", "/dev/v1/speech/transcriptions", request);
            } finally {
                stop.set(true);
                killer.join(1000);
            }
            assertThat(killed.get()).as("a real whisper-cli worker process was killed mid-run").isTrue();
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(503);
            assertThat(unknown.body()).contains("SPEECH_OUTCOME_UNKNOWN").contains("\"retrySafe\":false")
                    .doesNotContain("\"transcript\"");
            assertThat(live.artifactCounts()).as("UNKNOWN registered nothing: no transcript, no WebVTT")
                    .containsOnlyKeys("audio/wav");

            // An ambiguous request cannot dispatch again, including after restart.
            for (int attempt = 0; attempt < 2; attempt++) {
                if (attempt == 1) live.restart();
                HttpResponse<String> fenced = live.owner("POST", "/dev/v1/speech/transcriptions", request);
                assertThat(fenced.statusCode()).as(fenced.body()).isEqualTo(503);
                assertThat(fenced.body()).contains("REQUEST_OUTCOME_UNKNOWN");
                assertThat(live.artifactCounts()).containsOnlyKeys("audio/wav");
            }
            // A new explicit submission completes once and can subsequently be replayed.
            Map<String, Object> fresh = new HashMap<>(request);
            fresh.put("requestId", "stt-fresh-" + live.run);
            JsonNode retried = live.ownerPost("/dev/v1/speech/transcriptions", fresh, 201);
            assertThat(normalize(retried.path("text").asString())).contains("big buck bunny is by the blender foundation");
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 1).containsEntry("application/json", 1);
            // A further retry (also across a restart) replays the first registered outputs: the durable request ledger
            // maps the requestId to the transcript and WebVTT artifacts, so the recognizer (nondeterministic under GPU
            // contention) is never re-run and the response is always HTTP 200 with the same artifacts, never a 409.
            String firstTranscript = retried.path("transcript").path("artifact").path("artifactId").asString();
            String firstCaptions = retried.path("captions").path("artifact").path("artifactId").asString();
            for (int attempt = 0; attempt < 2; attempt++) {
                if (attempt == 1) live.restart();
                HttpResponse<String> again = live.owner("POST", "/dev/v1/speech/transcriptions", fresh);
                System.out.println("J03_RETRY_AFTER_SUCCESS attempt=" + attempt + " status=" + again.statusCode());
                assertThat(again.statusCode()).as(again.body()).isEqualTo(200);
                JsonNode replay = JSON.readTree(again.body());
                assertThat(replay.path("replayed").asBoolean()).isTrue();
                assertThat(replay.path("transcript").path("artifact").path("artifactId").asString()).isEqualTo(firstTranscript);
                assertThat(replay.path("captions").path("artifact").path("artifactId").asString()).isEqualTo(firstCaptions);
                assertThat(normalize(replay.path("text").asString())).isEqualTo(normalize(retried.path("text").asString()));
                assertThat(live.artifactCounts()).containsEntry("text/vtt", 1).containsEntry("application/json", 1);
                assertThat(live.ownerGet("/dev/v1/speech/outputs/" + firstTranscript, 200).path("lineage").path("requestId")
                        .asString()).isEqualTo("stt-fresh-" + live.run);
            }
            // The same requestId for a different request is a conflict, never a second output.
            Path root = stockAudioPath().getParent().getParent();
            byte[] otherAudio = Files.readAllBytes(root.resolve("j16-generated-stock-v1/stock-speech.wav"));
            assertThat(sha256(otherAudio)).isEqualTo("1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe");
            String otherId = live.upload("other-stock.wav", "audio/wav", otherAudio);
            String otherVersion = storedArtifact(POSTGRES, live.tenant, live.owner, otherId).versionId();
            assertThat(live.ownerGet("/dev/v1/rights/artifacts/" + otherId + "/versions/" + otherVersion
                    + "/attestations", 200).path("processingAdmissionByPurpose").path("transcription")
                    .path("verdict").asString()).isEqualTo("ADMITTED");
            HttpResponse<String> reused = live.owner("POST", "/dev/v1/speech/transcriptions", Map.of(
                    "requestId", "stt-fresh-" + live.run, "artifactId", otherId,
                    "artifactVersionId", otherVersion, "language", "en"));
            assertThat(reused.statusCode()).as(reused.body()).isEqualTo(409);
            assertThat(live.artifactCounts()).containsEntry("text/vtt", 1);
        }
    }

    // ---- helpers ----

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
    }

    /** A test edit on top of the machine cues preserves their timing. */
    private static List<Map<String, Object>> correctedCues(JsonNode machine) {
        List<Map<String, Object>> cues = new ArrayList<>();
        for (JsonNode cue : machine.path("cues")) {
            String text = cue.path("text").asString().strip();
            cues.add(Map.of("startMillis", cue.path("startMillis").asLong(), "endMillis", cue.path("endMillis").asLong(),
                    "text", text));
        }
        assertThat(cues).isNotEmpty();
        return tweak(cues, " [test edit]");
    }

    private static List<Map<String, Object>> tweak(List<Map<String, Object>> cues, String suffix) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < cues.size(); i++) {
            Map<String, Object> cue = new HashMap<>(cues.get(i));
            if (i == cues.size() - 1) cue.put("text", cue.get("text") + suffix);
            out.add(cue);
        }
        return out;
    }

    private static Map<String, Object> correction(String requestId, String artifactId, String version,
                                                  List<Map<String, Object>> cues) {
        return Map.of("requestId", requestId, "baseArtifactId", artifactId, "expectedVersionId", version, "cues", cues);
    }

    private static Map<String, Object> decision(String requestId, String decision) {
        return Map.of("requestId", requestId, "expectedCaseRevision", 0, "decision", decision,
                "reason", "TEST: DEV_ONLY assigned-reviewer decision on the exact corrected caption version",
                "scope", "QUALITY", "confirmed", true);
    }

    /** Keeps the first {@code seconds} of a 16 kHz mono PCM16 WAV (rewrites the header; drops other chunks). */
    private static byte[] trim(byte[] wav, int seconds) {
        int dataAt = -1;
        for (int i = 12; i + 8 < wav.length; ) {
            String id = new String(wav, i, 4, StandardCharsets.US_ASCII);
            int size = ByteBuffer.wrap(wav, i + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (id.equals("data")) { dataAt = i + 8; break; }
            i += 8 + size + (size & 1);
        }
        assertThat(dataAt).isPositive();
        int data = Math.min(seconds * 16_000 * 2, wav.length - dataAt);
        ByteBuffer out = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + data).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(16_000).putInt(32_000).putShort((short) 2)
                .putShort((short) 16).put("data".getBytes(StandardCharsets.US_ASCII)).putInt(data);
        out.put(wav, dataAt, data);
        return out.array();
    }

    /** One real launcher process plus the harness around it. */
    static final class Live implements AutoCloseable {
        private final PostgreSQLContainer<?> postgres;
        private final LocalStackContainer localstack;
        final String run = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final String tenant;
        final String owner;
        final String reviewer;
        final String other;
        final String bucket;
        final String schema;
        final int port;
        final Path services;
        final Path log;
        final String classpath;
        final Map<String, String> environment;
        final MediaDevIssuerHeadlessAuthFixture auth;
        final Path options;
        final Map<String, String[]> licensedSources = new HashMap<>();
        Process launcher;
        boolean passed;

        private Live(String name, PostgreSQLContainer<?> postgres, LocalStackContainer localstack) throws Exception {
            this.postgres = postgres;
            this.localstack = localstack;
            tenant = "tenant-dev-j03-" + name + "-" + run;
            other = "test-principal-other-" + run;
            bucket = "media-dev-j03-" + name + "-" + run;
            schema = "media_dev_j03_" + name.replace('-', '_') + "_" + run;
            try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
            services = Files.createTempDirectory("media-dev-j03-services-");
            log = Files.createTempFile("media-dev-j03-process-", ".log");
            try (var s3 = s3(localstack)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            classpath = services + java.io.File.pathSeparator + childClasspath;
            auth = new MediaDevIssuerHeadlessAuthFixture(postgres, services.resolve("shared-auth"),
                    UUID.randomUUID().toString().replace("-", ""), tenant, "test-principal-owner-" + run, Set.of(
                            "media.operation.artifact.derive.v1", "media.operation.transcription-submission.v1",
                            "media.operation.caption-draft-write.v1", "media.operation.caption-version-write.v1",
                            "media.operation-slice.create-project.v1", "media.operation.project-timeline.read.v1",
                            "media.operation.project-timeline.write.v1", "media.operation.action.submit-render.v1"));
            owner = auth.principal();
            reviewer = auth.addMember(tenant, "test-principal-reviewer-" + run, Set.of()).principal();
            environment = new HashMap<>(environment(postgres, localstack, bucket, port, schema));
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_RIGHTS_AUTHORITY", "postgresql");
            environment.put("MEDIA_SOURCE_AUTHORIZATION_AUTHORITY_ID", "postgresql-media-source-authorization");
            environment.put("MEDIA_DEV_REVIEW_ENABLED", "true");
            environment.put("MEDIA_DEV_CAPTION_REVIEW_REQUIRED", "true");
            String tinyRoot = System.getenv("MEDIA_WHISPER_TINY_ROOT");
            assertThat(tinyRoot).as("verified private DEV Tiny bundle").isNotBlank();
            Path tiny = Path.of(tinyRoot).toRealPath();
            Path root = stockAudioPath().getParent().getParent().getParent().getParent();
            environment.put("MEDIA_WHISPER_MODEL_ROOT", tiny.toString());
            environment.put("MEDIA_WHISPER_DEV_MODEL_KEY", "whisper-tiny-multilingual");
            environment.put("MEDIA_WHISPER_CPP_BIN", tiny.resolve("runtimes/whisper-tiny-v1/whisper-cli").toString());
            environment.put("MEDIA_WHISPER_CPP_THREADS", "4");
            environment.put("MEDIA_DEV_SPEECH_TIMEOUT_SECONDS", "90");
            // Select existing catalog entries without changing their grants. The J16
            // project variant shares a digest with its transcription entry, so a
            // scoped catalog avoids ambiguous automatic registration.
            JsonNode catalog = JSON.readTree(Files.readString(root.resolve(
                    "config/development/verified-source-license-catalog.json")));
            List<JsonNode> entries = new ArrayList<>();
            for (JsonNode entry : catalog.path("entries")) {
                String id = entry.path("id").asString();
                if (id.equals("media-verified-generated-j03-stock-speech-v1")
                        || id.equals("media-verified-generated-j16-stock-speech-v1")) entries.add(entry);
            }
            assertThat(entries).hasSize(2);
            Path scopedCatalog = services.resolve("verified-source-license-catalog.json");
            Files.writeString(scopedCatalog, JSON.writeValueAsString(Map.of("schemaVersion", 2, "entries", entries)));
            environment.put("MEDIA_LICENSE_SOURCE_CATALOG_FILE", scopedCatalog.toString());
            environment.put("MEDIA_LICENSE_EVIDENCE_ROOT", root.toString());
            auth.configure(environment);
            auth.configureProductLicenseRegistrar(environment, "j03-product-registrar-" + run,
                    services.resolve("product-registrar.secret"));
            auth.configureLicenseRegistrar(environment, "j03-derived-registrar-" + run,
                    services.resolve("derived-registrar.secret"));
            options = auth.writeJavaOptionsArgFile(services.resolve("launcher-private.jvmargs"));
            environment.remove("JAVA_TOOL_OPTIONS");
        }

        private static final List<String> PERMISSIONS = List.of("media:project:dev:create",
                "media:project:dev:read", "media:project:dev:write", "media:artifact:create",
                "media:artifact:write", "media:artifact:read", "media:artifact:derive");

        String ownerToken() { return auth.token(PERMISSIONS, 900); }
        String reviewerToken() { return auth.tokenForTenant(tenant, "test-principal-reviewer-" + run, PERMISSIONS, 900); }
        String otherToken() { return auth.tokenForTenant(tenant, other, PERMISSIONS, 900); }
        String readOnlyToken() { return auth.token(List.of("media:project:dev:read", "media:artifact:read"), 900); }

        static Live start(String name) throws Exception {
            return start(name, POSTGRES, LOCALSTACK);
        }

        static Live start(String name, PostgreSQLContainer<?> postgres, LocalStackContainer localstack) throws Exception {
            String tiny = System.getenv("MEDIA_WHISPER_TINY_ROOT");
            assumeTrue(tiny != null && !tiny.isBlank(), "verified private DEV Tiny bundle is required");
            assumeTrue(Files.isExecutable(Path.of(tiny).resolve("runtimes/whisper-tiny-v1/whisper-cli")),
                    "verified private DEV Tiny executable is required");
            Live live = new Live(name, postgres, localstack);
            try {
                live.launcher = startCorrectionLauncher(live.classpath, live.environment, live.options, live.log);
                awaitReady(live.launcher, live.port, live.log);
                live.auth.selectWorkspaceContext(live.port, live.ownerToken());
                return live;
            } catch (Exception | AssertionError failure) {
                try { live.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        void restart() throws Exception {
            stopLauncher(launcher);
            launcher = startCorrectionLauncher(classpath, environment, options, log);
            awaitReady(launcher, port, log);
            auth.selectWorkspaceContext(port, ownerToken());
        }

        String upload(String fileName, String contentType, byte[] bytes) throws Exception {
            return MediaDevLiveFixtures.upload(port, tenant, owner, ownerToken(), run + "-" + fileName, fileName, contentType, bytes);
        }

        String attest(String artifactId, String version) throws Exception {
            JsonNode rights = ownerGet("/dev/v1/rights/artifacts/" + artifactId + "/versions/" + version
                    + "/attestations", 200);
            assertThat(rights.path("processingAdmissionByPurpose").path("transcription").path("verdict").asString())
                    .isEqualTo("ADMITTED");
            assertThat(rights.path("attestations").get(0).path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            String attestation = rights.path("attestations").get(0).path("attestationId").asString();
            licensedSources.put(attestation, new String[] {artifactId, version});
            return attestation;
        }

        void revoke(String attestation, String reason) throws Exception {
            String[] source = licensedSources.get(attestation);
            assertThat(source).isNotNull();
            JsonNode revoked = post(correctionRegistrarToken(environment),
                    "/api/v1/rights/verified-license-registrations/" + attestation + "/revoke",
                    Map.of("catalogEntryId", "media-verified-generated-j03-stock-speech-v1",
                            "artifactId", source[0], "artifactVersionId", source[1],
                            "reason", reason), 200);
            assertThat(revoked.path("status").asString()).isEqualTo("REVOKED");
        }

        HttpResponse<String> send(String token, String method, String path, Object body) throws Exception {
            return MediaDevLiveFixtures.send(port, tenant, token, method, path, body == null ? null : JSON.writeValueAsString(body));
        }
        HttpResponse<String> owner(String method, String path, Object body) throws Exception { return send(ownerToken(), method, path, body); }
        JsonNode post(String token, String path, Object body, int status) throws Exception { return MediaDevLiveFixtures.post(port, tenant, token, path, body, status); }
        JsonNode get(String token, String path, int status) throws Exception { return MediaDevLiveFixtures.get(port, tenant, token, path, status); }
        JsonNode ownerPost(String path, Object body, int status) throws Exception { return post(ownerToken(), path, body, status); }
        JsonNode ownerGet(String path, int status) throws Exception { return get(ownerToken(), path, status); }

        /** Durable artifacts of the owner by content type (what a refused or unknown step must not have changed). */
        Map<String, Integer> artifactCounts() throws Exception {
            Map<String, Integer> counts = new TreeMap<>();
            try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                 var statement = connection.prepareStatement("SELECT content_type, count(*) FROM media_artifacts "
                         + "WHERE tenant_id=? AND principal_id=? GROUP BY content_type")) {
                statement.setString(1, tenant);
                statement.setString(2, owner);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) counts.put(rows.getString(1), rows.getInt(2));
                }
            }
            return counts;
        }

        Timeline timeline(String captionId, String captionVersion) throws Exception {
            String workspaceId = ownerGet("/dev/v1/context", 200).path("selectedAuthorizedWorkspaceId").asString();
            JsonNode created = ownerPost("/dev/v1/projects", Map.of("selectedAuthorizedWorkspaceId", workspaceId,
                    "title", "J-03 captions " + run, "requestId", "j03-project-" + run), 201);
            String projectId = created.path("project").path("projectId").asString();
            String head = created.path("initialRevision").path("revisionId").asString();
            head = ownerPost("/dev/v1/projects/" + projectId + "/timelines", Map.of("expectedHeadRevisionId", head,
                    "timelineId", "timeline-main", "requestId", "j03-timeline-create-" + run), 201)
                    .path("revision").path("revisionId").asString();
            Timeline timeline = new Timeline(projectId, head);
            timeline.edit(this, List.of(
                    Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                    Map.of("type", "addTrack", "trackId", "caption-main", "sceneId", "scene-main", "trackKind", "CAPTION", "order", 0)));
            return timeline;
        }

        static Map<String, Object> time(long ticks) {
            return Map.of("ticks", Long.toString(ticks), "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY");
        }

        static Map<String, Object> captionClip(String captionId, String captionVersion) {
            return Map.of("type", "putClip", "clip", Map.of("clipId", "clip-captions", "sceneId", "scene-main",
                    "trackId", "caption-main", "source", Map.of("artifactId", captionId, "artifactVersionId", captionVersion),
                    "sourceIn", Map.of("ticks", "0", "rateNumerator", "24", "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                    "sourceOut", Map.of("ticks", "264", "rateNumerator", "24", "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                    "storyStart", time(0), "storyDuration", time(264)));
        }

        @Override public void close() throws Exception {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            try { auth.close(); } finally {
                dropSchema(postgres, schema);
                deleteBucket(localstack, bucket);
                deleteTree(services);
                Files.deleteIfExists(log);
            }
        }
    }

    /** Project head tracking for the render steps. */
    private static final class Timeline {
        final String projectId;
        String head;
        Timeline(String projectId, String head) { this.projectId = projectId; this.head = head; }

        void edit(Live live, List<?> edits) throws Exception {
            head = live.ownerPost("/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    Map.of("expectedHeadRevisionId", head, "edits", edits,
                            "requestId", "j03-timeline-edit-" + live.run + "-" + head), 201)
                    .path("revision").path("revisionId").asString();
        }

        void useCaption(Live live, String captionId, String version) throws Exception {
            HttpResponse<String> refused = live.owner("POST", "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    Map.of("expectedHeadRevisionId", head, "edits", List.of(Live.captionClip(captionId, version)),
                            "requestId", "j03-attach-refused-" + UUID.randomUUID()));
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(503);
            assertThat(refused.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
        }
    }
}
