package com.ghatana.media.integration;

import com.ghatana.media.launcher.MediaDevPcmClockTestBridge;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;

import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevVoiceJourneySupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/** J-04 placement with an isolated, scoped nonhuman source-owner decision. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevVoicePlacementIT {
    @Container private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void hostedVoicePlacementUsesExactCurrentSourceAuthority() throws Exception {
        var speech = kokoroEnvironment(modelRoot());
        MediaDevVoiceSynthesisJourneyIT.requireRealToolchain(speech);
        var host = MediaDevVoiceSynthesisJourneyIT.host("voiceui", speech, POSTGRES, LOCALSTACK);
        String run = UUID.randomUUID().toString().replace("-", "");
        Process launcher = null;
        Process browser = null;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, host.services().resolve("shared-auth"), run,
                host.tenant(), "voice-ui-owner-" + run, Set.of("media.operation.synthesis.v1",
                        "media.operation-slice.create-project.v1", "media.operation.project-timeline.write.v1",
                        "media.operation.project-timeline.read.v1", "media.operation.artifact.derive.v1"))) {
            var env = host.environment();
            auth.configure(env);
            env.put("MEDIA_DEV_SOURCE_RIGHTS_OPERATOR_PERMISSION", "media:source-rights:dev:provision");
            String token = auth.token(List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:project:dev:create", "media:project:dev:write", "media:project:dev:read",
                    "media:source-rights:dev:provision"), 900);
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            auth.selectWorkspaceContext(host.port(), token);

            Path root = MediaDevExplorerVoiceSynthesisLiveIT.findMediaRepoRoot();
            Path vite = MediaDevExplorerVoiceSynthesisLiveIT.findViteBinary(root);
            var builder = new ProcessBuilder("node", root.resolve(
                    "apps/media-experience-explorer/test/dev-voice-synthesis-live-browser.mjs").toString());
            builder.directory(root.toFile()).redirectError(ProcessBuilder.Redirect.appendTo(host.log().toFile()));
            var browserEnv = builder.environment();
            browserEnv.put("MEDIA_DEV_VOICE_BROWSER_TOKEN", token);
            browserEnv.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(host.port()));
            browserEnv.put("MEDIA_DEV_VITE_BINARY", vite.toString());
            browserEnv.put("MEDIA_DEV_VITE_VERSION", MediaDevExplorerVoiceSynthesisLiveIT.packageVersion(vite));
            browserEnv.put("MEDIA_DEV_PLAYWRIGHT_MODULE", MediaDevExplorerVoiceSynthesisLiveIT.findPlaywrightModule(root).toString());
            browserEnv.put("MEDIA_DEV_VOICE_BROWSER_AUTHORIZED", "true");
            browserEnv.put("MEDIA_DEV_VOICE_BROWSER_SAFE_DIAGNOSTICS", "true");
            browser = builder.start();
            try (var output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8))) {
                var first = readBrowserEvent(output, host.log());
                assertThat(first.path("phase").asString()).isEqualTo("placement-needs-authority");
                String projectId = first.path("projectId").asString();
                var artifact = first.path("artifact");
                String artifactId = artifact.path("artifactId").asString();
                String version = artifact.path("artifactVersionId").asString();
                String sha = artifact.path("sha256").asString();
                var stored = storedArtifact(POSTGRES, host.tenant(), auth.principal(), artifactId);
                assertThat(stored.versionId()).isEqualTo(version);
                byte[] wav = s3Bytes(LOCALSTACK, host.bucket(), stored);
                assertThat(sha256(wav)).isEqualTo(sha);
                var clock = MediaDevPcmClockTestBridge.receipt(host.tenant(), auth.principal(), artifactId, version, sha, wav);
                var project = get(host.port(), host.tenant(), token, "/dev/v1/projects/" + projectId, 200);
                var revision = project.path("currentRevision");
                assertThat(revision.path("timelines").get(0).path("graph").path("clips")).isEmpty();
                String head = revision.path("revisionId").asString();
                String semantic = revision.path("timelines").get(0).path("semanticVersionId").asString();

                stopLauncher(launcher);
                launcher = null;
                provision(host, token, List.of("apply", "--source-artifact-id", artifactId,
                        "--source-version-id", version, "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition",
                        "NOT_APPLICABLE_HUMAN_CONSENT", "--consent-decision-id", "", "--source-clock-evidence-ref",
                        clock.get("evidenceRef").toString(), "--provenance-ref", "sha256:" + sha,
                        "--operation", "media.operation-slice.attach-source-asset", "--purpose", "media.project.source-asset.attach",
                        "--region", "local", "--provider-retention", "NONE", "--expires-at", Instant.now().plusSeconds(1800).toString(),
                        "--correlation-id", "voice-ui-placement-" + run));
                MediaDevProjectTimelineRestartIT.writeTimelineSourceUsePolicy(host.services().resolve("voice-ui-source-use-policy.json"),
                        env, run, host.tenant(), auth.principal(), auth.workspace(), projectId, head, "timeline-main", semantic,
                        artifactId, version, sha, "sha256:" + sha, "attach");
                launcher = startLauncher(host.classpath(), env, host.log());
                awaitReady(launcher, host.port(), host.log());
                auth.selectWorkspaceContext(host.port(), token);
                try (var input = browser.getOutputStream()) {
                    input.write("{\"phase\":\"placement-authorized\"}\n".getBytes(StandardCharsets.UTF_8));
                    input.flush();
                }
                var placed = readBrowserEvent(output, host.log());
                assertThat(placed.path("phase").asString()).isEqualTo("placement-verified");
                assertThat(placed.path("projectId").asString()).isEqualTo(projectId);
                String placedRevision = placed.path("revisionId").asString();
                assertThat(placedRevision).isNotEqualTo(head);
                assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
                if (browser.exitValue() != 0) {
                    var diagnostics = Files.readAllLines(host.log()).stream()
                            .filter(line -> line.startsWith("VOICE_BROWSER_CHECKPOINT ")).toList();
                    throw new AssertionError("Hosted voice browser failed: " + diagnostics);
                }
                stopLauncher(launcher);
                launcher = startLauncher(host.classpath(), env, host.log());
                awaitReady(launcher, host.port(), host.log());
                auth.selectWorkspaceContext(host.port(), token);
                var reopened = get(host.port(), host.tenant(), token, "/dev/v1/projects/" + projectId, 200).path("currentRevision");
                assertThat(reopened.path("revisionId").asString()).isEqualTo(placedRevision);
                assertThat(reopened.path("timelines").get(0).path("graph").path("clips").toString()).contains(artifactId, version);
                assertThat(sha256(s3Bytes(LOCALSTACK, host.bucket(), storedArtifact(POSTGRES, host.tenant(), auth.principal(), artifactId))))
                        .isEqualTo(sha);
            }
        } finally {
            if (browser != null && browser.isAlive()) browser.destroyForcibly();
            MediaDevVoiceSynthesisJourneyIT.cleanup(host, launcher, POSTGRES, LOCALSTACK);
        }
    }

    private static tools.jackson.databind.JsonNode readBrowserEvent(BufferedReader output, Path log) throws Exception {
        var read = new FutureTask<String>(output::readLine);
        var thread = new Thread(read, "voice-placement-browser-event");
        thread.setDaemon(true);
        thread.start();
        String line = read.get(240, TimeUnit.SECONDS);
        if (line == null) {
            String checkpoint = Files.readString(log).lines().filter(value -> value.startsWith("VOICE_BROWSER_CHECKPOINT "))
                    .reduce((first, second) -> second).orElse("No browser checkpoint reported");
            throw new AssertionError("Hosted voice placement browser exited: " + checkpoint);
        }
        return JSON.readTree(line);
    }

    @Test
    void authorizedStockVoiceIsPlacedOnTheExactTimelineAndSurvivesRestart() throws Exception {
        var speech = kokoroEnvironment(modelRoot());
        MediaDevVoiceSynthesisJourneyIT.requireRealToolchain(speech);
        var host = MediaDevVoiceSynthesisJourneyIT.host("placement", speech, POSTGRES, LOCALSTACK);
        String run = UUID.randomUUID().toString().replace("-", "");
        Process launcher = null;
        try (var auth = new MediaDevIssuerHeadlessAuthFixture(POSTGRES, host.services().resolve("shared-auth"), run,
                host.tenant(), "placement-owner-" + run, Set.of("media.operation.synthesis.v1",
                        "media.operation-slice.create-project.v1", "media.operation.project-timeline.write.v1",
                        "media.operation.project-timeline.read.v1"))) {
            var env = host.environment();
            auth.configure(env);
            env.put("MEDIA_DEV_SOURCE_RIGHTS_OPERATOR_PERMISSION", "media:source-rights:dev:provision");
            String token = auth.token(List.of("media:artifact:create", "media:artifact:write", "media:artifact:read",
                    "media:project:dev:create", "media:project:dev:write", "media:project:dev:read",
                    "media:source-rights:dev:provision"), 900);
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, host.port(), host.log());
            auth.selectWorkspaceContext(host.port(), token);
            int port = host.port();
            String tenant = host.tenant();
            var synth = post(port, tenant, token, "/dev/v1/speech/syntheses", Map.of("requestId", "voice-" + run,
                    "text", "A lawful stock voice.", "voice", "af_heart", "locale", "en"), 201);
            String artifact = synth.path("artifact").path("artifactId").asString();
            String version = synth.path("artifact").path("artifactVersionId").asString();
            String sha = synth.path("artifact").path("sha256").asString();
            var stored = storedArtifact(POSTGRES, tenant, auth.principal(), artifact);
            assertThat(stored.versionId()).isEqualTo(version);
            byte[] wav = s3Bytes(LOCALSTACK, host.bucket(), stored);
            assertThat(sha256(wav)).isEqualTo(sha);
            var clock = MediaDevPcmClockTestBridge.receipt(tenant, auth.principal(), artifact, version, sha, wav);
            var project = post(port, tenant, token, "/dev/v1/projects", Map.of("selectedAuthorizedWorkspaceId", auth.workspace(),
                    "title", "Stock voice placement", "requestId", "project-" + run), 201);
            String projectId = project.path("project").path("projectId").asString();
            var timeline = post(port, tenant, token, "/dev/v1/projects/" + projectId + "/timelines", Map.of(
                    "expectedHeadRevisionId", project.path("initialRevision").path("revisionId").asString(),
                    "timelineId", "timeline-main", "requestId", "timeline-" + run), 201).path("revision");
            String head = timeline.path("revisionId").asString();
            String semanticVersion = timeline.path("timelines").get(0).path("semanticVersionId").asString();
            long ticks = ticksFor(synth.path("lineage").path("audio").path("durationMillis").asLong());
            var clip = Map.of("clipId", "voice", "sceneId", "scene-main", "trackId", "audio-voice",
                    "source", Map.of("artifactId", artifact, "artifactVersionId", version),
                    "sourceIn", time(0, "SOURCE_PRESENTATION"), "sourceOut", time(ticks, "SOURCE_PRESENTATION"),
                    "storyStart", time(0, "STORY"), "storyDuration", time(ticks, "STORY"));
            var edit = Map.of("expectedHeadRevisionId", head, "requestId", "edit-" + run, "edits", List.of(
                    Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                    Map.of("type", "addTrack", "trackId", "audio-voice", "sceneId", "scene-main", "trackKind", "AUDIO", "order", 0),
                    Map.of("type", "putClip", "clip", clip)));
            String path = "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits";
            var denied = send(port, tenant, token, "POST", path, JSON.writeValueAsString(edit));
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(404);
            // The isolated owner grants only this exact synthetic output's timeline attachment.
            stopLauncher(launcher);
            launcher = null;
            provision(host, token, List.of("apply", "--source-artifact-id", artifact,
                    "--source-version-id", version, "--source-kind", "ORIGINAL_NONHUMAN", "--human-consent-disposition",
                    "NOT_APPLICABLE_HUMAN_CONSENT", "--consent-decision-id", "", "--source-clock-evidence-ref",
                    clock.get("evidenceRef").toString(), "--provenance-ref", "sha256:" + sha,
                    "--operation", "media.operation-slice.attach-source-asset", "--purpose", "media.project.source-asset.attach",
                    "--region", "local", "--provider-retention", "NONE", "--expires-at", Instant.now().plusSeconds(1800).toString(),
                    "--correlation-id", "voice-placement-" + run));
            MediaDevProjectTimelineRestartIT.writeTimelineSourceUsePolicy(host.services().resolve("voice-source-use-policy.json"),
                    env, run, tenant, auth.principal(), auth.workspace(), projectId, head, "timeline-main", semanticVersion,
                    artifact, version, sha, "sha256:" + sha, "attach");
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, port, host.log());
            auth.selectWorkspaceContext(port, token);
            var placed = post(port, tenant, token, path, edit, 201);
            var placedRevision = placed.path("revision");
            String revision = placedRevision.path("revisionId").asString();
            assertThat(revision).isNotBlank().isNotEqualTo(head);
            String placedSemanticVersion = placedRevision.path("timelines").get(0).path("semanticVersionId").asString();
            // Bind the same source policy to the new head so the next request reaches current source rights.
            MediaDevProjectTimelineRestartIT.writeTimelineSourceUsePolicy(host.services().resolve("voice-source-use-policy.json"),
                    env, run, tenant, auth.principal(), auth.workspace(), projectId, revision, "timeline-main",
                    placedSemanticVersion, artifact, version, sha, "sha256:" + sha, "attach-next");
            stopLauncher(launcher);
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, port, host.log());
            auth.selectWorkspaceContext(port, token);
            var reopened = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            assertThat(reopened.path("currentRevision").path("revisionId").asString()).isEqualTo(revision);
            var clips = reopened.path("currentRevision").path("timelines").get(0).path("graph").path("clips");
            assertThat(clips.toString()).contains(artifact, version);
            assertThat(sha256(s3Bytes(LOCALSTACK, host.bucket(), storedArtifact(POSTGRES, tenant, auth.principal(), artifact))))
                    .isEqualTo(sha);

            String revocation = rightsCommand(host, token, List.of("revoke", artifact, version, sha, "voice-revoke-" + run));
            assertThat(revocation).contains("REVOKED", artifact, version, sha);
            var nextClip = Map.of("clipId", "voice-again", "sceneId", "scene-main", "trackId", "audio-voice",
                    "source", Map.of("artifactId", artifact, "artifactVersionId", version),
                    "sourceIn", time(0, "SOURCE_PRESENTATION"), "sourceOut", time(ticks, "SOURCE_PRESENTATION"),
                    "storyStart", time(ticks, "STORY"), "storyDuration", time(ticks, "STORY"));
            var nextEdit = Map.of("expectedHeadRevisionId", revision, "requestId", "edit-revoked-" + run,
                    "edits", List.of(Map.of("type", "putClip", "clip", nextClip)));
            var refused = send(port, tenant, token, "POST", path, JSON.writeValueAsString(nextEdit));
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(404);
            assertThat(JSON.readTree(refused.body()).path("error").path("code").asString())
                    .isEqualTo("SOURCE_VERSION_NOT_FOUND");
            var afterRevocation = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            assertThat(afterRevocation.path("currentRevision").path("revisionId").asString()).isEqualTo(revision);
            stopLauncher(launcher);
            launcher = startLauncher(host.classpath(), env, host.log());
            awaitReady(launcher, port, host.log());
            auth.selectWorkspaceContext(port, token);
            var durable = get(port, tenant, token, "/dev/v1/projects/" + projectId, 200);
            assertThat(durable.path("currentRevision").path("revisionId").asString()).isEqualTo(revision);
            assertThat(durable.path("currentRevision").path("timelines").get(0).path("graph").path("clips").toString())
                    .contains(artifact, version).doesNotContain("voice-again");
            assertThat(sha256(s3Bytes(LOCALSTACK, host.bucket(), storedArtifact(POSTGRES, tenant, auth.principal(), artifact))))
                    .isEqualTo(sha);
        } finally {
            MediaDevVoiceSynthesisJourneyIT.cleanup(host, launcher, POSTGRES, LOCALSTACK);
        }
    }

    private static void provision(MediaDevVoiceSynthesisJourneyIT.Host host, String token, List<String> options) throws Exception {
        assertThat(rightsCommand(host, token, options)).contains("APPLIED");
    }

    private static String rightsCommand(MediaDevVoiceSynthesisJourneyIT.Host host, String token, List<String> options) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", host.classpath(), "com.ghatana.media.launcher.MediaDevSourceRightsProvisioningIntegrationHarness"));
        command.addAll(options);
        Path output = Files.createTempFile(host.services(), "voice-rights-", ".log");
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().putAll(host.environment());
        var process = builder.start();
        try (var input = process.getOutputStream()) { input.write((token + "\n").getBytes(StandardCharsets.UTF_8)); }
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("source owner provisioning timed out");
        }
        String result = Files.readString(output);
        assertThat(process.exitValue()).as(result).isZero();
        return result;
    }
}
