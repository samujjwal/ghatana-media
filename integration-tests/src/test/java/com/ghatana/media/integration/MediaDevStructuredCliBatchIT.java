package com.ghatana.media.integration;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static com.ghatana.media.integration.MediaLauncherProcessFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-24 {@code media.dev.outcome-structured-command-batch}: the packed and offline-installed DEV_ONLY CLI bin
 * ({@code node_modules/.bin/ghatanamedia-api-dev}, run in an isolated consumer, without workspace sources)
 * executes source-free JSON batches of independent job submissions against a real launcher process
 * (PostgreSQL + S3) with an isolated OIDC identity and test-owned current Shared workspace membership. Covers exact
 * plan confirmation, schema rejection before dispatch, token-scope denial, genuine terminal job readback, UNKNOWN
 * reporting for unanswered requests, and same-file replay after launcher restart without duplicate jobs. Test-owned
 * auth and a loopback TCP-level HTTP forwarder provide
 * isolated membership and response faults; neither answers for the launcher or represents external owner admission.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevStructuredCliBatchIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> FULL = List.of("media:job:create", "media:job:read", "media:job:cancel",
            "media:artifact:create", "media:artifact:write", "media:artifact:read", "media:project:dev:read");
    private static final ThreadLocal<Map<String, String>> CLI_OIDC_PREFLIGHT = new ThreadLocal<>();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void builtCliBatchHasTrueFinalityTypedFailuresAndConvergesAcrossLauncherKill() throws Exception {
        String ffmpeg = MediaDevVoiceJourneySupport.ffmpeg();
        String ffprobe = MediaDevVoiceJourneySupport.ffprobe();
        Assumptions.assumeTrue(ffmpeg != null && ffprobe != null,
                "MEDIA_DEV_RENDER_FFMPEG and MEDIA_DEV_RENDER_FFPROBE must name the DEV_ONLY host tools");
        assertThat(Path.of(ffmpeg)).as("MEDIA_DEV_RENDER_FFMPEG absolute executable").isAbsolute();
        assertThat(Files.isExecutable(Path.of(ffmpeg))).isTrue();
        assertThat(Path.of(ffprobe)).as("MEDIA_DEV_RENDER_FFPROBE absolute executable").isAbsolute();
        assertThat(Files.isExecutable(Path.of(ffprobe))).isTrue();

        String run = UUID.randomUUID().toString().replace("-", "");
        String tenant = "tenant-dev-cli-batch-" + run;
        String subject = "media-dev-cli-owner-" + run;
        String bucket = "media-dev-cli-batch-" + run;
        String projectTimelineSchema = "media_dev_cli_batch_" + run;
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        Path work = Files.createTempDirectory("media-dev-cli-batch-");
        Path services = work.resolve("services");
        Path log = work.resolve("launcher.log");
        Path spool = Files.createDirectories(work.resolve("ffmpeg-job-spool"));
        Path source = work.resolve("source.wav");
        byte[] content = sineWav(24);
        Files.write(source, content);
        Process[] launcher = new Process[1];
        Forwarder forwarder = null;
        try {
            try (MediaDevIssuerHeadlessAuthFixture auth = new MediaDevIssuerHeadlessAuthFixture(
                    POSTGRES, services.resolve("shared-auth"), run, tenant, subject)) {
                String principal = auth.principal();
                try {
                    MediaDevLiveFixtures.installPackedCli(repoRoot(), work);
                    try (S3Client s3 = s3()) { s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build()); }
                    installDescriptors(services);
                    String childClasspath = System.getProperty("media.child.classpath", "");
                    assertThat(childClasspath).as("Gradle-resolved child runtime classpath").isNotBlank();
                    String classpath = services + java.io.File.pathSeparator + childClasspath;
                    Map<String, String> environment = environment(
                            bucket, port, tenant, principal, ffmpeg, ffprobe, spool, projectTimelineSchema);
                    auth.configure(environment);
                    // The installed CLI's local identity preflight needs the configured OIDC claims. It does not
                    // verify signatures or grant authority; the launcher remains the authentication boundary.
                    CLI_OIDC_PREFLIGHT.set(Map.of("MEDIA_OIDC_ISSUER", auth.issuer(),
                            "MEDIA_OIDC_AUDIENCE", "ghatana-media", "MEDIA_OIDC_TENANT_CLAIM", "tenant_id",
                            "MEDIA_OIDC_CLOCK_SKEW_SECONDS", "0"));
                    launcher[0] = startLauncher(classpath, environment, log);
                    awaitReady(launcher[0], port, log);
                    String ownerToken = auth.token(FULL);
                    auth.assertExactSubmitScope(ownerToken);
                    auth.selectWorkspaceContext(port, ownerToken);
                    forwarder = new Forwarder(port);
                    int cliPort = forwarder.port();

                    // Seed one real, durable artifact through the installed DEV_ONLY binary. Batch items are
                    // deliberately limited to the source-bound job-submit operation; upload is a separate call.
                    Cli uploaded = cliCommand(work, cliPort, tenant, principal, ownerToken,
                            "artifact", "upload", "--file", source.toString(), "--content-type", "audio/wav",
                            "--classification", "INTERNAL", "--retention", "P30D", "--idempotency-key", "up-" + run);
                    assertThat(uploaded.exit).as(uploaded.toString()).isZero();
                    String artifactId = uploaded.stdoutJson().path("artifact").path("artifactId").asString();
                    assertThat(artifactId).as(uploaded.toString()).isNotBlank();
                    assertThat(count("SELECT COUNT(*) FROM media_artifacts WHERE tenant_id=?", tenant)).isEqualTo(1);
                    Map<Integer, String> sourceArtifacts = new HashMap<>();
                    sourceArtifacts.put(24, artifactId);
                    for (int seed = 25; seed <= 31; seed++) {
                        sourceArtifacts.put(seed, uploadSineSource(
                                work, cliPort, tenant, principal, ownerToken, run, seed));
                    }

                    // ---- 1. Closed-schema error and wrong exact-plan confirmation send no job request. ----
                    long requestsBeforePreflight = forwarder.requests().size();
                    Path invalid = batchFile(work, "invalid", List.of(Map.of("id", "bad", "command", "job submit",
                            "options", Map.of("artifact", artifactId, "request-id", "invalid-" + run,
                                    "job-type", "TRANSCODE", "await-finality-ms", 10_000, "provider-hint", "local-diagnostic"))));
                    Cli schemaError = cli(work, cliPort, tenant, principal, ownerToken, invalid, 20_000);
                    assertThat(schemaError.exit).as(schemaError.toString()).isEqualTo(2);
                    assertThat(schemaError.stdout).isEmpty();
                    assertThat(schemaError.stderrJson().path("code").asString()).isEqualTo("BATCH_SCHEMA_INVALID");
                    assertThat(forwarder.requests()).as("a rejected batch sends no item request")
                            .hasSize((int) requestsBeforePreflight);
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=?", tenant)).isZero();

                    Path hashProbe = batchFile(work, "hash-probe", List.of(submit("h1", artifactId, "hash-" + run, 5_000)));
                    Cli badConfirmation = cliWithConfirmation(work, cliPort, tenant, principal, ownerToken, hashProbe,
                            "sha256:" + "0".repeat(64), 20_000);
                    assertThat(badConfirmation.exit).as(badConfirmation.toString()).isEqualTo(2);
                    assertThat(badConfirmation.stdout).isEmpty();
                    assertThat(badConfirmation.stderrJson().path("code").asString()).isEqualTo("BATCH_PLAN_CONFIRMATION_INVALID");
                    assertThat(forwarder.requests()).as("a mismatched plan hash sends no item request")
                            .hasSize((int) requestsBeforePreflight);
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=?", tenant)).isZero();

                    // ---- 2. A matched OIDC identity reaches the launcher; only host authority decides job-submit permission. ----
                    Path deniedPlan = batchFile(work, "denied", List.of(submit("d1", artifactId, "denied-" + run, 10_000)));
                    long requestsBeforeDenied = forwarder.requests().size();
                    int responsesBeforeDenied = forwarder.responses.size();
                    Cli denied = cli(work, cliPort, tenant, principal, auth.token(List.of("media:job:read")),
                            deniedPlan, 20_000);
                    assertThat(denied.exit).as(denied.toString()).isEqualTo(1);
                    JsonNode deniedItem = denied.stdoutJson().path("items").get(0);
                    assertThat(deniedItem.path("status").asString()).as(denied.toString()).isEqualTo("ERROR");
                    assertThat(deniedItem.path("finality").isNull()).isTrue();
                    assertThat(deniedItem.path("error").path("code").asString()).isEqualTo("FORBIDDEN");
                    assertThat(forwarder.requests().subList((int) requestsBeforeDenied, forwarder.requests().size()))
                            .containsExactly("POST /api/v1/jobs");
                    assertThat(forwarder.responses.subList(responsesBeforeDenied, forwarder.responses.size()))
                            .containsExactly("POST /api/v1/jobs 403");
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=?", tenant)).isZero();

                    // ---- 3. A successful item requires a terminal COMPLETED owner readback. ----
                    Path completedPlan = batchFile(work, "completed", List.of(
                            submit("c1", sourceArtifacts.get(24), "job-complete-a-" + run, 20_000),
                            submit("c2", sourceArtifacts.get(25), "job-complete-b-" + run, 20_000)));
                    Cli completed = cli(work, cliPort, tenant, principal, ownerToken, completedPlan, 20_000);
                    assertThat(completed.exit).as(completed.toString()).isZero();
                    JsonNode completedOut = completed.stdoutJson();
                    String outputReadToken = auth.token(
                            List.of("media:artifact:read", "media:project:dev:read", "media:job:read"));
                    assertThat(completedOut.path("items").size()).isEqualTo(2);
                    assertThat(statuses(completedOut.path("items"))).containsExactly("SUCCESS", "SUCCESS");
                    for (int index = 0; index < 2; index++) {
                        int sourceSeed = 24 + index;
                        String requestId = "job-complete-" + (index == 0 ? "a-" : "b-") + run;
                        assertTerminalOutputReadback(work, cliPort, tenant, principal, outputReadToken, bucket,
                                completedOut.path("items").get(index), requestId, sourceArtifacts.get(sourceSeed), sourceSeed);
                    }
                    assertThat(completedOut.path("summary").path("success").asBoolean()).isTrue();
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=?", tenant)).isEqualTo(2);

                    // ---- 4. Lost submit response is UNKNOWN; replaying the unchanged file reconciles the same request. ----
                    String stalledRequest = "job-stalled-" + run;
                    Path stalled = batchFile(work, "stalled", List.of(
                            submit("s1", sourceArtifacts.get(26), stalledRequest, 10_000)));
                    forwarder.stallResponseAfterForward(request -> request.startsWith("POST /api/v1/jobs"), Duration.ofSeconds(8));
                    Cli timedOut = cli(work, cliPort, tenant, principal, ownerToken, stalled, 1_500);
                    forwarder.clearFault();
                    assertThat(timedOut.exit).as(timedOut.toString()).isNotZero();
                    JsonNode timedOutItem = timedOut.stdoutJson().path("items").get(0);
                    assertThat(timedOutItem.path("status").asString()).isEqualTo("OUTCOME_UNKNOWN");
                    assertThat(timedOutItem.path("finality").asString()).isEqualTo("UNKNOWN");
                    assertThat(timedOutItem.path("error").path("requestId").asString()).isEqualTo(stalledRequest);
                    assertThat(timedOutItem.path("resume").path("requestId").asString()).isEqualTo(stalledRequest);
                    assertThat(awaitCount("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + stalledRequest + "'", tenant, 1)).isEqualTo(1);
                    Cli resumed = cli(work, cliPort, tenant, principal, ownerToken, stalled, 20_000);
                    assertThat(resumed.exit).as(resumed.toString()).isZero();
                    assertThat(resumed.stdoutJson().path("items").get(0).path("finality").asString()).isEqualTo("COMPLETED");
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + stalledRequest + "'", tenant)).isEqualTo(1);

                    // ---- 4b. Ctrl-C stops local observation only; the exact request remains reconcilable. ----
                    String interruptedRequest = "job-interrupted-" + run;
                    String notRunRequest = "job-after-interrupt-" + run;
                    Path interrupted = batchFile(work, "interrupted", List.of(
                            submit("i1", sourceArtifacts.get(27), interruptedRequest, 20_000),
                            submit("i2", sourceArtifacts.get(28), notRunRequest, 20_000)));
                    long submitsBeforeInterrupt = forwarder.requestsMatching("POST /api/v1/jobs");
                    forwarder.stallResponseAfterForward(request -> request.startsWith("POST /api/v1/jobs"), Duration.ofSeconds(8));
                    RunningCli interruptedCli = startBatchCli(work, cliPort, tenant, principal, ownerToken, interrupted,
                            "sha256:" + sha256(Files.readAllBytes(interrupted)), 20_000);
                    awaitRequestCount(forwarder, "POST /api/v1/jobs", submitsBeforeInterrupt + 1);
                    assertThat(awaitCount("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + interruptedRequest + "'", tenant, 1)).isEqualTo(1);
                    signal(interruptedCli.process(), "SIGINT");
                    Cli interruptedResult = finishCli(interruptedCli, 20);
                    forwarder.clearFault();
                    assertThat(interruptedResult.exit).as(interruptedResult.toString()).isEqualTo(130);
                    JsonNode interruptedItems = interruptedResult.stdoutJson().path("items");
                    assertThat(statuses(interruptedItems)).containsExactly("OUTCOME_UNKNOWN", "NOT_RUN");
                    assertThat(interruptedItems.get(0).path("finality").asString()).isEqualTo("UNKNOWN");
                    assertThat(interruptedItems.get(0).path("resume").path("requestId").asString()).isEqualTo(interruptedRequest);
                    assertThat(forwarder.requestsMatching("POST /api/v1/jobs")).isEqualTo(submitsBeforeInterrupt + 1);
                    assertThat(forwarder.requests()).noneMatch(request -> request.toLowerCase(java.util.Locale.ROOT).contains("cancel"));
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + notRunRequest + "'", tenant)).isZero();
                    Cli reconciled = cli(work, cliPort, tenant, principal, ownerToken, interrupted, 20_000);
                    assertThat(reconciled.exit).as(reconciled.toString()).isZero();
                    assertThat(statuses(reconciled.stdoutJson().path("items"))).containsExactly("SUCCESS", "SUCCESS");
                    assertThat(reconciled.stdoutJson().path("items").get(0).path("finality").asString()).isEqualTo("COMPLETED");
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + interruptedRequest + "'", tenant)).isEqualTo(1);
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + notRunRequest + "'", tenant)).isEqualTo(1);

                    // ---- 5. Kill the real launcher before the second submit; same-file replay after restart converges. ----
                    String firstRequest = "job-kill-a-" + run;
                    String secondRequest = "job-kill-b-" + run;
                    Path killed = batchFile(work, "killed", List.of(
                            submit("k1", sourceArtifacts.get(29), firstRequest, 10_000),
                            submit("k2", sourceArtifacts.get(30), secondRequest, 10_000),
                            submit("k3", sourceArtifacts.get(31), "job-kill-c-" + run, 10_000)));
                    final Forwarder live = forwarder;
                    long submitsBefore = forwarder.requestsMatching("POST /api/v1/jobs");
                    forwarder.killBeforeForward(request -> request.startsWith("POST /api/v1/jobs")
                            && live.requestsMatching("POST /api/v1/jobs") >= submitsBefore + 2, () -> {
                                launcher[0].destroyForcibly();
                                launcher[0].waitFor(15, TimeUnit.SECONDS);
                            });
                    Cli cut = cli(work, cliPort, tenant, principal, ownerToken, killed, 4_000);
                    forwarder.clearFault();
                    assertThat(launcher[0].isAlive()).isFalse();
                    assertThat(cut.exit).as(cut.toString()).isNotZero();
                    JsonNode cutItems = cut.stdoutJson().path("items");
                    assertThat(statuses(cutItems)).containsExactly("SUCCESS", "OUTCOME_UNKNOWN", "NOT_RUN");
                    assertThat(cutItems.get(0).path("finality").asString()).isEqualTo("COMPLETED");
                    assertThat(cutItems.get(1).path("finality").asString()).isEqualTo("UNKNOWN");
                    assertThat(cutItems.get(2).path("exitCode").isNull()).isTrue();
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='job-kill-c-"
                            + run + "'", tenant)).isZero();
                    assertThat(cutItems.get(1).path("resume").path("requestId").asString()).isEqualTo(secondRequest);
                    assertThat(cut.stdoutJson().path("summary").path("success").asBoolean()).isFalse();
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + firstRequest + "'", tenant)).isEqualTo(1);

                    launcher[0] = startLauncher(classpath, environment, log);
                    awaitReady(launcher[0], port, log);
                    Cli rerun = cli(work, cliPort, tenant, principal, ownerToken, killed, 20_000);
                    assertThat(rerun.exit).as(rerun.toString()).isZero();
                    assertThat(statuses(rerun.stdoutJson().path("items"))).containsOnly("SUCCESS");
                    JsonNode firstBeforeRestart = cutItems.get(0).path("result").path("job");
                    JsonNode firstAfterRestart = rerun.stdoutJson().path("items").get(0).path("result").path("job");
                    assertThat(firstAfterRestart).isEqualTo(firstBeforeRestart);
                    assertTerminalOutputReadback(work, cliPort, tenant, principal, outputReadToken, bucket,
                            rerun.stdoutJson().path("items").get(0), firstRequest, sourceArtifacts.get(29), 29);
                    var resumedFirst = MediaArtifactVersionReference.parse(
                            firstAfterRestart.path("result").path("outputVersionRefs").get(0).asString());
                    var wrongVersion = MediaDevLiveFixtures.storedArtifact(POSTGRES, tenant, principal, sourceArtifacts.get(29));
                    assertThat(wrongVersion.versionId()).isNotEqualTo(resumedFirst.versionId());
                    long metadataRequests = forwarder.requestsMatching("GET /dev/v1/artifacts/");
                    long unversionedRequests = forwarder.requestsMatching("GET /api/v1/artifacts/");
                    Cli wrongVersionRead = cliCommand(work, cliPort, tenant, principal, outputReadToken, "artifact", "get",
                            "--request-json", JSON.writeValueAsString(Map.of(
                                    "artifactId", resumedFirst.artifactId(), "artifactVersionId", wrongVersion.versionId())));
                    assertThat(wrongVersionRead.exit()).isNotZero();
                    assertThat(wrongVersionRead.stdout()).isBlank();
                    assertThat(wrongVersionRead.stderrJson().path("commandId").asString())
                            .isEqualTo("media.cli.local-development.artifact.get");
                    assertThat(wrongVersionRead.stderrJson().path("code").asString()).isEqualTo("NOT_FOUND_IN_CALLER_SCOPE");
                    assertThat(forwarder.requestsMatching("GET /dev/v1/artifacts/")).isEqualTo(metadataRequests + 1);
                    assertThat(forwarder.requestsMatching("GET /api/v1/artifacts/")).isEqualTo(unversionedRequests);
                    String otherSubject = subject + "-other-reader";
                    String otherPrincipal = MediaVerifiedIdentityContracts.oidcPrincipalId(auth.issuer(), otherSubject);
                    String otherReadToken = auth.otherOwnerToken(
                            otherSubject, List.of("media:artifact:read", "media:project:dev:read"));
                    Cli foreignExactRead = cliCommand(work, cliPort, tenant, otherPrincipal, otherReadToken, "artifact", "get",
                            "--request-json", JSON.writeValueAsString(Map.of(
                                    "artifactId", resumedFirst.artifactId(), "artifactVersionId", resumedFirst.versionId())));
                    assertThat(foreignExactRead.exit()).isEqualTo(wrongVersionRead.exit());
                    assertThat(foreignExactRead.stdout()).isBlank();
                    assertThat(foreignExactRead.stderrJson().path("commandId")).isEqualTo(wrongVersionRead.stderrJson().path("commandId"));
                    assertThat(foreignExactRead.stderrJson().path("code")).isEqualTo(wrongVersionRead.stderrJson().path("code"));
                    assertThat(foreignExactRead.stderr()).doesNotContain(resumedFirst.artifactId(), resumedFirst.versionId());
                    assertThat(forwarder.requestsMatching("GET /dev/v1/artifacts/")).isEqualTo(metadataRequests + 2);
                    assertThat(forwarder.requestsMatching("GET /api/v1/artifacts/")).isEqualTo(unversionedRequests);

                    assertTerminalOutputReadback(work, cliPort, tenant, principal, outputReadToken, bucket,
                            rerun.stdoutJson().path("items").get(1), secondRequest, sourceArtifacts.get(30), 30);
                    for (String request : List.of(firstRequest, secondRequest, "job-kill-c-" + run)) {
                        assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                                + request + "'", tenant)).isEqualTo(1);
                    }

                    // A valid create-only identity reaches the real host but cannot observe the accepted job.
                    String acceptedRequest = "job-read-denied-" + run;
                    String withheldRequest = "job-after-read-denied-" + run;
                    Path readDenied = batchFile(work, "read-denied", List.of(
                            submit("r1", sourceArtifacts.get(31), acceptedRequest, 10_000),
                            submit("r2", sourceArtifacts.get(30), withheldRequest, 10_000)));
                    int responsesBeforeReadDenied = forwarder.responses.size();
                    int requestsBeforeReadDenied = forwarder.requests().size();
                    Cli deniedReadback = cli(work, cliPort, tenant, principal,
                            auth.token(List.of("media:job:create", "media:artifact:read")), readDenied, 20_000);
                    assertThat(deniedReadback.exit()).as(deniedReadback.toString()).isEqualTo(10);
                    JsonNode readDeniedItems = deniedReadback.stdoutJson().path("items");
                    assertThat(statuses(readDeniedItems)).containsExactly("OUTCOME_UNKNOWN", "NOT_RUN");
                    JsonNode accepted = readDeniedItems.get(0);
                    assertThat(accepted.path("finality").asString()).isEqualTo("UNKNOWN");
                    assertThat(accepted.path("error").path("code").asString()).isEqualTo("OUTCOME_UNKNOWN");
                    assertThat(accepted.path("error").path("requestId").asString()).isEqualTo(acceptedRequest);
                    assertThat(accepted.path("resume").path("requestId").asString()).isEqualTo(acceptedRequest);
                    String acceptedJobId = accepted.path("jobId").asString();
                    assertThat(acceptedJobId).isNotBlank();
                    List<String> responses = List.copyOf(forwarder.responses);
                    assertThat(responses.subList(responsesBeforeReadDenied, responses.size()))
                            .containsExactly("POST /api/v1/jobs 202", "GET /api/v1/jobs/" + acceptedJobId + " 403");
                    assertThat(forwarder.requests()).hasSize(requestsBeforeReadDenied + 2);
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + acceptedRequest + "'", tenant)).isEqualTo(1);
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + withheldRequest + "'", tenant)).isZero();
                    JsonNode authorizedReadback = readJobThroughInstalledSdk(
                            work, cliPort, tenant, principal, ownerToken, acceptedJobId, acceptedRequest);
                    assertThat(authorizedReadback.path("jobId").asString()).isEqualTo(acceptedJobId);

                    // The packed SDK shares the real host with the packed CLI. A lost SDK acknowledgement
                    // must retain the exact key, and replay must converge on one durable job and output.
                    String sdkRequest = "sdk-submit-" + run;
                    int sdkResponses = forwarder.responses.size();
                    forwarder.stallResponseAfterForward(request -> request.equals("POST /api/v1/jobs"), Duration.ofSeconds(8));
                    JsonNode unknown;
                    try {
                        unknown = submitThroughInstalledSdk(work, cliPort, tenant, principal, ownerToken,
                                sourceArtifacts.get(24), sdkRequest, 1500);
                    } finally {
                        forwarder.clearFault();
                    }
                    assertThat(unknown.path("outcome").asString()).isEqualTo("UNKNOWN");
                    assertThat(unknown.path("requestKey").asString()).isEqualTo(sdkRequest);
                    assertThat(List.copyOf(forwarder.responses).subList(sdkResponses, forwarder.responses.size()))
                            .containsExactly("POST /api/v1/jobs 202");
                    assertThat(awaitCount("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + sdkRequest + "'", tenant, 1)).isEqualTo(1);

                    JsonNode sdkReplay = submitThroughInstalledSdk(work, cliPort, tenant, principal, ownerToken,
                            sourceArtifacts.get(24), sdkRequest, 10_000);
                    assertThat(sdkReplay.path("outcome").asString()).isEqualTo("ACKNOWLEDGED");
                    String sdkJobId = sdkReplay.path("job").path("jobId").asString();
                    assertThat(sdkJobId).isNotBlank();
                    Cli crossRead = cliCommand(work, cliPort, tenant, principal, outputReadToken, "job", "get",
                            "--job", sdkJobId, "--request-id", sdkRequest, "--await-finality-ms", "20000");
                    assertThat(crossRead.exit()).as(crossRead.toString()).isZero();
                    JsonNode sdkJob = crossRead.stdoutJson().path("job");
                    JsonNode sdkItem = JSON.readTree(JSON.writeValueAsString(Map.of("requestId", sdkRequest,
                            "status", "SUCCESS", "finality", "COMPLETED", "result", Map.of("job", sdkJob))));
                    assertTerminalOutputReadback(work, cliPort, tenant, principal, outputReadToken, bucket,
                            sdkItem, sdkRequest, sourceArtifacts.get(24), 24);
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + sdkRequest + "'", tenant)).isEqualTo(1);

                    // Both installed consumers must make a foreign job indistinguishable from an absent job.
                    // The request identity is deliberately known to the caller and grants no read authority.
                    String missingJob = "job-missing-" + run;
                    Cli missingRead = cliCommand(work, cliPort, tenant, principal, outputReadToken, "job", "get",
                            "--job", missingJob, "--request-id", sdkRequest);
                    assertThat(missingRead.exit()).isNotZero();
                    assertThat(missingRead.stdout()).isBlank();
                    assertThat(missingRead.stderrJson().path("code").asString()).isEqualTo("JOB_NOT_FOUND");
                    JsonNode missingSdk = deniedJobReadThroughInstalledSdk(
                            work, cliPort, tenant, principal, outputReadToken, missingJob, sdkRequest);
                    assertThat(missingSdk.path("status").asInt()).isEqualTo(404);
                    String foreignTenant = "tenant-foreign-" + run;
                    String foreignToken = auth.tokenForTenant(foreignTenant, subject,
                            List.of("media:job:read", "media:project:dev:read"));
                    long readsBeforeForeign = forwarder.requestsMatching("GET /api/v1/jobs/");
                    long submissionsBeforeForeign = forwarder.requestsMatching("POST /api/v1/jobs");
                    Cli foreignRead = cliCommand(work, cliPort, foreignTenant, principal, foreignToken, "job", "get",
                            "--job", sdkJobId, "--request-id", sdkRequest);
                    assertThat(foreignRead.exit()).isEqualTo(missingRead.exit());
                    assertThat(foreignRead.stdout()).isBlank();
                    assertThat(foreignRead.stderrJson().path("commandId")).isEqualTo(missingRead.stderrJson().path("commandId"));
                    assertThat(foreignRead.stderrJson().path("code")).isEqualTo(missingRead.stderrJson().path("code"));
                    assertThat(foreignRead.stderr()).doesNotContain(sourceArtifacts.get(24), sdkJob.path("result").toString());
                    assertThat(deniedJobReadThroughInstalledSdk(work, cliPort, foreignTenant, principal,
                            foreignToken, sdkJobId, sdkRequest)).isEqualTo(missingSdk);
                    assertThat(forwarder.requestsMatching("GET /api/v1/jobs/")).isEqualTo(readsBeforeForeign + 2);
                    assertThat(forwarder.requestsMatching("POST /api/v1/jobs")).isEqualTo(submissionsBeforeForeign);

                    String sdkDeniedRequest = "sdk-denied-" + run;
                    JsonNode sdkDenied = submitThroughInstalledSdk(work, cliPort, tenant, principal,
                            auth.token(List.of("media:job:read")), sourceArtifacts.get(24), sdkDeniedRequest, 10_000);
                    assertThat(sdkDenied.path("outcome").asString()).isEqualTo("REJECTED");
                    assertThat(sdkDenied.path("status").asInt()).isEqualTo(403);
                    // The security filter returns an empty 403, so the SDK preserves its HTTP fallback code.
                    assertThat(sdkDenied.path("code").asString()).isEqualTo("HTTP_403");
                    assertThat(count("SELECT COUNT(*) FROM media_processing_jobs WHERE tenant_id=? AND request_id='"
                            + sdkDeniedRequest + "'", tenant)).isZero();

                } finally {
                    CLI_OIDC_PREFLIGHT.remove();
                    if (forwarder != null) forwarder.close();
                    try {
                        if (launcher[0] != null && launcher[0].isAlive()) stopLauncher(launcher[0]);
                    } finally {
                        deleteBucket(bucket);
                    }
                }
            }
        } finally {
            deleteTree(work);
        }
    }

    // ------------------------------------------------------------------ batch documents

    private static Map<String, Object> submit(String id, String artifactId, String requestId, int awaitMs) {
        return Map.of("id", id, "command", "job submit", "options", Map.of("artifact", artifactId,
                "request-id", requestId, "job-type", "TRANSCODE", "await-finality-ms", awaitMs));
    }

    private static Path batchFile(Path dir, String name, List<Map<String, Object>> items) throws Exception {
        Path file = dir.resolve(name + ".batch.json");
        Files.writeString(file, JSON.writeValueAsString(Map.of("schemaVersion", "media.dev.batch.v1", "items", items)));
        return file;
    }

    private static List<String> statuses(JsonNode items) {
        List<String> out = new ArrayList<>();
        items.forEach(item -> out.add(item.path("status").asString()));
        return out;
    }

    // ------------------------------------------------------------------ the built CLI, as its own process

    private record Cli(int exit, String stdout, String stderr) {
        JsonNode stdoutJson() throws Exception {
            String[] lines = stdout.strip().split("\\R");
            assertThat(lines).as("single-document stdout: " + this).hasSize(1);
            return JSON.readTree(lines[0]);
        }

        JsonNode stderrJson() throws Exception { return JSON.readTree(stderr.strip().split("\\R")[0]); }

        @Override public String toString() { return "exit=" + exit + " stdout=" + stdout + " stderr=" + stderr; }
    }

    private record RunningCli(Process process, Path stdout, Path stderr, String token) { }

    private static Cli cli(Path work, int port, String tenant, String principal, String token, Path batch,
            int requestTimeoutMs) throws Exception {
        return cliWithConfirmation(work, port, tenant, principal, token, batch,
                "sha256:" + sha256(Files.readAllBytes(batch)), requestTimeoutMs);
    }

    private static Cli cliWithConfirmation(Path work, int port, String tenant, String principal, String token,
            Path batch, String confirmation, int requestTimeoutMs) throws Exception {
        return invokeCli(work, batchCommand(work, port, tenant, principal, batch, confirmation), token, requestTimeoutMs);
    }

    private static RunningCli startBatchCli(Path work, int port, String tenant, String principal, String token,
            Path batch, String confirmation, int requestTimeoutMs) throws Exception {
        return startCli(work, batchCommand(work, port, tenant, principal, batch, confirmation), token, requestTimeoutMs);
    }

    private static List<String> batchCommand(Path work, int port, String tenant, String principal, Path batch,
            String confirmation) {
        return List.of("node", work.resolve(MediaDevLiveFixtures.INSTALLED_CLI).toString(), "batch", "run",
                "--endpoint", "http://127.0.0.1:" + port, "--tenant", tenant, "--principal", principal,
                "--file", batch.toString(), "--confirm-sha256", confirmation);
    }

    private static Cli cliCommand(Path work, int port, String tenant, String principal, String token,
            String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("node", work.resolve(MediaDevLiveFixtures.INSTALLED_CLI).toString(), args[0], args[1],
                "--endpoint", "http://127.0.0.1:" + port, "--tenant", tenant, "--principal", principal));
        for (int index = 2; index < args.length; index++) command.add(args[index]);
        return invokeCli(work, command, token, 20_000);
    }

    private static Cli invokeCli(Path work, List<String> command, String token, int requestTimeoutMs) throws Exception {
        return finishCli(startCli(work, command, token, requestTimeoutMs), 120);
    }

    private static RunningCli startCli(Path work, List<String> command, String token, int requestTimeoutMs) throws Exception {
        Path out = Files.createTempFile(work, "cli-out-", ".capture");
        Path err = Files.createTempFile(work, "cli-err-", ".capture");
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(work.resolve("packed-cli/consumer").toFile());
        builder.environment().remove("NODE_PATH");
        builder.environment().remove("NODE_OPTIONS");
        Map<String, String> oidcPreflight = CLI_OIDC_PREFLIGHT.get();
        if (oidcPreflight != null) builder.environment().putAll(oidcPreflight);
        builder.redirectOutput(out.toFile());
        builder.redirectError(err.toFile());
        builder.environment().put("GHATANA_MEDIA_REQUEST_TIMEOUT_MS", Integer.toString(requestTimeoutMs));
        builder.environment().put("GHATANA_MEDIA_BEARER_TOKEN", token);
        Process process = builder.start();
        return new RunningCli(process, out, err, token);
    }

    private static Cli finishCli(RunningCli child, int timeoutSeconds) throws Exception {
        Process process = child.process();
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("CLI command exceeded " + timeoutSeconds + " seconds");
        }
        String stdout = Files.readString(child.stdout(), StandardCharsets.UTF_8);
        String stderr = Files.readString(child.stderr(), StandardCharsets.UTF_8);
        if (stdout.contains(child.token()) || stderr.contains(child.token())) throw new AssertionError("CLI emitted credential material");
        return new Cli(process.exitValue(), stdout, stderr);
    }

    private static void signal(Process process, String signal) throws Exception {
        Process sender = new ProcessBuilder("node", "-e", "process.kill(Number(process.argv[1]), process.argv[2])",
                Long.toString(process.pid()), signal).start();
        assertThat(sender.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(sender.exitValue()).isZero();
    }

    private static Path repoRoot() {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (!Files.isRegularFile(root.resolve("scripts/media-dev-identity-token.mjs"))) {
            root = root.getParent();
            if (root == null) throw new AssertionError("Could not locate the Media repository root");
        }
        return root;
    }

    // ------------------------------------------------------------------ loopback forwarder (fault boundary)

    /** Forwards each request to the real launcher; may stall a response or kill the launcher before forwarding. */
    private static final class Forwarder implements AutoCloseable {
        private final HttpServer server;
        private final HttpClient client = HttpClient.newHttpClient();
        private final List<String> seen = new CopyOnWriteArrayList<>();
        private final List<String> responses = new CopyOnWriteArrayList<>();
        private volatile Predicate<String> stallWhen;
        private volatile Duration stallFor = Duration.ZERO;
        private volatile Predicate<String> killWhen;
        private volatile ThrowingRunnable killAction;
        private static final Set<String> RESTRICTED = Set.of("connection", "content-length", "expect", "host", "upgrade",
                "transfer-encoding", "keep-alive");

        Forwarder(int upstream) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", exchange -> handle(exchange, upstream));
            server.start();
        }

        int port() { return server.getAddress().getPort(); }

        List<String> requests() { return List.copyOf(seen); }

        long requestsMatching(String prefix) { return seen.stream().filter(entry -> entry.startsWith(prefix)).count(); }

        void stallResponseAfterForward(Predicate<String> when, Duration duration) { stallWhen = when; stallFor = duration; }

        void killBeforeForward(Predicate<String> when, ThrowingRunnable action) { killWhen = when; killAction = action; }

        void clearFault() { stallWhen = null; killWhen = null; killAction = null; }

        private void handle(HttpExchange exchange, int upstream) throws IOException {
            String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            seen.add(key);
            byte[] body = exchange.getRequestBody().readAllBytes();
            Predicate<String> kill = killWhen;
            if (kill != null && kill.test(key)) {
                try { killAction.run(); } catch (Exception failure) { throw new IOException(failure); }
                exchange.close(); // the connection drops with no response at all
                return;
            }
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + upstream + exchange.getRequestURI()))
                    .method(exchange.getRequestMethod(), body.length == 0 && !"POST".equals(exchange.getRequestMethod())
                            && !"PUT".equals(exchange.getRequestMethod()) ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(body));
            exchange.getRequestHeaders().forEach((name, values) -> {
                if (!RESTRICTED.contains(name.toLowerCase(java.util.Locale.ROOT))) values.forEach(value -> request.header(name, value));
            });
            try {
                HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                responses.add(key + " " + response.statusCode());
                Predicate<String> stall = stallWhen;
                if (stall != null && stall.test(key)) {
                    Thread.sleep(stallFor.toMillis()); // the host already acted; the caller never gets the answer
                    exchange.close();
                    return;
                }
                response.headers().map().forEach((name, values) -> {
                    if (!RESTRICTED.contains(name.toLowerCase(java.util.Locale.ROOT)) && !name.startsWith(":")) {
                        values.forEach(value -> exchange.getResponseHeaders().add(name, value));
                    }
                });
                byte[] payload = response.body();
                exchange.sendResponseHeaders(response.statusCode(), payload.length == 0 ? -1 : payload.length);
                if (payload.length > 0) exchange.getResponseBody().write(payload);
                exchange.close();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                exchange.close();
            } catch (IOException upstreamFailure) {
                exchange.close(); // upstream really is down: the caller sees a dropped connection
            }
        }

        @Override public void close() { server.stop(0); }
    }

    @FunctionalInterface private interface ThrowingRunnable { void run() throws Exception; }

    // ------------------------------------------------------------------ persistence and process helpers

    private static long count(String sql, String tenant) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenant);
            try (var rows = statement.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }

    private static long awaitCount(String sql, String tenant, long expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        long value = count(sql, tenant);
        while (value != expected && System.nanoTime() < deadline) { Thread.sleep(200); value = count(sql, tenant); }
        return value;
    }

    private static void awaitRequestCount(Forwarder forwarder, String prefix, long expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (forwarder.requestsMatching(prefix) < expected && System.nanoTime() < deadline) Thread.sleep(50);
        assertThat(forwarder.requestsMatching(prefix)).isEqualTo(expected);
    }

    private static byte[] sineWav(int seed) {
        int samples = 16_000;
        byte[] bytes = new byte[44 + samples * 2];
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(bytes.length - 8)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(16_000).putInt(32_000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples * 2);
        double frequency = 300 + seed * 70;
        for (int index = 0; index < samples; index++) {
            buffer.putShort((short) (Math.sin(2 * Math.PI * frequency * index / 16_000.0) * 12_000));
        }
        return bytes;
    }

    private static String uploadSineSource(Path work, int port, String tenant, String principal, String token,
            String run, int seed) throws Exception {
        Path source = work.resolve("source-" + seed + ".wav");
        Files.write(source, sineWav(seed));
        Cli uploaded = cliCommand(work, port, tenant, principal, token,
                "artifact", "upload", "--file", source.toString(), "--content-type", "audio/wav",
                "--classification", "INTERNAL", "--retention", "P30D",
                "--idempotency-key", "up-" + run + "-" + seed);
        assertThat(uploaded.exit).as(uploaded.toString()).isZero();
        return uploaded.stdoutJson().path("artifact").path("artifactId").asString();
    }

    private static void assertTerminalOutputReadback(Path work, int port, String tenant, String principal, String token,
            String bucket, JsonNode item, String requestId, String sourceArtifactId, int sourceSeed) throws Exception {
        assertThat(item.path("requestId").asString()).isEqualTo(requestId);
        assertThat(item.path("status").asString()).isEqualTo("SUCCESS");
        assertThat(item.path("finality").asString()).isEqualTo("COMPLETED");
        JsonNode job = item.path("result").path("job");
        String jobId = job.path("jobId").asString();
        assertThat(jobId).isNotBlank();
        assertThat(job.path("requestId").asString()).isEqualTo(requestId);
        assertThat(job.path("tenantId").asString()).isEqualTo(tenant);
        assertThat(job.path("principalId").asString()).isEqualTo(principal);
        assertThat(job.path("artifactId").asString()).isEqualTo(sourceArtifactId);
        assertThat(job.path("status").asString()).isEqualTo("COMPLETED");
        assertThat(job.path("jobType").asString()).isEqualTo("TRANSCODE");
        assertThat(readJobThroughInstalledSdk(work, port, tenant, principal, token, jobId, requestId)).isEqualTo(job);

        JsonNode result = job.path("result");
        JsonNode outputRefs = result.path("outputVersionRefs");
        assertThat(outputRefs).as("completed TRANSCODE has one exact output version").hasSize(1);
        String outputVersionRef = outputRefs.get(0).asString();
        MediaArtifactVersionReference reference = MediaArtifactVersionReference.parse(outputVersionRef);
        JsonNode transcodeResult = result.path("transcodeResult");
        assertThat(transcodeResult.path("operationRef").asString()).isEqualTo("media.deliver.transcode");
        assertThat(transcodeResult.path("artifactType").asString()).isEqualTo("DELIVERY_PACKAGE");
        assertThat(transcodeResult.path("result").path("kind").asString()).isEqualTo("DELIVERY_PACKAGE");
        assertThat(transcodeResult.path("result").path("artifactVersionRef").asString()).isEqualTo(outputVersionRef);

        Cli exactMetadata = cliCommand(work, port, tenant, principal, token, "artifact", "get",
                "--request-json", JSON.writeValueAsString(Map.of("artifactId", reference.artifactId(),
                        "artifactVersionId", reference.versionId())));
        assertThat(exactMetadata.exit()).as(exactMetadata.toString()).isZero();
        assertThat(exactMetadata.stderr()).isBlank();
        JsonNode metadataEnvelope = exactMetadata.stdoutJson();
        assertThat(metadataEnvelope.path("commandId").asString()).isEqualTo("media.cli.local-development.artifact.get");
        JsonNode metadata = metadataEnvelope.path("result");
        JsonNode summary = metadata.path("outputs").get(0).path("payload");
        assertThat(summary.path("artifactId").asString()).isEqualTo(reference.artifactId());
        assertThat(summary.path("versionId").asString()).isEqualTo(reference.versionId());
        assertThat(summary.path("declaredMediaType").asString()).isEqualTo("audio/flac");
        long declaredBytes = summary.path("declaredByteLength").asLong();
        assertThat(declaredBytes).isPositive();

        HttpClient client = HttpClient.newHttpClient();
        String contentPath = "/dev/v1/artifacts/" + pathSegment(reference.artifactId())
                + "/content?versionId=" + pathSegment(reference.versionId());
        HttpResponse<byte[]> contentResponse = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + contentPath))
                .header("X-Tenant-Id", tenant).header("Authorization", "Bearer " + token)
                .header("If-Match", reference.versionId()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(contentResponse.statusCode()).as("exact version content readback").isEqualTo(200);
        byte[] bytes = contentResponse.body();
        assertThat(bytes).isNotEmpty();
        assertThat(bytes.length).isEqualTo(declaredBytes);
        String sha = sha256(bytes);
        assertThat(contentResponse.headers().firstValue("ETag").orElseThrow())
                .isEqualTo("\"sha256:" + sha + "\"");
        var source = MediaDevLiveFixtures.storedArtifact(POSTGRES, tenant, principal, sourceArtifactId);
        assertThat(source.sha256()).isEqualTo(sha256(sineWav(sourceSeed)));
        var stored = MediaDevLiveFixtures.storedArtifact(POSTGRES, tenant, principal, reference.artifactId());
        assertThat(stored.versionId()).isEqualTo(reference.versionId());
        assertThat(stored.sha256()).isEqualTo(sha);
        assertThat(MediaDevLiveFixtures.s3Bytes(LOCALSTACK, bucket, stored)).containsExactly(bytes);

        try (var connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.prepareStatement("""
                     SELECT artifact_id, version_id, metadata_json FROM media_artifacts
                     WHERE tenant_id=? AND principal_id=?
                         AND CAST(metadata_json AS jsonb)->>'derivation'='TRANSCODE'
                         AND CAST(metadata_json AS jsonb)->>'jobId'=?
                     """)) {
            statement.setString(1, tenant);
            statement.setString(2, principal);
            statement.setString(3, jobId);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("artifact_id")).isEqualTo(reference.artifactId());
                assertThat(rows.getString("version_id")).isEqualTo(reference.versionId());
                JsonNode lineage = JSON.readTree(rows.getString("metadata_json"));
                assertThat(lineage.path("derivation").asString()).isEqualTo("TRANSCODE");
                assertThat(lineage.path("jobId").asString()).isEqualTo(jobId);
                assertThat(lineage.path("requestId").asString()).isEqualTo(requestId);
                assertThat(lineage.path("derivedFromArtifactId").asString()).isEqualTo(sourceArtifactId);
                assertThat(lineage.path("derivedFromArtifactVersionId").asString()).isEqualTo(source.versionId());
                assertThat(lineage.path("sourceSha256").asString()).isEqualTo(source.sha256());
                assertThat(lineage.path("sha256").asString()).isEqualTo(sha);
                assertThat(rows.next()).isFalse();
            }
        }
        JsonNode probe = MediaDevVoiceJourneySupport.probe(bytes, "flac");
        JsonNode audio = MediaDevVoiceJourneySupport.stream(probe, "audio");
        assertThat(audio).isNotNull();
        assertThat(audio.path("codec_name").asString()).isEqualTo("flac");
        assertThat(probe.path("format").path("duration").asDouble()).isPositive();
    }

    private static JsonNode submitThroughInstalledSdk(Path work, int port, String tenant, String principal, String token,
            String artifactId, String requestId, int timeoutMs) throws Exception {
        Cli result = invokeCli(work, List.of("node", "--input-type=module", "--eval", """
                import { createMediaCanonicalClient } from '@audio-video/client/canonical-operations';
                import { MediaClientError, MediaOperationAmbiguousError } from '@audio-video/client/http-core';
                const [port, tenantId, principal, artifactId, requestId, timeout] = process.argv.slice(1);
                const client = createMediaCanonicalClient({
                  baseUrl: `http://127.0.0.1:${port}`, tenantId,
                  defaultHeaders: { "X-Principal-Id": principal },
                  getAccessToken: () => process.env.GHATANA_MEDIA_BEARER_TOKEN,
                  requestTimeoutMs: Number(timeout),
                });
                try {
                  const job = await client.submitJob({ requestId, correlationId: `sdk-${requestId}`,
                    artifactId, jobType: 'TRANSCODE', idempotencyKey: requestId });
                  console.log(JSON.stringify({ outcome: 'ACKNOWLEDGED', job }));
                } catch (error) {
                  if (error instanceof MediaOperationAmbiguousError) {
                    console.log(JSON.stringify({ outcome: 'UNKNOWN', requestKey: error.requestKey }));
                  } else if (error instanceof MediaClientError) {
                    console.log(JSON.stringify({ outcome: 'REJECTED', status: error.statusCode, code: error.detail.code }));
                  } else { throw error; }
                }
                """, Integer.toString(port), tenant, principal, artifactId, requestId, Integer.toString(timeoutMs)), token, timeoutMs);
        assertThat(result.exit()).as(result.toString()).isZero();
        return result.stdoutJson();
    }

    private static JsonNode readJobThroughInstalledSdk(Path work, int port, String tenant, String principal, String token,
            String jobId, String requestId) throws Exception {
        Cli readback = invokeCli(work, List.of("node", "--input-type=module", "--eval", """
                import { createMediaCanonicalClient } from '@audio-video/client/canonical-operations';
                const [port, tenantId, principal, jobId, requestId] = process.argv.slice(1);
                const client = createMediaCanonicalClient({
                  baseUrl: `http://127.0.0.1:${port}`, tenantId,
                  defaultHeaders: { "X-Principal-Id": principal },
                  getAccessToken: () => process.env.GHATANA_MEDIA_BEARER_TOKEN,
                  requestTimeoutMs: 10000,
                });
                const job = await client.getJobByRequest(jobId, requestId);
                console.log(JSON.stringify(job));
                """, Integer.toString(port), tenant, principal, jobId, requestId), token, 10_000);
        assertThat(readback.exit).as(readback.toString()).isZero();
        return readback.stdoutJson();
    }

    private static JsonNode deniedJobReadThroughInstalledSdk(Path work, int port, String tenant, String principal,
            String token, String jobId, String requestId) throws Exception {
        Cli readback = invokeCli(work, List.of("node", "--input-type=module", "--eval", """
                import { createMediaCanonicalClient } from '@audio-video/client/canonical-operations';
                import { MediaClientError } from '@audio-video/client/http-core';
                const [port, tenantId, principal, jobId, requestId] = process.argv.slice(1);
                const client = createMediaCanonicalClient({
                  baseUrl: `http://127.0.0.1:${port}`, tenantId,
                  defaultHeaders: { "X-Principal-Id": principal },
                  getAccessToken: () => process.env.GHATANA_MEDIA_BEARER_TOKEN,
                  requestTimeoutMs: 10000,
                });
                try {
                  await client.getJobByRequest(jobId, requestId);
                  throw new Error('A job outside the caller scope must not be returned');
                } catch (error) {
                  if (!(error instanceof MediaClientError)) throw error;
                  console.log(JSON.stringify({ status: error.statusCode, code: error.detail.code }));
                }
                """, Integer.toString(port), tenant, principal, jobId, requestId), token, 10_000);
        assertThat(readback.exit()).as(readback.toString()).isZero();
        return readback.stdoutJson();
    }

    private static String pathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Map<String, String> environment(String bucket, int port, String tenant, String principal,
            String ffmpeg, String ffprobe, Path spool, String projectTimelineSchema) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENABLED", "true");
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "dev");
        env.put("MEDIA_PROFILE", "dev");
        env.put("MEDIA_ISOLATED_DEVELOPMENT_EXECUTION", "true"); // Synthetic CLI batch needs core readiness only.
        env.put("MEDIA_HTTP_PORT", Integer.toString(port));
        env.put("MEDIA_LOCAL_PROVIDER_ENABLED", "false");
        env.put("MEDIA_DEV_RENDER_FFMPEG", ffmpeg);
        env.put("MEDIA_DEV_RENDER_FFPROBE", ffprobe);
        env.put("MEDIA_DEV_FFMPEG_JOB_SPOOL", spool.toString());
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_LAUNCHER_DB_PASSWORD");
        env.put("MEDIA_LAUNCHER_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        env.put("MEDIA_PROJECT_TIMELINE_DEV_ENABLED", "true");
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_PROJECT_TIMELINE_SCHEMA", projectTimelineSchema);
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_PROJECT_TIMELINE_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_PROJECT_TIMELINE_DB_PASSWORD");
        env.put("MEDIA_PROJECT_TIMELINE_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_LAUNCHER_SECRET");
        env.put("MEDIA_LAUNCHER_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_LAUNCHER_SECRET", LOCALSTACK.getSecretKey());
        env.put("MEDIA_LIFECYCLE_FEED_TOKEN_KEY_REFERENCE", "secret:env:MEDIA_CLI_BATCH_FEED_TOKEN_KEY");
        env.put("MEDIA_CLI_BATCH_FEED_TOKEN_KEY", "media-cli-batch-feed-token-key-" + bucket);
        env.put("MEDIA_LIFECYCLE_REDACTION_KEY_REFERENCE", "secret:env:MEDIA_CLI_BATCH_REDACTION_KEY");
        env.put("MEDIA_CLI_BATCH_REDACTION_KEY", "media-cli-batch-redaction-key-" + bucket);
        env.put("MEDIA_FIXTURE_NATIVE_LIFECYCLE_TENANT", tenant);
        env.put("MEDIA_FIXTURE_NATIVE_LIFECYCLE_PRINCIPAL", principal);
        return env;
    }

    private static void installDescriptors(Path root) throws Exception {
        Path services = root.resolve("META-INF/services");
        Files.createDirectories(services);
        Files.writeString(services.resolve("com.ghatana.governance.PolicyEngine"),
                MediaLauncherProcessFixtures.Policy.class.getName() + "\n");
        Files.writeString(services.resolve("com.ghatana.media.runtime.MediaRuntimeContracts$MediaProcessingProvider"),
                MediaLauncherProcessFixtures.Stt.class.getName() + "\n");
        Files.writeString(services.resolve("com.ghatana.media.runtime.MediaRuntimeContracts$MediaStreamingProvider"),
                "com.ghatana.media.launcher.LocalMediaRuntimeSupport$DiagnosticStreamingProvider\n");
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build();
    }

    private static Process startLauncher(String classpath, Map<String, String> env, Path log) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath, "com.ghatana.media.integration.MediaLauncherProcessFixtures");
        builder.environment().putAll(env);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        return builder.start();
    }

    private static void awaitReady(Process process, int port, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                String capturedLog = Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "(launcher log not found)";
                throw new AssertionError("MediaLauncher exited: " + process.exitValue() + "\nLauncher log:\n" + capturedLog);
            }
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/health/ready")).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return;
            } catch (IOException ignored) { }
            Thread.sleep(200);
        }
        throw new AssertionError("MediaLauncher did not become ready");
    }

    private static void stopLauncher(Process process) throws Exception {
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void deleteBucket(String bucket) {
        try (S3Client s3 = s3()) {
            s3.listObjectsV2(builder -> builder.bucket(bucket)).contents().forEach(object ->
                    s3.deleteObject(builder -> builder.bucket(bucket).key(object.key())));
            s3.deleteBucket(builder -> builder.bucket(bucket));
        } catch (Exception ignored) { }
    }

    private static void deleteTree(Path root) {
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }
}
