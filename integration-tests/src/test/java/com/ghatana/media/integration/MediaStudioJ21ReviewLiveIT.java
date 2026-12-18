package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevLiveFixtures.JSON;
import static com.ghatana.media.integration.MediaDevStoryboardFaultIT.StoryboardOidcHost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** Studio owner and assigned reviewer use separate signed TEST identities on one exact project revision. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaStudioJ21ReviewLiveIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private static byte[] image(int color) throws Exception {
        var image = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) image.setRGB(x, y, color);
        var bytes = new java.io.ByteArrayOutputStream();
        assertThat(javax.imageio.ImageIO.write(image, "png", bytes)).isTrue();
        return bytes.toByteArray();
    }

    @Test
    void studioReviewsExactArtifactVersionAndFencesSupersededAndRevokedAssignments() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK,
                MediaDevStoryboardJourneyIT.withEnv(Map.of("MEDIA_DEV_INTAKE_ENABLED", "true")))) {
            String first = host.upload("review-v1.png", "image/png", image(0x203040));
            String second = host.upload("review-v2.png", "image/png", image(0x405060));
            String firstVersion = MediaDevStoryboardSupport.version(host.storage, host.principal, first);
            String secondVersion = MediaDevStoryboardSupport.version(host.storage, host.principal, second);
            String lineage = "studio-review-" + host.run;
            host.ownerPost("/dev/v1/intakes", Map.of("lineageId", lineage, "artifactId", first,
                    "artifactVersionId", firstVersion), 201);
            Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
            while (root != null && !Files.isRegularFile(root.resolve("apps/media-studio/test/media-studio-j21-browser.mjs"))) root = root.getParent();
            assertThat(root).isNotNull();
            Path script = root.resolve("apps/media-studio/test/media-studio-j21-browser.mjs");
            Path vite = root.resolve("apps/media-studio/node_modules/vite/bin/vite.js");
            Path playwright = root.resolve("node_modules/playwright/index.mjs");
            if (!Files.isRegularFile(playwright)) playwright = root.resolve("apps/media-experience-explorer/node_modules/playwright/index.mjs");
            assertThat(vite).isRegularFile();
            assertThat(playwright).isRegularFile();
            ProcessBuilder builder = new ProcessBuilder("node", script.toString());
            builder.directory(root.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(host.log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(host.port));
            env.put("MEDIA_J21_STUDIO_PORT", Integer.toString(MediaDevProjectTimelineRestartIT.freePort()));
            env.put("MEDIA_J21_REVIEWER", host.other);
            env.put("MEDIA_J21_OWNER_TOKEN", host.token);
            env.put("MEDIA_J21_REVIEWER_TOKEN", host.otherToken);
            env.put("MEDIA_J21_ARTIFACT_ID", first);
            env.put("MEDIA_J21_ARTIFACT_VERSION", firstVersion);
            env.put("MEDIA_J21_ARTIFACT_ID_2", second);
            env.put("MEDIA_J21_ARTIFACT_VERSION_2", secondVersion);
            env.put("MEDIA_DEV_VITE_BINARY", vite.toString());
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwright.toString());
            Process browser = builder.start();
            try (BufferedReader output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                String caseId = event(output, "reviewer-opened", host.log).path("caseId").asString();
                String path = "/dev/v1/reviews/" + caseId;
                JsonNode assigned = host.ownerGet(path, 200);
                assertThat(assigned.path("subject").path("reference").asString())
                        .isEqualTo("artifact_version:" + first + "@" + firstVersion);
                assertThat(assigned.path("assignments").get(0).path("reviewerPrincipalId").asString()).isEqualTo(host.other);
                host.ownerPost("/dev/v1/intakes", Map.of("lineageId", lineage, "artifactId", second,
                        "artifactVersionId", secondVersion), 201);
                send(input, "HEAD-ADVANCED");
                event(output, "review-stale", host.log);
                Map<String, Object> decision = Map.of("requestId", "studio-stale-" + host.run,
                        "expectedCaseRevision", assigned.path("caseRevision").asInt(), "decision", "ACCEPT", "scope", "APPROVAL",
                        "reason", "TEST: stale artifact must be refused", "confirmed", true);
                var stale = host.other("POST", path + "/decisions", decision);
                assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
                assertThat(stale.body()).contains("REVIEW_SUBJECT_STALE");
                send(input, "TEST-STALE-DENIED");
                event(output, "review-revoked", host.log);
                var revoked = host.other("POST", path + "/decisions", decision);
                assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(403);
                assertThat(revoked.body()).contains("REVIEWER_NOT_ASSIGNED");
                send(input, "TEST-REVOKED-DENIED");
                String currentCase = event(output, "done", host.log).path("currentCaseId").asString();
                assertThat(currentCase).isNotBlank().isNotEqualTo(caseId);
                assertThat(browser.waitFor(30, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.exitValue()).as("Studio browser; see %s", host.log).isZero();
                host.restart();
                JsonNode old = host.ownerGet(path, 200);
                assertThat(old.path("currentness").asString()).isEqualTo("STALE");
                assertThat(old.path("assignments").get(0).path("status").asString()).isEqualTo("REVOKED");
                assertThat(old.path("records")).isEmpty();
                JsonNode current = host.ownerGet("/dev/v1/reviews/" + currentCase, 200);
                assertThat(current.path("subject").path("reference").asString())
                        .isEqualTo("artifact_version:" + second + "@" + secondVersion);
                assertThat(current.path("reviewState").path("humanReviewApproval").asBoolean()).isFalse();
                assertThat(current.path("records").get(0).path("principalId").asString()).isEqualTo(host.other);
                assertThat(current.path("records").get(0).path("decision").asString()).isEqualTo("ACCEPT");
                host.markPassed();
            } finally {
                if (browser.isAlive()) {
                    browser.descendants().forEach(ProcessHandle::destroyForcibly);
                    browser.destroyForcibly();
                }
            }
        }
    }

    @Test
    void studioOwnerAssignsAndRevokesAnExactRevisionReviewer() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK, MediaDevStoryboardJourneyIT.withEnv(Map.of()))) {
            String workspace = host.ownerGet("/dev/v1/context", 200).path("selectedAuthorizedWorkspaceId").asString();
            String project = host.ownerPost("/dev/v1/projects", Map.of("selectedAuthorizedWorkspaceId", workspace,
                    "title", "Studio review " + host.run, "requestId", "studio-review-project-" + host.run), 201)
                    .path("project").path("projectId").asString();
            String revision = host.ownerGet("/dev/v1/projects/" + project, 200).path("currentRevision").path("revisionId").asString();
            Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
            while (root != null && !Files.isRegularFile(root.resolve("apps/media-studio/test/media-studio-j21-browser.mjs"))) root = root.getParent();
            assertThat(root).as("Media repository root").isNotNull();
            Path script = root.resolve("apps/media-studio/test/media-studio-j21-browser.mjs");
            Path vite = root.resolve("apps/media-studio/node_modules/vite/bin/vite.js");
            Path playwright = root.resolve("node_modules/playwright/index.mjs");
            if (!Files.isRegularFile(playwright)) playwright = root.resolve("apps/media-experience-explorer/node_modules/playwright/index.mjs");
            assertThat(vite).isRegularFile();
            assertThat(playwright).isRegularFile();
            ProcessBuilder builder = new ProcessBuilder("node", script.toString());
            builder.directory(root.toFile());
            builder.redirectError(ProcessBuilder.Redirect.appendTo(host.log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(host.port));
            env.put("MEDIA_J21_STUDIO_PORT", Integer.toString(MediaDevProjectTimelineRestartIT.freePort()));
            env.put("MEDIA_J21_PROJECT", project);
            env.put("MEDIA_J21_REVIEWER", host.other);
            env.put("MEDIA_J21_OWNER_TOKEN", host.token);
            env.put("MEDIA_J21_REVIEWER_TOKEN", host.otherToken);
            env.put("MEDIA_DEV_VITE_BINARY", vite.toString());
            env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwright.toString());
            Process browser = builder.start();
            try (BufferedReader output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
                String caseId = event(output, "reviewer-opened", host.log).path("caseId").asString();
                assertThat(caseId).isNotBlank();
                String reviewPath = "/dev/v1/reviews/" + caseId;
                JsonNode assigned = host.ownerGet(reviewPath, 200);
                assertThat(assigned.path("subject").path("reference").asString()).isEqualTo("project_revision:" + project + "@" + revision);
                assertThat(assigned.path("assignments").get(0).path("reviewerPrincipalId").asString()).isEqualTo(host.other);
                String currentRevision = host.ownerPost("/dev/v1/projects/" + project + "/timelines", Map.of("expectedHeadRevisionId", revision,
                        "timelineId", "review-timeline", "requestId", "studio-review-head-" + host.run), 201)
                        .path("revision").path("revisionId").asString();
                send(input, "HEAD-ADVANCED");
                event(output, "review-stale", host.log);
                var stale = host.other("POST", reviewPath + "/decisions", Map.of("requestId", "studio-stale-" + host.run,
                        "expectedCaseRevision", assigned.path("caseRevision").asInt(), "decision", "ACCEPT", "scope", "APPROVAL",
                        "reason", "TEST: stale case must be refused", "confirmed", true));
                assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
                assertThat(stale.body()).contains("REVIEW_SUBJECT_STALE");
                send(input, "TEST-STALE-DENIED");
                event(output, "review-revoked", host.log);
                var revoked = host.other("POST", reviewPath + "/decisions", Map.of("requestId", "studio-revoked-" + host.run,
                        "expectedCaseRevision", assigned.path("caseRevision").asInt(), "decision", "ACCEPT", "scope", "APPROVAL",
                        "reason", "TEST: revoked assignment must be refused", "confirmed", true));
                assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(403);
                assertThat(revoked.body()).contains("REVIEWER_NOT_ASSIGNED");
                send(input, "TEST-REVOKED-DENIED");
                JsonNode completed = event(output, "done", host.log);
                String currentCaseId = completed.path("currentCaseId").asString();
                assertThat(currentCaseId).isNotBlank().isNotEqualTo(caseId);
                assertThat(completed.path("currentRevision").asString()).isEqualTo(currentRevision);
                assertThat(browser.waitFor(30, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.exitValue()).as("Studio browser; see %s", host.log).isZero();
                host.restart();
                JsonNode durable = host.ownerGet(reviewPath, 200);
                assertThat(durable.path("currentness").asString()).isEqualTo("STALE");
                assertThat(durable.path("assignments").get(0).path("status").asString()).isEqualTo("REVOKED");
                assertThat(durable.path("reviewState").path("establishesApproval").asBoolean()).isFalse();
                assertThat(durable.path("records")).isEmpty();
                assertThat(host.other("GET", reviewPath, null).statusCode()).isEqualTo(403);
                JsonNode current = host.ownerGet("/dev/v1/reviews/" + currentCaseId, 200);
                assertThat(current.path("subject").path("reference").asString())
                        .isEqualTo("project_revision:" + project + "@" + currentRevision);
                assertThat(current.path("currentness").asString()).isEqualTo("CURRENT");
                assertThat(current.path("reviewState").path("establishesApproval").asBoolean()).isFalse();
                assertThat(current.path("reviewState").path("humanReviewApproval").asBoolean()).isFalse();
                assertThat(current.path("records").size()).isEqualTo(1);
                JsonNode decision = current.path("records").get(0);
                assertThat(decision.path("kind").asString()).isEqualTo("DECISION");
                assertThat(decision.path("principalId").asString()).isEqualTo(host.other);
                assertThat(decision.path("decision").asString()).isEqualTo("ACCEPT");
                assertThat(decision.path("scope").asString()).isEqualTo("APPROVAL");
                host.markPassed();
            } finally {
                if (browser.isAlive()) {
                    browser.descendants().forEach(ProcessHandle::destroyForcibly);
                    browser.destroyForcibly();
                }
            }
        }
    }

    private static JsonNode event(BufferedReader output, String expected, Path log) throws Exception {
        FutureTask<String> read = new FutureTask<>(output::readLine);
        Thread thread = new Thread(read, "studio-j21-browser-output");
        thread.setDaemon(true);
        thread.start();
        String line = read.get(150, TimeUnit.SECONDS);
        assertThat(line).as("Studio browser event %s; see %s", expected, log).isNotNull();
        JsonNode event = JSON.readTree(line);
        assertThat(event.path("event").asString()).as("Studio browser event").isEqualTo(expected);
        return event;
    }

    private static void send(BufferedWriter input, String message) throws Exception {
        input.write(message + "\n");
        input.flush();
    }
}
