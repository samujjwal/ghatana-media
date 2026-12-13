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

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevAudioSupport.*;
import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-07 fault suite against a real launcher process (PostgreSQL + S3) and the REAL FFmpeg: invalid parameters refused
 * before any processing, rights missing/revoked (a replay included), stale and foreign versions, the real FFmpeg process
 * SIGKILLed mid-run (outcome UNKNOWN, then exactly one registration on retry), the launcher itself SIGKILLed mid-run
 * (dead-owner reclaim, one registration), the wall-clock deadline, and restart readback. The configured FFmpeg is a
 * wrapper that logs each filter-graph invocation (so "nothing ran" is observable) and execs the real binary. Audio is a
 * clearly synthetic tone-plus-noise clip; principals and statements are TEST identities.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevAudioRestorationFaultIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private static final Map<String, Object> OPS = Map.of("declip", Map.of("threshold", 10),
            "dehum", Map.of("frequencyHz", 50), "denoise", Map.of("reductionDb", 12, "noiseFloorDb", -50, "trackNoise", true));

    private static Map<String, Object> body(String requestId, String artifactId, String version, Object operations) {
        Map<String, Object> body = new HashMap<>();
        body.put("requestId", requestId);
        body.put("artifactId", artifactId);
        body.put("artifactVersionId", version);
        if (operations != null) body.put("operations", operations);
        return body;
    }

    private static HttpResponse<String> restore(int port, String tenant, String token, Map<String, Object> body) throws Exception {
        return send(port, tenant, token, "POST", "/dev/v1/audio/restorations", JSON.writeValueAsString(body));
    }

    private static String code(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body()).path("error").path("code").asString();
    }

    private static String storedWorkspaceId(PostgreSQLContainer<?> postgres, String tenant, String principal,
                                            String artifactId, String artifactVersionId) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(
                     postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT workspace_id FROM media_artifacts WHERE tenant_id=? AND artifact_id=? AND principal_id=? AND version_id=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifactId);
            statement.setString(3, principal);
            statement.setString(4, artifactVersionId);
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).as("media_artifacts workspace for " + artifactId).isTrue();
                String workspaceId = row.getString("workspace_id");
                assertThat(row.next()).as("exactly one durable workspace row for " + artifactId).isFalse();
                return workspaceId;
            }
        }
    }

    @Test
    void faultsLeaveExactlyTheRightRegistrationsAndNeverRunTheEngineWhenRefused() throws Exception {
        assumeTrue(ffmpeg() != null && ffprobe() != null, "FFmpeg/FFprobe tool paths are required");
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-audio-fault-" + run;
        String owner = null;
        String bucket = "media-dev-audio-fault-" + run.substring(0, 12);
        String schema = "media_dev_audio_fault_" + run.substring(0, 12);
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-audio-fault-services-");
        Path markers = Files.createTempDirectory("media-dev-audio-fault-markers-");
        Path log = Files.createTempFile("media-dev-audio-fault-process-", ".log");
        Process launcher = null;
        MediaDevIssuerHeadlessAuthFixture auth = null;
        boolean passed = false;
        try {
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, services.resolve("shared-auth"), run, tenant,
                    "j07-audio-fault-" + run, java.util.Set.of(
                            "media.operation.artifact.derive.v1",
                            "media.operation.project-timeline.read.v1",
                            "media.operation.project-timeline.write.v1"));
            owner = auth.principal();
            String foreignSubject = "test-principal-foreign-" + run;
            MediaDevIssuerHeadlessAuthFixture.TestMember foreignMember = auth.addMember(
                    tenant, foreignSubject, java.util.Set.of());
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Path wrapper = ffmpegWrapper(markers);
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_DEV_RENDER_FFMPEG", wrapper.toString());
            environment.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe());
            environment.put("MEDIA_DEV_AUDIO_RESTORE_TIMEOUT_SECONDS", "60");
            auth.configure(environment);
            List<String> permissions = List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:project:dev:read", "media:project:dev:write", "media:job:create", "media:job:read");
            String token = auth.syntheticHumanExplorerToken(permissions, 840);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            auth.selectWorkspaceContext(port, token);

            byte[] sourceBytes = wav(24_000, syntheticClip(24_000, 6.0, 7L));
            String sourceId = upload(port, tenant, owner, token, "j07-fault-source-" + run, "source.wav", "audio/wav", sourceBytes);
            String version = storedArtifact(POSTGRES, tenant, owner, sourceId).versionId();
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(1);

            // ---- invalid parameters are refused before any rights call, source read or engine start ----
            List<Object> invalidOperations = new ArrayList<>();
            invalidOperations.add(Map.of());
            invalidOperations.add(Map.of("denoise", Map.of("reductionDb", 99)));
            invalidOperations.add(Map.of("denoise", Map.of("noiseFloorDb", -5)));
            invalidOperations.add(Map.of("declip", Map.of("threshold", 0)));
            invalidOperations.add(Map.of("dehum", Map.of("frequencyHz", 55)));
            invalidOperations.add(Map.of("normalize", Map.of("targetLufs", -5)));
            invalidOperations.add(Map.of("reverb", Map.of("amount", 1)));
            invalidOperations.add(Map.of("denoise", Map.of("reductionDb", "12")));
            invalidOperations.add(Map.of("dehum", Map.of()));
            invalidOperations.add(Map.of("declip", Map.of("threshold", 10.5)));
            invalidOperations.add(Map.of("denoise", Map.of("trackNoise", "yes")));
            invalidOperations.add("denoise");
            int index = 0;
            for (Object operations : invalidOperations) {
                HttpResponse<String> refused = restore(port, tenant, token, body("j07-invalid-" + index++ + "-" + run, sourceId, version, operations));
                assertThat(refused.statusCode()).as(operations + " -> " + refused.body()).isBetween(400, 422);
                assertThat(refused.statusCode()).isNotEqualTo(403); // never reached the rights check
            }
            Map<String, Object> unknownField = body("j07-extra-" + run, sourceId, version, OPS);
            unknownField.put("outputFormat", "mp3");
            assertThat(restore(port, tenant, token, unknownField).statusCode()).isBetween(400, 422);
            assertThat(restore(port, tenant, token, body("j07-noops-" + run, sourceId, version, null)).statusCode()).isBetween(400, 422);
            HttpResponse<String> typed = restore(port, tenant, token, body("j07-typed-" + run, sourceId, version,
                    Map.of("dehum", Map.of("frequencyHz", 55))));
            assertThat(typed.statusCode()).isEqualTo(422);
            assertThat(code(typed)).isEqualTo("AUDIO_PARAMETERS_INVALID");
            assertThat(invocations(markers)).as("no engine process started for any invalid request").isZero();
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(1);

            // ---- rights missing: refused, nothing processed or registered ----
            HttpResponse<String> noRights = restore(port, tenant, token, body("j07-norights-" + run, sourceId, version, OPS));
            assertThat(noRights.statusCode()).as(noRights.body()).isEqualTo(403);
            assertThat(code(noRights)).isEqualTo("RIGHTS_DECISION_DENIED");
            assertThat(invocations(markers)).isZero();

            // ---- stale / unknown / foreign versions ----
            JsonNode attested = post(port, tenant, token, "/dev/v1/rights/attestations", Map.of("artifactId", sourceId,
                    "artifactVersionId", version, "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: synthetic tone-plus-noise clip generated by the test; no real person or rights"), 201);
            String attestationId = attested.path("attestationId").asString();
            String staleVersion = "sha256:" + "0".repeat(64);
            HttpResponse<String> stale = restore(port, tenant, token, body("j07-stale-" + run, sourceId, staleVersion, OPS));
            assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
            assertThat(code(stale)).isEqualTo("SOURCE_VERSION_STALE");
            assertThat(JSON.readTree(stale.body()).path("error").path("details").path("currentVersionId").asString()).isEqualTo(version);
            assertThat(restore(port, tenant, token, body("j07-unknown-" + run, "does-not-exist-" + run, version, OPS)).statusCode())
                    .isEqualTo(404);
            String foreign = auth.tokenForTenant(tenant, foreignSubject, permissions);
            auth.selectWorkspaceContext(port, foreign, tenant, foreignMember.workspace());
            assertThat(restore(port, tenant, foreign, body("j07-foreign-" + run, sourceId, version, OPS)).statusCode()).isEqualTo(404);
            assertThat(invocations(markers)).isZero();

            // ---- the REAL FFmpeg process is SIGKILLed mid-run: UNKNOWN, nothing registered; retry registers once ----
            token = auth.syntheticHumanExplorerToken(permissions, 840);
            Files.createFile(markers.resolve("kill-once"));
            String killedToken = token;
            CompletableFuture<HttpResponse<String>> pending = CompletableFuture.supplyAsync(() -> {
                try { return restore(port, tenant, killedToken, body("j07-killed-" + run, sourceId, version, OPS)); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            long pid = awaitPid(markers.resolve("pid"));
            Thread.sleep(400);
            Process kill = new ProcessBuilder("kill", "-9", Long.toString(pid)).start();
            assertThat(kill.waitFor(10, TimeUnit.SECONDS)).isTrue();
            HttpResponse<String> unknown = pending.get(60, TimeUnit.SECONDS);
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(503);
            assertThat(code(unknown)).isEqualTo("AUDIO_RESTORATION_OUTCOME_UNKNOWN");
            assertThat(JSON.readTree(unknown.body()).path("error").path("details").path("outcome").asString()).isEqualTo("UNKNOWN");
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).as("nothing registered after UNKNOWN").isEqualTo(1);
            assertThat(invocations(markers)).isEqualTo(1);
            // retry of the SAME requestId: runs again, registers exactly once
            JsonNode retried = JSON.readTree(assertStatus(restore(port, tenant, token, body("j07-killed-" + run, sourceId, version, OPS)), 201));
            String restoredId = retried.path("outputId").asString();
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(2);
            assertThat(invocations(markers)).isEqualTo(2);
            JsonNode again = JSON.readTree(assertStatus(restore(port, tenant, token, body("j07-killed-" + run, sourceId, version, OPS)), 200));
            assertThat(again.path("outputId").asString()).isEqualTo(restoredId);
            assertThat(again.path("replayed").asBoolean()).isTrue();
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).as("single registration").isEqualTo(2);
            assertThat(invocations(markers)).as("a replay never re-runs the engine").isEqualTo(2);
            byte[] restoredBytes = s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, owner, restoredId));
            assertThat(sha256(restoredBytes)).isEqualTo(retried.path("artifact").path("sha256").asString());
            assertThat(decodeWithFfmpeg(restoredBytes).samples().length).isEqualTo(decodeWithFfmpeg(sourceBytes).samples().length);
            assertThat(s3Bytes(LOCALSTACK, bucket, storedArtifact(POSTGRES, tenant, owner, sourceId))).as("source preserved").isEqualTo(sourceBytes);

            // ---- rights revoked: even a replay of a completed request is refused, nothing runs ----
            post(port, tenant, token, "/dev/v1/rights/attestations/" + attestationId + "/revoke", Map.of("reason", "TEST: revoked"), 200);
            HttpResponse<String> revokedReplay = restore(port, tenant, token, body("j07-killed-" + run, sourceId, version, OPS));
            assertThat(revokedReplay.statusCode()).as(revokedReplay.body()).isEqualTo(403);
            assertThat(code(revokedReplay)).isEqualTo("RIGHTS_DECISION_REVOKED");
            HttpResponse<String> revokedNew = restore(port, tenant, token, body("j07-after-revoke-" + run, sourceId, version, OPS));
            assertThat(revokedNew.statusCode()).isEqualTo(403);
            assertThat(code(revokedNew)).isEqualTo("RIGHTS_DECISION_REVOKED");
            assertThat(invocations(markers)).isEqualTo(2);
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(2);
            post(port, tenant, token, "/dev/v1/rights/attestations", Map.of("artifactId", sourceId, "artifactVersionId", version,
                    "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: second statement for the synthetic clip after the revocation drill"), 201);

            // ---- restart readback ----
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = auth.syntheticHumanExplorerToken(permissions, 840);
            JsonNode reopened = get(port, tenant, token, "/dev/v1/audio/outputs/" + restoredId, 200);
            assertThat(reopened.path("artifact").path("sha256").asString()).isEqualTo(sha256(restoredBytes));
            assertThat(reopened.path("lineage").path("source").path("sha256").asString()).isEqualTo(sha256(sourceBytes));
            assertThat(reopened.path("lineage").path("filterGraph").asString()).contains("adeclip", "bandreject=f=50", "afftdn");
            JsonNode reopenedArtifact = reopened.path("artifact");
            String artifactId = URLEncoder.encode(reopenedArtifact.path("artifactId").asString(), StandardCharsets.UTF_8);
            String versionId = URLEncoder.encode(reopenedArtifact.path("artifactVersionId").asString(), StandardCharsets.UTF_8);
            String digest = "sha256:" + reopenedArtifact.path("sha256").asString();
            String encodedDigest = URLEncoder.encode(digest, StandardCharsets.UTF_8);
            String contentPath = "/dev/v1/artifacts/" + artifactId + "/content?versionId=" + versionId
                    + "&version=" + encodedDigest;
            HttpRequest contentRequest = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + contentPath))
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenant)
                    .header("If-Match", digest)
                    .GET()
                    .build();
            HttpResponse<byte[]> content = HttpClient.newHttpClient().send(contentRequest, HttpResponse.BodyHandlers.ofByteArray());
            assertThat(content.statusCode()).as(contentPath).isEqualTo(200);
            assertThat(content.headers().firstValue("Content-Type")).contains("audio/wav");
            assertThat(content.body()).isEqualTo(restoredBytes);
            assertThat(sha256(content.body())).isEqualTo(digest.substring("sha256:".length()));
            JsonNode replayAfterRestart = JSON.readTree(assertStatus(restore(port, tenant, token,
                    body("j07-killed-" + run, sourceId, version, OPS)), 200));
            assertThat(replayAfterRestart.path("outputId").asString()).isEqualTo(restoredId);
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(2);
            assertThat(invocations(markers)).isEqualTo(2);

            // ---- the launcher itself is SIGKILLed while FFmpeg runs: outcome unknown; reclaim and one registration ----
            Files.createFile(markers.resolve("slow"));
            String hardKillToken = token;
            CompletableFuture<Object> inFlight = CompletableFuture.supplyAsync(() -> {
                try { return restore(port, tenant, hardKillToken, body("j07-hardkill-" + run, sourceId, version, OPS)); }
                catch (Exception expected) { return expected; }
            });
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
            while (invocations(markers) < 3 && System.nanoTime() < deadline) Thread.sleep(50);
            assertThat(invocations(markers)).as("the engine started for the hard-kill request").isEqualTo(3);
            Thread.sleep(300);
            launcher.destroyForcibly();
            assertThat(launcher.waitFor(15, TimeUnit.SECONDS)).isTrue();
            inFlight.get(60, TimeUnit.SECONDS); // connection reset; the caller learns nothing about the outcome
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).as("nothing registered by the killed launcher").isEqualTo(2);
            Files.deleteIfExists(markers.resolve("slow"));
            // third launcher process: also a 2 second engine deadline
            environment.put("MEDIA_DEV_AUDIO_RESTORE_TIMEOUT_SECONDS", "2");
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = auth.syntheticHumanExplorerToken(permissions, 840);
            JsonNode reclaimed = JSON.readTree(assertStatus(restore(port, tenant, token,
                    body("j07-hardkill-" + run, sourceId, version, OPS)), 201));
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).as("exactly one registration after reclaim").isEqualTo(3);
            assertThat(JSON.readTree(assertStatus(restore(port, tenant, token,
                    body("j07-hardkill-" + run, sourceId, version, OPS)), 200)).path("outputId").asString())
                    .isEqualTo(reclaimed.path("outputId").asString());
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(3);

            // ---- wall-clock deadline: a run slower than the budget is killed and reported UNKNOWN ----
            Files.createFile(markers.resolve("slow"));
            long started = System.nanoTime();
            HttpResponse<String> timedOut = restore(port, tenant, token, body("j07-deadline-" + run, sourceId, version, OPS));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertThat(timedOut.statusCode()).as(timedOut.body()).isEqualTo(503);
            assertThat(code(timedOut)).isEqualTo("AUDIO_RESTORATION_OUTCOME_UNKNOWN");
            assertThat(JSON.readTree(timedOut.body()).path("error").path("details").path("reason").asString()).isEqualTo("TIMED_OUT");
            assertThat(elapsedMillis).as("the engine was cut off at the deadline").isLessThan(15_000);
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(3);
            Files.deleteIfExists(markers.resolve("slow"));
            JsonNode deadlineRetry = JSON.readTree(assertStatus(restore(port, tenant, token,
                    body("j07-deadline-" + run, sourceId, version, OPS)), 201));
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(4);

            // ---- measured source/restored comparison against an exact synthetic clean reference ----
            short[] cleanReferenceSamples = new short[24_000 * 6];
            for (int frame = 0; frame < cleanReferenceSamples.length; frame++) {
                double timeSeconds = frame / 24_000.0;
                double clean = 6_000 * Math.sin(2 * Math.PI * 220 * timeSeconds)
                        + 3_000 * Math.sin(2 * Math.PI * 660 * timeSeconds);
                cleanReferenceSamples[frame] = (short) Math.round(clean);
            }
            byte[] cleanReferenceBytes = wav(24_000, cleanReferenceSamples);
            String cleanReferenceId = upload(port, tenant, owner, token, "j07-fault-clean-reference-" + run,
                    "clean-reference.wav", "audio/wav", cleanReferenceBytes);
            StoredArtifact sourceRow = storedArtifact(POSTGRES, tenant, owner, sourceId);
            StoredArtifact candidateRow = storedArtifact(POSTGRES, tenant, owner, restoredId);
            StoredArtifact referenceRow = storedArtifact(POSTGRES, tenant, owner, cleanReferenceId);
            String candidateVersion = retried.path("artifact").path("artifactVersionId").asString();
            assertThat(sourceRow.versionId()).isEqualTo(version);
            assertThat(candidateRow.versionId()).isEqualTo(candidateVersion);
            assertThat(referenceRow.versionId()).isNotEqualTo(sourceRow.versionId());
            assertThat(s3Bytes(LOCALSTACK, bucket, sourceRow)).isEqualTo(sourceBytes);
            assertThat(s3Bytes(LOCALSTACK, bucket, candidateRow)).isEqualTo(restoredBytes);
            assertThat(s3Bytes(LOCALSTACK, bucket, referenceRow)).isEqualTo(cleanReferenceBytes);
            post(port, tenant, token, "/dev/v1/rights/attestations", Map.of(
                    "artifactId", cleanReferenceId, "artifactVersionId", referenceRow.versionId(),
                    "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: exact mathematical tone reference generated by this test; no recording or real-world rights"), 201);
            Map<String, Object> compareRequest = Map.of("requestId", "j07-fault-compare-" + run,
                    "source", Map.of("artifactId", sourceId, "artifactVersionId", sourceRow.versionId()),
                    "restored", Map.of("artifactId", restoredId, "artifactVersionId", candidateRow.versionId()),
                    "reference", Map.of("artifactId", cleanReferenceId, "artifactVersionId", referenceRow.versionId()));
            JsonNode comparison = post(port, tenant, token, "/dev/v1/audio/comparisons", compareRequest, 201);
            String comparisonId = comparison.path("outputId").asString();
            JsonNode report = comparison.path("report");
            assertThat(report.path("source").path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(report.path("source").path("artifactVersionId").asString()).isEqualTo(sourceRow.versionId());
            assertThat(report.path("source").path("sha256").asString()).isEqualTo(sourceRow.sha256());
            assertThat(report.path("restored").path("artifactId").asString()).isEqualTo(restoredId);
            assertThat(report.path("restored").path("artifactVersionId").asString()).isEqualTo(candidateRow.versionId());
            assertThat(report.path("restored").path("sha256").asString()).isEqualTo(candidateRow.sha256());
            assertThat(report.path("reference").path("artifactId").asString()).isEqualTo(cleanReferenceId);
            assertThat(report.path("reference").path("artifactVersionId").asString()).isEqualTo(referenceRow.versionId());
            assertThat(report.path("reference").path("sha256").asString()).isEqualTo(referenceRow.sha256());
            MediaDevAudioSupport.Wav decodedSource = decodeWithFfmpeg(sourceBytes);
            MediaDevAudioSupport.Wav decodedCandidate = decodeWithFfmpeg(restoredBytes);
            MediaDevAudioSupport.Wav decodedReference = decodeWithFfmpeg(cleanReferenceBytes);
            assertThat(decodedSource.sampleRate()).isEqualTo(24_000);
            assertThat(decodedCandidate.samples().length).isEqualTo(decodedReference.samples().length);
            assertThat(decodedSource.samples().length).isEqualTo(decodedReference.samples().length);
            JsonNode metrics = report.path("metrics");
            double independentSourceSnr = snrDb(decodedSource.samples(), decodedReference.samples());
            double independentCandidateSnr = snrDb(decodedCandidate.samples(), decodedReference.samples());
            assertThat(metrics.path("source").path("snrDb").asDouble())
                    .isCloseTo(independentSourceSnr, org.assertj.core.data.Offset.offset(0.01));
            assertThat(metrics.path("restored").path("snrDb").asDouble())
                    .isCloseTo(independentCandidateSnr, org.assertj.core.data.Offset.offset(0.01));
            assertThat(metrics.path("delta").path("snrDb").asDouble())
                    .isCloseTo(independentCandidateSnr - independentSourceSnr,
                            org.assertj.core.data.Offset.offset(0.01));
            assertThat(metrics.path("source").path("clippedSamples").isNumber()).isTrue();
            assertThat(metrics.path("restored").path("clippedSamples").isNumber()).isTrue();

            StoredArtifact comparisonRow = storedArtifact(POSTGRES, tenant, owner, comparisonId);
            assertThat(comparison.path("artifact").path("artifactVersionId").asString())
                    .isEqualTo(comparisonRow.versionId());
            assertThat(comparison.path("artifact").path("sha256").asString()).isEqualTo(comparisonRow.sha256());
            byte[] reportBytes = s3Bytes(LOCALSTACK, bucket, comparisonRow);
            assertThat(sha256(reportBytes)).isEqualTo(comparisonRow.sha256());
            assertThat(JSON.readTree(reportBytes).path("source").path("artifactVersionId").asString())
                    .isEqualTo(sourceRow.versionId());

            // Reopen the persisted report after a fresh launcher process and read the exact JSON artifact bytes.
            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = auth.syntheticHumanExplorerToken(permissions, 840);
            JsonNode reopenedComparison = get(port, tenant, token, "/dev/v1/audio/outputs/" + comparisonId, 200);
            assertThat(reopenedComparison.path("artifact").path("artifactVersionId").asString())
                    .isEqualTo(comparisonRow.versionId());
            assertThat(reopenedComparison.path("artifact").path("sha256").asString()).isEqualTo(comparisonRow.sha256());
            assertThat(reopenedComparison.path("lineage").path("source").path("artifactVersionId").asString())
                    .isEqualTo(sourceRow.versionId());
            assertThat(reopenedComparison.path("lineage").path("restored").path("artifactVersionId").asString())
                    .isEqualTo(candidateRow.versionId());
            assertThat(reopenedComparison.path("lineage").path("reference").path("artifactVersionId").asString())
                    .isEqualTo(referenceRow.versionId());
            assertThat(reopenedComparison.path("report").path("metrics")).isEqualTo(metrics);
            String comparisonArtifactId = URLEncoder.encode(comparisonId, StandardCharsets.UTF_8);
            String comparisonVersionId = URLEncoder.encode(comparisonRow.versionId(), StandardCharsets.UTF_8);
            String comparisonDigest = "sha256:" + comparisonRow.sha256();
            String comparisonContentPath = "/dev/v1/artifacts/" + comparisonArtifactId + "/content?versionId="
                    + comparisonVersionId + "&version=" + URLEncoder.encode(comparisonDigest, StandardCharsets.UTF_8);
            HttpRequest comparisonContentRequest = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + comparisonContentPath))
                    .header("Authorization", "Bearer " + token)
                    .header("X-Tenant-Id", tenant)
                    .header("If-Match", comparisonDigest)
                    .GET()
                    .build();
            HttpResponse<byte[]> comparisonContent = HttpClient.newHttpClient().send(
                    comparisonContentRequest, HttpResponse.BodyHandlers.ofByteArray());
            assertThat(comparisonContent.statusCode()).as(comparisonContentPath).isEqualTo(200);
            assertThat(comparisonContent.headers().firstValue("Content-Type")).contains("application/json");
            assertThat(comparisonContent.body()).isEqualTo(reportBytes);
            assertThat(sha256(comparisonContent.body())).isEqualTo(comparisonDigest.substring("sha256:".length()));
            System.out.println("J07_FAULTS engineRuns=" + invocations(markers)
                    + " registeredWavs=5 (1 source + 3 restorations + 1 clean reference)");
            passed = true;
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            if (auth != null) auth.close();
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            deleteTree(markers);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("J-07 fault suite failure log retained at " + log);
        }
    }

    @Test
    void fixedRmsNoiseSuppressionUsesExactInputAndPersistsItsCandidateAcrossRestart() throws Exception {
        String configuredGateBinary = System.getenv("MEDIA_DEV_AUDIO_RMS_BLOCK_GATE_BIN");
        Path gateBinary = configuredGateBinary == null || configuredGateBinary.isBlank()
                ? Path.of(System.getProperty("user.dir"), "target/debug/examples/audio-repair-preview")
                : Path.of(configuredGateBinary);
        gateBinary = gateBinary.toAbsolutePath().normalize();
        assumeTrue(Files.isRegularFile(gateBinary) && Files.isExecutable(gateBinary),
                "the offline-built speech-audio-rust preview executable is required");
        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-rms-gate-" + run;
        String owner = "test-principal-rms-gate-" + run;
        String bucket = "media-dev-rms-gate-" + run.substring(0, 12);
        String schema = "media_dev_rms_gate_" + run.substring(0, 12);
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path services = Files.createTempDirectory("media-dev-rms-services-");
        Path log = Files.createTempFile("media-dev-rms-process-", ".log");
        Process launcher = null;
        boolean passed = false;
        try {
            try (var s3 = s3(LOCALSTACK)) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
            installDescriptors(services);
            String childClasspath = System.getProperty("media.child.classpath", "");
            assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
            String classpath = services + java.io.File.pathSeparator + childClasspath;
            Map<String, String> environment = new HashMap<>(environment(POSTGRES, LOCALSTACK, bucket, port, schema));
            environment.put("MEDIA_RIGHTS_DEV_ENABLED", "true");
            environment.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true");
            environment.put("MEDIA_DEV_AUDIO_RMS_BLOCK_GATE_BIN", gateBinary.toString());
            String token = issueDevToken(tenant, owner);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);

            short[] samples = new short[8_192];
            java.util.Random random = new java.util.Random(20261127L);
            for (int frame = 0; frame < samples.length; frame++) {
                samples[frame] = frame < 1_024 ? (short) random.nextInt(-300, 301)
                        : (short) Math.round(7_000 * Math.sin(2 * Math.PI * 440 * frame / 8_000));
            }
            byte[] sourceBytes = wav(8_000, samples);
            String sourceId = upload(port, tenant, owner, token, "rms-source-" + run, "rms-source.wav", "audio/wav", sourceBytes);
            String sourceVersion = storedArtifact(POSTGRES, tenant, owner, sourceId).versionId();
            String sourceDigestVersion = "sha256:" + sha256(sourceBytes);
            String requestId = "rms-gate-" + run;
            Map<String, Object> request = rmsRequest(requestId, sourceId, sourceVersion, sourceBytes.length, 1_024);

            Map<String, Object> digestAsVersion = rmsRequest("rms-digest-version-" + run, sourceId,
                    sourceDigestVersion, sourceBytes.length, 1_024);
            HttpResponse<String> legacyVersion = send(port, tenant, token, "POST", "/dev/v1/audio/restorations",
                    JSON.writeValueAsString(digestAsVersion));
            assertThat(legacyVersion.statusCode()).as(legacyVersion.body()).isEqualTo(409);
            assertPxdOutcome(JSON.readTree(legacyVersion.body()), "REJECTED", 0);
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(1);

            HttpResponse<String> denied = send(port, tenant, token, "POST", "/dev/v1/audio/restorations",
                    JSON.writeValueAsString(request));
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            JsonNode deniedResult = JSON.readTree(denied.body());
            assertPxdOutcome(deniedResult, "REJECTED", 0);
            assertThat(deniedResult.path("provenance").path("sourceRefs").isEmpty()).isTrue();
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(1);

            Map<String, Object> invalidRange = rmsRequest("rms-invalid-range-" + run, sourceId, sourceVersion,
                    sourceBytes.length, 0);
            HttpResponse<String> invalid = send(port, tenant, token, "POST", "/dev/v1/audio/restorations",
                    JSON.writeValueAsString(invalidRange));
            assertThat(invalid.statusCode()).as(invalid.body()).isEqualTo(422);
            JsonNode invalidResult = JSON.readTree(invalid.body());
            assertPxdOutcome(invalidResult, "REJECTED", 0);
            assertThat(invalidResult.path("provenance").path("sourceRefs").isEmpty()).isTrue();
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(1);

            JsonNode attested = post(port, tenant, token, "/dev/v1/rights/attestations", Map.of("artifactId", sourceId,
                    "artifactVersionId", sourceVersion, "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: deterministic source-free PCM generated by this test; no real person or rights"), 201);
            policyPayload(request).put("rightsEvidenceRefs", List.of(attested.path("attestationId").asString()));
            JsonNode succeeded = post(port, tenant, token, "/dev/v1/audio/restorations", request, 201);
            assertPxdOutcome(succeeded, "SUCCEEDED", 1);
            assertThat(succeeded.path("implementationState").asString()).isEqualTo("UNKNOWN");
            assertThat(succeeded.path("qualificationState").asString()).isEqualTo("NOT_EVALUATED");
            assertThat(succeeded.path("runtimeAvailability").asString()).isEqualTo("UNKNOWN");
            assertThat(succeeded.path("provenance").path("operationRef").asString())
                    .isEqualTo("media.operation.capability.media-enhance-audio-noise-suppression");
            assertThat(succeeded.path("provenance").path("inputDigest").asString()).isEqualTo("sha256:" + sha256(sourceBytes));
            String outputId = succeeded.path("outputs").get(0).path("payload").path("artifactId").asString();
            String outputVersion = succeeded.path("outputs").get(0).path("payload").path("versionId").asString();
            String outputSha = succeeded.path("provenance").path("outputDigest").asString().substring("sha256:".length());
            StoredArtifact sourceRow = storedArtifact(POSTGRES, tenant, owner, sourceId);
            StoredArtifact outputRow = storedArtifact(POSTGRES, tenant, owner, outputId);
            String sourceWorkspace = storedWorkspaceId(POSTGRES, tenant, owner, sourceId, sourceVersion);
            String outputWorkspace = storedWorkspaceId(POSTGRES, tenant, owner, outputId, outputVersion);
            assertThat(sourceWorkspace).isNotBlank();
            assertThat(outputWorkspace).isEqualTo(sourceWorkspace);
            assertThat(outputId).isNotEqualTo(sourceId);
            assertThat(sourceRow.versionId()).isEqualTo(sourceVersion);
            assertThat(outputVersion).isEqualTo(outputRow.versionId()).doesNotStartWith("sha256:");
            assertThat(succeeded.path("outputs").get(0).path("payload").path("sourceRef").asString())
                    .isEqualTo("artifact:" + sourceId + ":" + sourceVersion);
            assertThat(succeeded.path("provenance").path("sourceRefs").toString())
                    .isEqualTo(JSON.writeValueAsString(List.of(sourceId + ":" + sourceVersion)));
            assertThat(succeeded.path("provenance").path("profileRef").asString()).isEqualTo("RMS_BLOCK_GATE_V1");

            byte[] outputBytes = s3Bytes(LOCALSTACK, bucket, outputRow);
            assertThat(sourceRow.sha256()).isEqualTo(sha256(sourceBytes));
            assertThat(s3Bytes(LOCALSTACK, bucket, sourceRow)).isEqualTo(sourceBytes);
            assertThat(outputRow.sha256()).isEqualTo(outputSha);
            assertThat(outputBytes).isNotEqualTo(sourceBytes);
            JsonNode reopenedOutput = get(port, tenant, token, "/dev/v1/audio/outputs/" + outputId, 200);
            JsonNode lineage = reopenedOutput.path("lineage");
            assertThat(lineage.path("source").path("artifactId").asString()).isEqualTo(sourceId);
            assertThat(lineage.path("source").path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            assertThat(lineage.path("source").path("sha256").asString()).isEqualTo(sha256(sourceBytes));
            assertThat(lineage.path("profile").path("profileRef").asString()).isEqualTo("RMS_BLOCK_GATE_V1");
            assertThat(lineage.path("engine").path("binarySha256").asString()).isEqualTo(sha256(Files.readAllBytes(gateBinary)));
            assertThat(lineage.path("input2AuthorityState").asString()).contains("NOT_EVALUATED");
            assertThat(lineage.path("noiseOnlyFrameRange").path("startFrame").asLong()).isZero();
            assertThat(lineage.path("noiseOnlyFrameRange").path("endFrame").asLong()).isEqualTo(1_024);
            assertThat(lineage.path("measurements").path("metrics").path("changedSamples").asLong()).isGreaterThan(0);
            assertThat(lineage.path("measurements").path("metrics").path("sourceSnrDbVsReference").isNull()).isTrue();
            assertThat(lineage.path("measurements").path("metrics").path("snrDbVsReference").isNull()).isTrue();
            assertThat(lineage.path("rightsDecision").asString()).startsWith("rights-attestation:");

            JsonNode replay = post(port, tenant, token, "/dev/v1/audio/restorations", request, 200);
            assertThat(replay.path("outputs").get(0).path("payload").path("artifactId").asString()).isEqualTo(outputId);
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(2);
            Map<String, Object> changedRange = rmsRequest(requestId, sourceId, sourceVersion, sourceBytes.length, 1_025);
            policyPayload(changedRange).put("rightsEvidenceRefs", List.of(attested.path("attestationId").asString()));
            HttpResponse<String> conflict = send(port, tenant, token, "POST", "/dev/v1/audio/restorations",
                    JSON.writeValueAsString(changedRange));
            assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(409);
            JsonNode conflictResult = JSON.readTree(conflict.body());
            assertPxdOutcome(conflictResult, "REJECTED", 0);
            assertThat(conflictResult.path("provenance").path("sourceRefs").isEmpty()).isTrue();

            JsonNode comparison = post(port, tenant, token, "/dev/v1/audio/comparisons", Map.of("requestId", "rms-compare-" + run,
                    "source", Map.of("artifactId", sourceId, "artifactVersionId", sourceVersion),
                    "restored", Map.of("artifactId", outputId, "artifactVersionId", outputVersion)), 201);
            assertThat(comparison.path("report").path("metrics").path("delta").path("snrDb").isNull()).isTrue();
            String comparisonId = comparison.path("outputId").asString();

            // The repository-authored pair gives the gate a declared noise-only prefix and a shape-matched clean
            // reference. Its provenance stays LOCAL_TEST/DEV_ONLY; the measurements below verify reporting only.
            assumeTrue(ffmpeg() != null, "FFmpeg is required for the independent PCM decode");
            Path repoRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
            while (!Files.isRegularFile(repoRoot.resolve("examples/media-reference-pack/audio-restoration-v1/manifest.json"))) {
                repoRoot = repoRoot.getParent();
                if (repoRoot == null) throw new AssertionError("Could not locate the authored audio reference pack");
            }
            Path packRoot = repoRoot.resolve("examples/media-reference-pack/audio-restoration-v1");
            JsonNode packManifest = JSON.readTree(Files.readString(packRoot.resolve("manifest.json")));
            JsonNode pairedFixture = packManifest.path("pairedRmsBlockGateFixture");
            assertThat(pairedFixture.path("scope").asString())
                    .isEqualTo("LOCAL_TEST_AND_DEV_ONLY_INPUTS; not production rights or quality qualification");
            String packSourcePath = pairedFixture.path("sourcePath").asString();
            String packReferencePath = pairedFixture.path("cleanReferencePath").asString();
            JsonNode sourceManifestEntry = null;
            JsonNode referenceManifestEntry = null;
            for (JsonNode entry : packManifest.path("files")) {
                if (packSourcePath.equals(entry.path("path").asString())) sourceManifestEntry = entry;
                if (packReferencePath.equals(entry.path("path").asString())) referenceManifestEntry = entry;
            }
            assertThat(sourceManifestEntry).isNotNull();
            assertThat(referenceManifestEntry).isNotNull();
            byte[] packSourceBytes = Files.readAllBytes(packRoot.resolve(packSourcePath));
            byte[] packReferenceBytes = Files.readAllBytes(packRoot.resolve(packReferencePath));
            assertThat(packSourceBytes.length).isEqualTo(sourceManifestEntry.path("bytes").asInt());
            assertThat(sha256(packSourceBytes)).isEqualTo(sourceManifestEntry.path("sha256").asString());
            assertThat(packReferenceBytes.length).isEqualTo(referenceManifestEntry.path("bytes").asInt());
            assertThat(sha256(packReferenceBytes)).isEqualTo(referenceManifestEntry.path("sha256").asString());
            int noiseStartFrame = Math.toIntExact(pairedFixture.path("noiseOnlyFrameRange").path("startFrame").asLong());
            int noiseEndFrame = Math.toIntExact(pairedFixture.path("noiseOnlyFrameRange").path("endFrame").asLong());
            assertThat(noiseEndFrame).isGreaterThan(noiseStartFrame);
            assertThat(pairedFixture.path("format").path("sampleRateHz").asInt()).isEqualTo(48_000);

            String packSourceId = upload(port, tenant, owner, token, "rms-pack-source-" + run,
                    "rms-gate-source.wav", "audio/wav", packSourceBytes);
            String packReferenceId = upload(port, tenant, owner, token, "rms-pack-reference-" + run,
                    "rms-gate-reference.wav", "audio/wav", packReferenceBytes);
            StoredArtifact packSourceRow = storedArtifact(POSTGRES, tenant, owner, packSourceId);
            StoredArtifact packReferenceRow = storedArtifact(POSTGRES, tenant, owner, packReferenceId);
            String packRequestId = "rms-pack-gate-" + run;
            Map<String, Object> packRequest = rmsRequest(packRequestId, packSourceId, packSourceRow.versionId(),
                    packSourceBytes.length, noiseStartFrame, noiseEndFrame);
            JsonNode packSourceRights = post(port, tenant, token, "/dev/v1/rights/attestations", Map.of(
                    "artifactId", packSourceId, "artifactVersionId", packSourceRow.versionId(),
                    "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: exact repository-authored deterministic nonhuman RMS gate fixture; no recording, model, or third-party audio"), 201);
            JsonNode packReferenceRights = post(port, tenant, token, "/dev/v1/rights/attestations", Map.of(
                    "artifactId", packReferenceId, "artifactVersionId", packReferenceRow.versionId(),
                    "statementKind", "MEDIA_RIGHTS", "scopes", List.of("PROCESSING"),
                    "basis", "TEST: exact shape-matched repository-authored mathematical reference; no recording, model, or third-party audio"), 201);
            assertThat(packReferenceRights.path("attestationId").asString()).isNotBlank();
            policyPayload(packRequest).put("rightsEvidenceRefs", List.of(packSourceRights.path("attestationId").asString()));
            JsonNode packResult = post(port, tenant, token, "/dev/v1/audio/restorations", packRequest, 201);
            assertPxdOutcome(packResult, "SUCCEEDED", 1);
            String packOutputId = packResult.path("outputs").get(0).path("payload").path("artifactId").asString();
            String packOutputVersion = packResult.path("outputs").get(0).path("payload").path("versionId").asString();
            String packOutputSha = packResult.path("provenance").path("outputDigest").asString().substring("sha256:".length());
            assertThat(packResult.path("provenance").path("inputDigest").asString())
                    .isEqualTo("sha256:" + sha256(packSourceBytes));
            assertThat(packResult.path("provenance").path("profileRef").asString()).isEqualTo("RMS_BLOCK_GATE_V1");
            JsonNode packLineage = packResult.path("outputs").get(0).path("payload");
            assertThat(packLineage.path("sourceRef").asString())
                    .isEqualTo("artifact:" + packSourceId + ":" + packSourceRow.versionId());
            StoredArtifact packOutputRow = storedArtifact(POSTGRES, tenant, owner, packOutputId);
            byte[] packOutputBytes = s3Bytes(LOCALSTACK, bucket, packOutputRow);
            assertThat(packOutputRow.versionId()).isEqualTo(packOutputVersion);
            assertThat(packOutputRow.sha256()).isEqualTo(packOutputSha);
            assertThat(s3Bytes(LOCALSTACK, bucket, packSourceRow)).isEqualTo(packSourceBytes);
            assertThat(s3Bytes(LOCALSTACK, bucket, packReferenceRow)).isEqualTo(packReferenceBytes);
            JsonNode packNoiseRange = JSON.readTree(JSON.writeValueAsString(packRequest))
                    .path("parameters").path("noiseOnlyFrameRange");
            assertThat(packNoiseRange.path("startFrame").asInt()).isEqualTo(noiseStartFrame);
            assertThat(packNoiseRange.path("endFrame").asInt()).isEqualTo(noiseEndFrame);

            MediaDevAudioSupport.Wav decodedPackSource = decodeWithFfmpeg(packSourceBytes);
            MediaDevAudioSupport.Wav decodedPackReference = decodeWithFfmpeg(packReferenceBytes);
            MediaDevAudioSupport.Wav decodedPackOutput = decodeWithFfmpeg(packOutputBytes);
            assertThat(decodedPackSource.sampleRate()).isEqualTo(48_000);
            assertThat(decodedPackReference.sampleRate()).isEqualTo(decodedPackSource.sampleRate());
            assertThat(decodedPackOutput.sampleRate()).isEqualTo(decodedPackSource.sampleRate());
            assertThat(decodedPackOutput.samples().length).isEqualTo(decodedPackSource.samples().length);
            assertThat(decodedPackReference.samples().length).isEqualTo(decodedPackSource.samples().length);

            Map<String, Object> packCompareRequest = Map.of("requestId", "rms-pack-compare-" + run,
                    "source", Map.of("artifactId", packSourceId, "artifactVersionId", packSourceRow.versionId()),
                    "restored", Map.of("artifactId", packOutputId, "artifactVersionId", packOutputVersion),
                    "reference", Map.of("artifactId", packReferenceId,
                            "artifactVersionId", packReferenceRow.versionId()));
            JsonNode packComparison = post(port, tenant, token, "/dev/v1/audio/comparisons", packCompareRequest, 201);
            String packComparisonId = packComparison.path("outputId").asString();
            JsonNode packMetrics = packComparison.path("report").path("metrics");
            double independentPackSourceSnr = snrDb(decodedPackSource.samples(), decodedPackReference.samples());
            double independentPackOutputSnr = snrDb(decodedPackOutput.samples(), decodedPackReference.samples());
            assertThat(packMetrics.path("source").path("snrDb").asDouble())
                    .isCloseTo(independentPackSourceSnr, org.assertj.core.data.Offset.offset(0.01));
            assertThat(packMetrics.path("restored").path("snrDb").asDouble())
                    .isCloseTo(independentPackOutputSnr, org.assertj.core.data.Offset.offset(0.01));
            assertThat(packMetrics.path("reference").path("clippedSamples").asInt()).isZero();
            assertThat(packMetrics.path("delta").path("snrDb").asDouble())
                    .isCloseTo(independentPackOutputSnr - independentPackSourceSnr,
                            org.assertj.core.data.Offset.offset(0.01));

            stopLauncher(launcher);
            launcher = startLauncher(classpath, environment, log);
            awaitReady(launcher, port);
            token = issueDevToken(tenant, owner);
            JsonNode reopened = get(port, tenant, token, "/dev/v1/audio/outputs/" + outputId, 200);
            assertThat(reopened.path("artifact").path("sha256").asString()).isEqualTo(outputSha);
            assertThat(reopened.path("lineage")).isEqualTo(lineage);
            assertThat(get(port, tenant, token, "/dev/v1/audio/outputs/" + comparisonId, 200)
                    .path("report").path("metrics")).isEqualTo(comparison.path("report").path("metrics"));
            JsonNode replayAfterRestart = post(port, tenant, token, "/dev/v1/audio/restorations", request, 200);
            assertThat(replayAfterRestart.path("outputs").get(0).path("payload").path("artifactId").asString())
                    .isEqualTo(outputId);
            assertThat(replayAfterRestart.path("outputs").get(0).path("payload").path("versionId").asString())
                    .isEqualTo(outputVersion);
            JsonNode reopenedPackOutput = get(port, tenant, token, "/dev/v1/audio/outputs/" + packOutputId, 200);
            assertThat(reopenedPackOutput.path("artifact").path("sha256").asString()).isEqualTo(packOutputSha);
            JsonNode reopenedPackComparison = get(port, tenant, token, "/dev/v1/audio/outputs/" + packComparisonId, 200);
            assertThat(reopenedPackComparison.path("report").path("metrics")).isEqualTo(packMetrics);
            JsonNode packReplayAfterRestart = post(port, tenant, token, "/dev/v1/audio/restorations", packRequest, 200);
            assertThat(packReplayAfterRestart.path("outputs").get(0).path("payload").path("artifactId").asString())
                    .isEqualTo(packOutputId);
            assertThat(packReplayAfterRestart.path("outputs").get(0).path("payload").path("versionId").asString())
                    .isEqualTo(packOutputVersion);
            JsonNode packComparisonReplay = post(port, tenant, token, "/dev/v1/audio/comparisons", packCompareRequest, 200);
            assertThat(packComparisonReplay.path("outputId").asString()).isEqualTo(packComparisonId);
            byte[] unscopedSourceBytes = Arrays.copyOf(sourceBytes, sourceBytes.length + 1);
            unscopedSourceBytes[unscopedSourceBytes.length - 1] = 1;
            var unscopedSource = MediaDevUnscopedArtifactFixture.create(classpath, environment, services,
                    tenant, owner, "rms-unscoped-source.wav", "audio/wav", unscopedSourceBytes);
            assertThat(storedWorkspaceId(POSTGRES, tenant, owner,
                    unscopedSource.artifactId(), unscopedSource.artifactVersionId())).isNull();
            int beforeUnscoped = countArtifacts(POSTGRES, tenant, owner, "audio/wav");
            Map<String, Object> unscopedRequest = rmsRequest("rms-unscoped-" + run,
                    unscopedSource.artifactId(), unscopedSource.artifactVersionId(), unscopedSourceBytes.length, 1_024);
            HttpResponse<String> unscoped = send(port, tenant, token, "POST", "/dev/v1/audio/restorations",
                    JSON.writeValueAsString(unscopedRequest));
            assertThat(unscoped.statusCode()).as(unscoped.body()).isEqualTo(503);
            assertThat(code(unscoped)).isEqualTo("WORKSPACE_AUTHORITY_UNAVAILABLE");
            assertThat(countArtifacts(POSTGRES, tenant, owner, "audio/wav")).isEqualTo(beforeUnscoped);
            passed = true;
        } finally {
            if (launcher != null && launcher.isAlive()) stopLauncher(launcher);
            dropSchema(POSTGRES, schema);
            deleteBucket(LOCALSTACK, bucket);
            deleteTree(services);
            if (passed) Files.deleteIfExists(log);
            else System.err.println("PXD-250 RMS gate integration failure log retained at " + log);
        }
    }

    private static Map<String, Object> rmsRequest(String requestId, String sourceId, String sourceVersion,
                                                   int sourceBytes, int endFrame) {
        return rmsRequest(requestId, sourceId, sourceVersion, sourceBytes, 0, endFrame);
    }

    private static Map<String, Object> rmsRequest(String requestId, String sourceId, String sourceVersion,
                                                   int sourceBytes, int startFrame, int endFrame) {
        return new HashMap<>(Map.of("requestId", requestId,
                "input1", Map.of("artifactType", "audio-artifact", "payload", Map.of("artifactId", sourceId,
                        "versionId", sourceVersion, "sourceRef", "artifact:" + sourceId + ":" + sourceVersion,
                        "declaredMediaType", "audio/wav", "declaredByteLength", sourceBytes)),
                "input2", Map.of("artifactType", "preservation-and-enhancement-policy", "payload", new HashMap<String, Object>(
                        Map.of("purposeRef", "TEST: local audio noise suppression"))),
                "parameters", Map.of("noiseOnlyFrameRange", Map.of("startFrame", startFrame, "endFrame", endFrame),
                        "profileRef", "RMS_BLOCK_GATE_V1")));
    }

    private static void assertPxdOutcome(JsonNode result, String expectedOutcome, int expectedOutputs) {
        assertThat(result.size()).as("exact PXD-1 result keys").isEqualTo(7);
        assertThat(result.has("outcome")).isTrue();
        assertThat(result.has("observedAt")).isTrue();
        assertThat(result.has("outputs")).isTrue();
        assertThat(result.has("provenance")).isTrue();
        assertThat(result.has("implementationState")).isTrue();
        assertThat(result.has("qualificationState")).isTrue();
        assertThat(result.has("runtimeAvailability")).isTrue();
        assertThat(result.path("outcome").asString()).isEqualTo(expectedOutcome);
        assertThat(result.path("outputs").size()).isEqualTo(expectedOutputs);
        assertThat(result.path("provenance").path("operationRef").asString())
                .isEqualTo("media.operation.capability.media-enhance-audio-noise-suppression");
        assertThat(result.path("provenance").path("observedAt").asString()).isEqualTo(result.path("observedAt").asString());
        assertThat(result.path("provenance").path("sourceRefs").isArray()).isTrue();
        assertThat(result.path("implementationState").asString()).isEqualTo("UNKNOWN");
        assertThat(result.path("qualificationState").asString()).isEqualTo("NOT_EVALUATED");
        assertThat(result.path("runtimeAvailability").asString()).isEqualTo("UNKNOWN");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> policyPayload(Map<String, Object> request) {
        return (Map<String, Object>) ((Map<String, Object>) request.get("input2")).get("payload");
    }

    private static String assertStatus(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return response.body();
    }

    private static long awaitPid(Path pidFile) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(pidFile)) {
                String text = Files.readString(pidFile).trim();
                if (!text.isEmpty()) return Long.parseLong(text);
            }
            Thread.sleep(25);
        }
        throw new AssertionError("the engine wrapper never recorded a pid");
    }
}
