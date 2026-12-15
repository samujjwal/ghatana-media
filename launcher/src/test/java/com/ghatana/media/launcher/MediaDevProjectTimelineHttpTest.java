package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.InMemoryProjectTimelineStore;
import com.ghatana.media.production.timeline.StoryboardSceneGraphResolver;
import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.production.timeline.ProjectTimelineEngine;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Created;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectTimelineStore;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListQuery;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListResult;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevProjectTimelineHttpTest {
    private static final String TENANT = "tenant-local";
    private static final String PRINCIPAL = "principal-local";
    private static final String SECRET = "test-only-dev-project-secret-at-least-32-bytes";
    private static final String ISSUER = "urn:ghatana:media:dev-only";
    private static final String AUDIENCE = "ghatana-media-dev";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-09T20:00:00Z"), java.time.ZoneOffset.UTC);
    private static final Set<String> PROJECT_PERMISSIONS = Set.of(
            "media:project:dev:create", "media:project:dev:read", "media:project:dev:write");
    private static final Set<String> ARTIFACT_CREATE_PERMISSION = Set.of("media:artifact:create");
    private static final Set<String> JOB_CANCEL_PERMISSION = Set.of("media:job:cancel");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();

    @Test
    void projectListIsExactOwnerScopedPassiveMetadataAndRejectsMalformedOrForeignScope() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-list-http-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            Map<String, Object> context = read(send(base, "GET", "/dev/v1/context", null,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body());
            String workspaceId = (String) context.get("selectedAuthorizedWorkspaceId");
            for (int index = 0; index < 2; index++) {
                HttpResponse<String> created = send(base, "POST", "/dev/v1/projects", JSON.writeValueAsString(Map.of(
                        "selectedAuthorizedWorkspaceId", workspaceId,
                        "title", "List project " + index,
                        "requestId", "list-project-create-" + index)), PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
                assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            }

            HttpResponse<String> observed = send(base, "GET", "/dev/v1/projects?workspaceId=" + workspaceId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(observed.statusCode()).as(observed.body()).isEqualTo(200);
            Map<String, Object> page = read(observed.body());
            assertThat(page.keySet()).containsExactlyInAnyOrder("operationRef", "outcome", "tenantId", "principalId",
                    "workspaceId", "queryFingerprint", "snapshotRef", "observedAt", "records", "nextPageToken");
            assertThat(page).containsEntry("operationRef", "media.operation-slice.list-projects")
                    .containsEntry("outcome", "OBSERVED").containsEntry("tenantId", TENANT)
                    .containsEntry("principalId", PRINCIPAL).containsEntry("workspaceId", workspaceId);
            List<?> rows = (List<?>) page.get("records");
            assertThat(rows).hasSize(2);
            for (Object row : rows) {
                assertThat(object(row).keySet()).containsExactlyInAnyOrder(
                        "projectId", "workspaceId", "title", "projectState", "headRevisionId");
            }
            assertThat(observed.body()).doesNotContain("timelines", "content", "artifactBytes");

            HttpResponse<String> duplicate = send(base, "GET", "/dev/v1/projects?workspaceId=" + workspaceId
                    + "&workspaceId=" + workspaceId, null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(duplicate.statusCode()).isEqualTo(400);
            assertThat(duplicate.body()).contains("INVALID_REQUEST").doesNotContain(workspaceId);
            HttpResponse<String> trustedOverride = send(base, "GET", "/dev/v1/projects?workspaceId=" + workspaceId
                    + "&tenantId=tenant-other", null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(trustedOverride.statusCode()).isEqualTo(400);
            assertThat(trustedOverride.body()).contains("INVALID_REQUEST").doesNotContain("tenant-other");

            HttpResponse<String> invalidCursor = send(base, "GET", "/dev/v1/projects?workspaceId=" + workspaceId
                    + "&pageToken=tampered-token", null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(invalidCursor.statusCode()).isEqualTo(200);
            assertThat(read(invalidCursor.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operationRef", "media.operation-slice.list-projects",
                    "outcome", "UNKNOWN_OBSERVATION", "reason", "PAGE_TOKEN_INVALID"));

            HttpResponse<String> unauthorizedWorkspace = send(base, "GET",
                    "/dev/v1/projects?workspaceId=workspace-other", null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(read(unauthorizedWorkspace.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operationRef", "media.operation-slice.list-projects",
                    "outcome", "UNKNOWN_OBSERVATION", "reason", "AUTHORITY_UNAVAILABLE"));
            HttpResponse<String> foreignOwner = send(base, "GET", "/dev/v1/projects?workspaceId=" + workspaceId,
                    null, "principal-other", TENANT, PROJECT_PERMISSIONS, true);
            assertThat(read(foreignOwner.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operationRef", "media.operation-slice.list-projects",
                    "outcome", "UNKNOWN_OBSERVATION", "reason", "AUTHORITY_UNAVAILABLE"));
            HttpResponse<String> foreignTenant = send(base, "GET", "/dev/v1/projects?workspaceId=" + workspaceId,
                    null, PRINCIPAL, "tenant-other", PROJECT_PERMISSIONS, true);
            assertThat(read(foreignTenant.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "operationRef", "media.operation-slice.list-projects",
                    "outcome", "UNKNOWN_OBSERVATION", "reason", "AUTHORITY_UNAVAILABLE"));
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void projectSourceArtifactMetadataRequiresProjectAndArtifactReadAndReturnsBoundedExactVersion() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-source-metadata-http-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Source metadata project");
            String foreignProjectId = createProject(base, "principal-other", TENANT, PROJECT_PERMISSIONS,
                    "Foreign source metadata project");

            byte[] sourceBytes = "source-content-not-to-be-returned".getBytes(StandardCharsets.UTF_8);
            Map<String, Object> uploaded = registerFixtureArtifact(mediaRuntime, projectRuntime,
                    PRINCIPAL, TENANT, sourceBytes, "project-source-metadata-own");
            String artifactId = (String) uploaded.get("artifactId");
            var expectedArtifact = mediaRuntime.artifact(TENANT, PRINCIPAL, artifactId).orElseThrow();

            Set<String> projectAndArtifactRead = Set.of(
                    "media:project:dev:create", "media:project:dev:read", "media:project:dev:write",
                    "media:artifact:read");
            String path = "/dev/v1/projects/" + projectId + "/source-artifacts/" + artifactId + "/metadata";
            HttpResponse<String> observed = send(base, "GET", path, null,
                    PRINCIPAL, TENANT, projectAndArtifactRead, true);
            assertThat(observed.statusCode()).as(observed.body()).isEqualTo(200);
            Map<String, Object> response = read(observed.body());
            assertThat(response.keySet()).containsExactlyInAnyOrder(
                    "projectId", "artifactId", "artifactVersionId", "fileName", "contentType",
                    "sizeBytes", "sha256", "observedAt", "scope");
            assertThat(response).containsEntry("projectId", projectId)
                    .containsEntry("artifactId", artifactId)
                    .containsEntry("artifactVersionId", expectedArtifact.versionId())
                    .containsEntry("fileName", expectedArtifact.fileName())
                    .containsEntry("contentType", expectedArtifact.contentType())
                    .containsEntry("sha256", expectedArtifact.sha256())
                    .containsEntry("scope", "DEV_ONLY");
            assertThat(((Number) response.get("sizeBytes")).longValue()).isEqualTo(expectedArtifact.sizeBytes());
            assertThat(java.time.Instant.parse((String) response.get("observedAt"))).isNotNull();
            assertThat(response.get("artifactVersionId")).isNotEqualTo("sha256:" + response.get("sha256"));
            assertThat(observed.body()).doesNotContain(
                    "tenantId", "principalId", "objectReference", "metadata", "rights", "consent",
                    "source-content-not-to-be-returned");

            HttpResponse<String> missingArtifactRead = send(base, "GET", path, null,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(missingArtifactRead.statusCode()).isEqualTo(403);
            assertThat(missingArtifactRead.body()).contains("ARTIFACT_READ_PERMISSION_REQUIRED");

            HttpResponse<String> missingProjectRead = send(base, "GET", path, null,
                    PRINCIPAL, TENANT, Set.of("media:artifact:read"), true);
            assertThat(missingProjectRead.statusCode()).isEqualTo(403);

            String foreignProjectPath = "/dev/v1/projects/" + foreignProjectId
                    + "/source-artifacts/" + artifactId + "/metadata";
            HttpResponse<String> rejectedQuery = send(base, "GET", foreignProjectPath + "?latest=true", null,
                    PRINCIPAL, TENANT, projectAndArtifactRead, true);
            assertThat(rejectedQuery.statusCode()).as(rejectedQuery.body()).isEqualTo(400);
            assertThat(rejectedQuery.body()).contains("INVALID_REQUEST")
                    .doesNotContain(foreignProjectId, artifactId, "INTERNAL_ERROR",
                            expectedArtifact.versionId(), expectedArtifact.sha256(),
                            "objectReference", "source-content-not-to-be-returned");

            HttpResponse<String> foreignProject = send(base, "GET",
                    foreignProjectPath,
                    null, PRINCIPAL, TENANT, projectAndArtifactRead, true);
            assertThat(foreignProject.statusCode()).isEqualTo(404);
            assertThat(foreignProject.body()).doesNotContain(foreignProjectId, artifactId);

            Map<String, Object> foreignArtifact = registerFixtureArtifact(mediaRuntime, projectRuntime,
                    "principal-other", TENANT, sourceBytes, "project-source-metadata-foreign");
            HttpResponse<String> foreignArtifactResponse = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/source-artifacts/"
                            + foreignArtifact.get("artifactId") + "/metadata",
                    null, PRINCIPAL, TENANT, projectAndArtifactRead, true);
            assertThat(foreignArtifactResponse.statusCode()).isEqualTo(404);
            assertThat(foreignArtifactResponse.body()).doesNotContain((String) foreignArtifact.get("artifactId"));
        } finally {
            server.stop(0);
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void storyboardSceneGraphReadEnforcesExactRequestPermissionsAndArtifactMetadataCurrentness() throws Exception {
        Path root = Files.createTempDirectory("media-dev-storyboard-scene-graph-http-");
        MediaRuntime mediaRuntime = runtime(root);
        InMemoryManagedStore store = new InMemoryManagedStore();
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            Set<String> projectPermissions = Set.of(
                    "media:project:dev:create", "media:project:dev:read", "media:project:dev:write");
            String projectId = createProject(base, PRINCIPAL, TENANT, projectPermissions,
                    "SceneGraph metadata project");
            Map<String, Object> projectView = read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, projectPermissions, true).body());
            String initialRevisionId = (String) object(projectView.get("currentRevision")).get("revisionId");
            HttpResponse<String> timelineCreated = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-scenegraph", "requestId", "scenegraph-timeline-create")),
                    PRINCIPAL, TENANT, projectPermissions, true);
            assertThat(timelineCreated.statusCode()).as(timelineCreated.body()).isEqualTo(201);
            Map<String, Object> revision = object(read(timelineCreated.body()).get("revision"));
            String revisionId = (String) revision.get("revisionId");
            Map<String, Object> timeline = object(((List<?>) revision.get("timelines")).getFirst());
            String timelineId = (String) object(timeline.get("graph")).get("timelineId");
            String timelineVersion = (String) timeline.get("semanticVersionId");

            String route = "/dev/v1/projects/" + projectId + "/storyboard-scene-graphs/resolve";
            Map<String, Object> request = Map.of(
                    "scenePlanRef", Map.of("projectId", projectId, "scenePlanId", "plan-scenegraph", "semanticVersion", "v1"),
                    "projectRevisionRef", Map.of("projectId", projectId, "revisionId", revisionId),
                    "timelineRef", Map.of("projectId", projectId, "timelineId", timelineId,
                            "semanticVersionId", timelineVersion),
                    "sceneRefs", List.of(Map.of("projectId", projectId, "sceneGraphId", "graph-scene-1",
                            "semanticVersion", "graph-v1")));
            String body = JSON.writeValueAsString(request);

            HttpResponse<String> missingArtifactRead = send(base, "POST", route, body,
                    PRINCIPAL, TENANT, projectPermissions, true);
            assertThat(missingArtifactRead.statusCode()).isEqualTo(403);
            assertThat(missingArtifactRead.body()).contains("ACCESS_DENIED");
            HttpResponse<String> missingProjectRead = send(base, "POST", route, body, PRINCIPAL, TENANT,
                    Set.of("media:artifact:read"), true);
            assertThat(missingProjectRead.statusCode()).isEqualTo(403);
            assertThat(missingProjectRead.body()).contains("ACCESS_DENIED");
            assertThat(store.sceneGraphResolveCalls()).as("project-read gate must run before the SceneGraph query")
                    .isZero();

            HttpResponse<String> unsupportedQuery = send(base, "POST", route + "?includeContent=true", body,
                    PRINCIPAL, TENANT, Set.of("media:project:dev:read", "media:artifact:read"), true);
            assertThat(unsupportedQuery.statusCode()).isEqualTo(400);
            assertThat(unsupportedQuery.body()).contains("INVALID_REQUEST");
            assertThat(store.sceneGraphResolveCalls()).as("query strings must not reach the SceneGraph query")
                    .isZero();

            Map<String, Object> extraField = new java.util.LinkedHashMap<>(request);
            extraField.put("tenantId", "attacker-tenant");
            HttpResponse<String> invalidRequest = send(base, "POST", route, JSON.writeValueAsString(extraField),
                    PRINCIPAL, TENANT, Set.of("media:project:dev:read", "media:artifact:read"), true);
            assertThat(invalidRequest.statusCode()).isEqualTo(400);
            assertThat(invalidRequest.body()).contains("INVALID_REQUEST").doesNotContain("attacker-tenant");

            byte[] sourceBytes = "exact-artifact-metadata-only".getBytes(StandardCharsets.UTF_8);
            Map<String, Object> uploaded = registerFixtureArtifact(mediaRuntime, projectRuntime,
                    PRINCIPAL, TENANT, sourceBytes, "scenegraph-artifact-upload");
            String artifactId = (String) uploaded.get("artifactId");
            String artifactVersionId = mediaRuntime.artifact(TENANT, PRINCIPAL, artifactId).orElseThrow().versionId();
            store.setSceneGraphArtifact(artifactId, artifactVersionId);

            Set<String> readPermissions = Set.of("media:project:dev:read", "media:artifact:read");
            HttpResponse<String> resolved = send(base, "POST", route, body, PRINCIPAL, TENANT, readPermissions, true);
            assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);
            Map<String, Object> result = read(resolved.body());
            assertThat(result).containsEntry("resolution", "RESOLVED_EXACT")
                    .containsEntry("sourceRightsDisposition", "UNKNOWN")
                    .containsEntry("reviewDisposition", "UNKNOWN")
                    .containsEntry("contentBytesReturned", false)
                    .containsEntry("renderAdmission", "NOT_ADMITTED");
            assertThat(object(((List<?>) result.get("sceneGraphs")).getFirst()))
                    .containsKey("contentDigest");
            assertThat(resolved.body()).doesNotContain("objectReference", "exact-artifact-metadata-only");

            store.setSceneGraphArtifact(artifactId, "missing-exact-version");
            HttpResponse<String> staleArtifactVersion = send(base, "POST", route, body,
                    PRINCIPAL, TENANT, readPermissions, true);
            assertThat(staleArtifactVersion.statusCode()).isEqualTo(200);
            assertThat(read(staleArtifactVersion.body())).containsEntry(
                    "resolution", "NOT_FOUND_IN_CALLER_SCOPE").containsEntry("sceneGraphs", List.of());
            assertThat(store.sceneGraphResolveCalls()).isEqualTo(2);
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void storyboardPlanRejectsMismatchedStoryOriginBeforeRightsOrDurableEffects() throws Exception {
        Path root = Files.createTempDirectory("media-dev-storyboard-plan-clock-");
        RecordingTimelineSourceAuthority sourceAuthority = new RecordingTimelineSourceAuthority();
        MediaRuntime mediaRuntime = runtimeWithSourceAuthority(root, sourceAuthority);
        InMemoryManagedStore store = new InMemoryManagedStore();
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store, true);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Storyboard clock validation");
            String initialRevision = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId();
            HttpResponse<String> timeline = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevision,
                            "timelineId", "storyboard-timeline", "requestId", "storyboard-timeline-create")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(timeline.statusCode()).as(timeline.body()).isEqualTo(201);
            Map<String, Object> timelineRevision = object(read(timeline.body()).get("revision"));
            String revisionId = (String) timelineRevision.get("revisionId");
            Map<String, Object> timelineView = object(((List<?>) timelineRevision.get("timelines")).getFirst());
            Map<String, Object> timelineGraph = object(timelineView.get("graph"));
            String timelineId = (String) timelineGraph.get("timelineId");
            String timelineVersion = (String) timelineView.get("semanticVersionId");

            Map<String, Object> planRef = Map.of("objectType", "media.domain.scene-plan", "identity", Map.of(
                    "tenantId", TENANT, "projectId", projectId, "scenePlanId", "clock-plan", "semanticVersion", "v1"));
            Map<String, Object> revisionRef = Map.of("objectType", "media.domain.project-revision", "identity", Map.of(
                    "tenantId", TENANT, "projectId", projectId, "revisionId", revisionId));
            Map<String, Object> timelineRef = Map.of("objectType", "media.domain.timeline", "identity", Map.of(
                    "tenantId", TENANT, "projectId", projectId, "timelineId", timelineId, "semanticVersionId", timelineVersion));
            Map<String, Object> graphRef = Map.of("objectType", "media.domain.scene-graph", "identity", Map.of(
                    "tenantId", TENANT, "projectId", projectId, "sceneGraphId", "graph-1", "semanticVersion", "graph-v1"));
            Map<String, Object> sourceRef = Map.of("objectType", "media.domain.artifact-version", "identity", Map.of(
                    "tenantId", TENANT, "artifactId", "exact-source", "versionId", "owner-version-1"));
            Map<String, Object> timebase = Map.of("clockKind", "story", "clockId", "story-clock", "streamId", "story-stream",
                    "originRef", "story-origin", "secondsPerTick", Map.of("numerator", "1", "denominator", "24"),
                    "originTicks", "0", "unit", "tick");
            Map<String, Object> start = Map.of("clockKind", "story", "clockId", "story-clock", "streamId", "story-stream",
                    "originRef", "story-origin", "ticks", "0", "secondsPerTick", Map.of("numerator", "1", "denominator", "24"));
            Map<String, Object> mismatchedEnd = Map.of("clockKind", "story", "clockId", "story-clock", "streamId", "story-stream",
                    "originRef", "another-origin", "ticks", "24", "secondsPerTick", Map.of("numerator", "1", "denominator", "24"));
            Map<String, Object> interval = Map.of("start", start, "end", mismatchedEnd);
            Map<String, Object> brief = Map.of("briefId", "brief-1", "semanticVersion", "brief-v1", "purpose", "storyboard",
                    "narrative", "Owner authored narrative.", "exactReferences", List.of(sourceRef));
            Map<String, Object> shot = Map.of("shotId", "shot-1", "order", 0, "intent", "Opening shot",
                    "sourceVersionRefs", List.of(sourceRef), "interval", interval);
            Map<String, Object> scene = Map.of("sceneId", "scene-1", "order", 0, "intent", "Opening scene",
                    "sourceVersionRefs", List.of(sourceRef), "interval", interval, "continuity", "needs-review",
                    "shots", List.of(shot));
            Map<String, Object> authoredDraft = Map.of("projectRevisionRef", revisionRef, "storyTimebase", timebase,
                    "brief", brief, "scenes", List.of(scene), "transitionSpecs", List.of());
            Map<String, Object> payload = Map.of("scenePlanRef", planRef, "sceneRefs", List.of(graphRef),
                    "timelineRef", timelineRef, "authoredDraft", authoredDraft);
            Map<String, Object> effect = Map.of("operationRef", "media.operation.action.save-storyboard-revision",
                    "actionRef", "media.action.save-storyboard-revision", "requestId", "storyboard-clock-invalid",
                    "exactTarget", planRef, "expectedParentOrRevision", revisionRef, "payload", payload);
            String effectDigest = "sha256:" + MediaDevProjectRenderRuntime.sha256Hex(
                    com.ghatana.media.runtime.MediaJobRequestFingerprint.canonicalJson(effect));
            Map<String, Object> command = new java.util.LinkedHashMap<>(effect);
            command.put("explicitConfirmation", Map.of("confirmed", true, "targetRef", planRef, "effectDigest", effectDigest));

            Set<String> permissions = new java.util.HashSet<>(PROJECT_PERMISSIONS);
            permissions.add("media:artifact:read");
            String path = "/dev/v1/projects/" + projectId + "/storyboard-plans";
            HttpResponse<String> rejected = send(base, "POST", path, JSON.writeValueAsString(command),
                    PRINCIPAL, TENANT, permissions, true);
            assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(400);
            assertThat(rejected.body()).contains("INVALID_REQUEST").doesNotContain("another-origin");
            assertThat(sourceAuthority.resolveCalls()).isZero();
            assertThat(sourceAuthority.revalidateCalls()).isZero();
            assertThat(projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId()).isEqualTo(revisionId);
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void localJobCancellationIsSignedScopedReplaySafeAndSeparateFromCanonicalRoutes() throws Exception {
        Path root = Files.createTempDirectory("media-dev-job-cancel-http-");
        AtomicInteger cancellationCalls = new AtomicInteger();
        AtomicInteger cooperativeSignals = new AtomicInteger();
        MediaRuntime mediaRuntime = runtime(root, new CancellationProvider(cancellationCalls, cooperativeSignals));
        HttpServer server = server(mediaRuntime, null);
        try {
            byte[] source = "dev-cancellation-route".getBytes(StandardCharsets.UTF_8);
            String sha256 = java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(source));
            var upload = mediaRuntime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "source.bin",
                    "application/octet-stream", source.length, sha256, "INTERNAL", Duration.ofMinutes(1), Map.of()),
                    "dev-cancel-route-upload");
            mediaRuntime.appendChunk(TENANT, PRINCIPAL, upload.uploadId(), 0, source);
            var artifact = mediaRuntime.completeUpload(TENANT, PRINCIPAL, upload.uploadId());
            var job = mediaRuntime.submit(new ProcessingJobRequest(
                    "dev-cancel-route-submit", TENANT, PRINCIPAL, "dev-cancel-route-correlation",
                    artifact.artifactId(), JobType.TRANSCODE, "dev-project-http-no-effect", Map.of()));
            awaitRunning(mediaRuntime, job.jobId());
            String request = JSON.writeValueAsString(Map.of("requestId", "dev-cancel-route-1"));

            HttpResponse<String> first = send(base(server), "POST", "/dev/v1/jobs/" + job.jobId() + "/cancel",
                    request, PRINCIPAL, TENANT, JOB_CANCEL_PERMISSION, true);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
            Map<String, Object> firstResult = read(first.body());
            assertThat(firstResult).containsEntry("schemaVersion", "media.dev.job-cancellation-result.v1")
                    .containsEntry("scope", "DEV_ONLY")
                    .containsEntry("requestId", "dev-cancel-route-1")
                    .containsEntry("outcome", "REQUESTED_UNCONFIRMED").containsEntry("replayed", false);
            Map<String, Object> cancellationJob = object(firstResult.get("job"));
            Map<String, Object> cancellationRecord = object(object(cancellationJob.get("result"))
                    .get("devOnlyCancellation"));
            assertThat(cancellationRecord).containsEntry("providerOutcome", "UNSUPPORTED")
                    .containsEntry("runtimeCancellationSignal", true);

            HttpResponse<String> replay = send(base(server), "POST", "/dev/v1/jobs/" + job.jobId() + "/cancel",
                    request, PRINCIPAL, TENANT, JOB_CANCEL_PERMISSION, true);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body()).get("replayed")).isEqualTo(true);
            assertThat(cancellationCalls).hasValue(1);
            assertThat(cooperativeSignals).hasValue(1);

            HttpResponse<String> missingPermission = send(base(server), "POST",
                    "/dev/v1/jobs/" + job.jobId() + "/cancel", request, PRINCIPAL, TENANT,
                    ARTIFACT_CREATE_PERMISSION, true);
            assertThat(missingPermission.statusCode()).isEqualTo(403);
            assertThat(MediaRouteManifest.isKnownPath("/dev/v1/jobs/{jobId}/cancel")).isFalse();
            assertThat(MediaRouteManifest.isKnownPath("/api/v1/jobs/{jobId}/cancel")).isTrue();
        } finally {
            server.stop(0);
            mediaRuntime.close();
        }
    }

    @Test
    void createProjectReplayRejectsCoercedRequestIdentity() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-create-input-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(mediaRuntime, projects);
        try {
            String base = base(server);
            String workspace = projects.workspaceId(TENANT, PRINCIPAL);
            String route = "/dev/v1/projects";
            Map<String, Object> exact = Map.of("selectedAuthorizedWorkspaceId", workspace,
                    "title", "Local edit", "requestId", "101");
            var first = send(base, "POST", route, JSON.writeValueAsString(exact),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
            String projectId = (String) object(read(first.body()).get("project")).get("projectId");

            var coerced = send(base, "POST", route, JSON.writeValueAsString(Map.of(
                    "selectedAuthorizedWorkspaceId", workspace, "title", "Local edit", "requestId", 101)),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(coerced.statusCode()).as(coerced.body()).isEqualTo(400);
            assertThat(coerced.body()).doesNotContain(projectId);
            var replay = send(base, "POST", route, JSON.writeValueAsString(exact),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(object(read(replay.body()).get("project")).get("projectId")).isEqualTo(projectId);
        } finally {
            server.stop(0);
            projects.close();
            mediaRuntime.close();
        }
    }

    @Test
    void devHostCreatesAndReopensProjectTimelineWithOwnerAndRevisionBoundaries() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-http-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            HttpResponse<String> context = send(base, "GET", "/dev/v1/context", null, PRINCIPAL,
                    TENANT, PROJECT_PERMISSIONS, true);
            assertThat(context.statusCode()).isEqualTo(200);
            assertThat(context.body()).contains("DEV_ONLY", "synthetic-local-owner-scope");
            Map<String, Object> contextBody = read(context.body());
            String workspaceId = (String) contextBody.get("selectedAuthorizedWorkspaceId");

            String createBody = JSON.writeValueAsString(Map.of(
                    "selectedAuthorizedWorkspaceId", workspaceId,
                    "title", "Local edit",
                    "requestId", "create-local-1"));
            HttpResponse<String> created = send(base, "POST", "/dev/v1/projects", createBody,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(created.statusCode()).isEqualTo(201);
            Map<String, Object> createdBody = read(created.body());
            Map<String, Object> project = object(createdBody.get("project"));
            Map<String, Object> initial = object(createdBody.get("initialRevision"));
            String projectId = (String) project.get("projectId");
            String initialRevisionId = (String) initial.get("revisionId");
            assertThat(initial.get("timelines")).isEqualTo(List.of());
            assertThat(project.get("workspaceId")).isEqualTo(workspaceId);
            assertThat(createdBody.get("scope")).isEqualTo("DEV_ONLY");

            HttpResponse<String> replay = send(base, "POST", "/dev/v1/projects", createBody,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(read(replay.body()).get("createdNow")).isEqualTo(false);
            assertThat(object(read(replay.body()).get("project")).get("projectId")).isEqualTo(projectId);

            String timelineBody = JSON.writeValueAsString(Map.of(
                    "expectedHeadRevisionId", initialRevisionId,
                    "timelineId", "timeline-main",
                    "requestId", "timeline-create-main"));
            HttpResponse<String> timeline = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    timelineBody, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(timeline.statusCode()).isEqualTo(201);
            Map<String, Object> timelineRevision = object(read(timeline.body()).get("revision"));
            String currentRevisionId = (String) timelineRevision.get("revisionId");
            assertThat(timelineRevision.get("parentRevisionId")).isEqualTo(initialRevisionId);
            assertThat(timelineRevision.get("timelines").toString()).contains("timeline-main");
            String timelineRevisionId = currentRevisionId;

            String editBody = JSON.writeValueAsString(Map.of(
                    "expectedHeadRevisionId", currentRevisionId,
                    "requestId", "timeline-edit-main",
                    "edits", List.of(
                            Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                            Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                                    "trackKind", "VIDEO", "order", 0))));
            HttpResponse<String> edited = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits", editBody,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(edited.statusCode()).isEqualTo(201);
            Map<String, Object> editedRevision = object(read(edited.body()).get("revision"));
            String editedRevisionId = (String) editedRevision.get("revisionId");
            assertThat(editedRevision.get("parentRevisionId")).isEqualTo(currentRevisionId);
            assertThat(editedRevision.get("timelines").toString()).contains("scene-main", "video-main", "VIDEO");
            currentRevisionId = editedRevisionId;

            HttpResponse<String> timelineReplay = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    timelineBody, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(timelineReplay.statusCode()).isEqualTo(201);
            assertThat(object(read(timelineReplay.body()).get("revision")).get("revisionId")).isEqualTo(timelineRevisionId);
            HttpResponse<String> editReplay = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits", editBody,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(editReplay.statusCode()).isEqualTo(201);
            assertThat(object(read(editReplay.body()).get("revision")).get("revisionId")).isEqualTo(editedRevisionId);
            HttpResponse<String> reboundRequest = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", timelineRevisionId,
                            "requestId", "timeline-edit-main",
                            "edits", List.of(Map.of("type", "addScene", "sceneId", "different-scene", "order", 1)))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(reboundRequest.statusCode()).isEqualTo(409);
            assertThat(reboundRequest.body()).contains("IDEMPOTENCY_CONFLICT");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(editedRevisionId);

            HttpResponse<String> reopened = send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(reopened.statusCode()).isEqualTo(200);
            assertThat(object(read(reopened.body()).get("currentRevision")).get("revisionId"))
                    .isEqualTo(currentRevisionId);
            HttpResponse<String> exactRevision = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + initialRevisionId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(exactRevision.statusCode()).isEqualTo(200);
            assertThat(object(read(exactRevision.body()).get("revision")).get("timelines")).isEqualTo(List.of());

            assertThat(object(read(timeline.body()).get("revision")).get("timelines").toString())
                    .doesNotContain("scene-main", "video-main");

            HttpResponse<String> staleEdit = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "requestId", "timeline-edit-stale",
                            "edits", List.of(Map.of("type", "addScene", "sceneId", "scene-stale", "order", 1)))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(staleEdit.statusCode()).isEqualTo(409);
            assertThat(staleEdit.body()).contains("REVISION_CONFLICT", currentRevisionId);

            HttpResponse<String> malformedEdit = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "requestId", "timeline-edit-detached-track",
                            "edits", List.of(Map.of("type", "addTrack", "trackId", "detached-track",
                                    "sceneId", "missing-scene", "trackKind", "VIDEO", "order", 0)))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(malformedEdit.statusCode()).isEqualTo(400);
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(currentRevisionId);

            HttpResponse<String> blockedSceneRemoval = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "requestId", "timeline-edit-blocked-scene-remove",
                            "edits", List.of(Map.of("type", "removeScene", "sceneId", "scene-main")))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(blockedSceneRemoval.statusCode()).isEqualTo(400);
            assertThat(blockedSceneRemoval.body()).contains("INVALID_REQUEST");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(currentRevisionId);

            HttpResponse<String> removeTrack = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "requestId", "timeline-edit-remove-track",
                            "edits", List.of(Map.of("type", "removeTrack", "trackId", "video-main")))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(removeTrack.statusCode()).isEqualTo(201);
            Map<String, Object> trackRemovedRevision = object(read(removeTrack.body()).get("revision"));
            String trackRemovedRevisionId = (String) trackRemovedRevision.get("revisionId");
            assertThat(trackRemovedRevision.get("parentRevisionId")).isEqualTo(currentRevisionId);
            assertThat(trackRemovedRevision.get("timelines").toString()).contains("scene-main")
                    .doesNotContain("video-main");
            currentRevisionId = trackRemovedRevisionId;

            HttpResponse<String> removeScene = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "requestId", "timeline-edit-remove-scene",
                            "edits", List.of(Map.of("type", "removeScene", "sceneId", "scene-main")))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(removeScene.statusCode()).isEqualTo(201);
            Map<String, Object> sceneRemovedRevision = object(read(removeScene.body()).get("revision"));
            String sceneRemovedRevisionId = (String) sceneRemovedRevision.get("revisionId");
            assertThat(sceneRemovedRevision.get("parentRevisionId")).isEqualTo(currentRevisionId);
            assertThat(sceneRemovedRevision.get("timelines").toString()).contains("timeline-main")
                    .doesNotContain("scene-main", "video-main");
            currentRevisionId = sceneRemovedRevisionId;

            HttpResponse<String> undoSceneRemoval = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", trackRemovedRevisionId, "requestId", "timeline-restore-undo-scene")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(undoSceneRemoval.statusCode()).isEqualTo(201);
            Map<String, Object> undoSceneRevision = object(read(undoSceneRemoval.body()).get("revision"));
            String undoSceneRevisionId = (String) undoSceneRevision.get("revisionId");
            assertThat(undoSceneRevision.get("parentRevisionId")).isEqualTo(currentRevisionId);
            assertThat(undoSceneRevisionId).isNotEqualTo(trackRemovedRevisionId);
            assertThat(undoSceneRevision.get("timelines").toString()).contains("scene-main")
                    .doesNotContain("video-main");
            currentRevisionId = undoSceneRevisionId;

            HttpResponse<String> undoTrackRemoval = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", editedRevisionId, "requestId", "timeline-restore-undo-track")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(undoTrackRemoval.statusCode()).isEqualTo(201);
            Map<String, Object> undoTrackRevision = object(read(undoTrackRemoval.body()).get("revision"));
            String undoTrackRevisionId = (String) undoTrackRevision.get("revisionId");
            assertThat(undoTrackRevision.get("parentRevisionId")).isEqualTo(currentRevisionId);
            assertThat(undoTrackRevisionId).isNotEqualTo(editedRevisionId);
            assertThat(undoTrackRevision.get("timelines").toString()).contains("scene-main", "video-main", "VIDEO");
            currentRevisionId = undoTrackRevisionId;

            HttpResponse<String> redoTrackRemoval = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", trackRemovedRevisionId, "requestId", "timeline-restore-redo-track")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(redoTrackRemoval.statusCode()).isEqualTo(201);
            Map<String, Object> redoTrackRevision = object(read(redoTrackRemoval.body()).get("revision"));
            String redoTrackRevisionId = (String) redoTrackRevision.get("revisionId");
            assertThat(redoTrackRevision.get("parentRevisionId")).isEqualTo(currentRevisionId);
            assertThat(redoTrackRevision.get("timelines").toString()).contains("scene-main")
                    .doesNotContain("video-main");
            currentRevisionId = redoTrackRevisionId;

            HttpResponse<String> redoSceneRemoval = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", sceneRemovedRevisionId, "requestId", "timeline-restore-redo-scene")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(redoSceneRemoval.statusCode()).isEqualTo(201);
            Map<String, Object> redoSceneRevision = object(read(redoSceneRemoval.body()).get("revision"));
            String redoSceneRevisionId = (String) redoSceneRevision.get("revisionId");
            assertThat(redoSceneRevision.get("parentRevisionId")).isEqualTo(currentRevisionId);
            assertThat(redoSceneRevision.get("timelines").toString()).contains("timeline-main")
                    .doesNotContain("scene-main", "video-main");
            currentRevisionId = redoSceneRevisionId;

            HttpResponse<String> exactTrackRemoved = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + trackRemovedRevisionId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(exactTrackRemoved.statusCode()).isEqualTo(200);
            assertThat(object(read(exactTrackRemoved.body()).get("revision")).get("timelines").toString())
                    .contains("scene-main").doesNotContain("video-main");
            HttpResponse<String> exactSceneRemoved = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + sceneRemovedRevisionId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(exactSceneRemoved.statusCode()).isEqualTo(200);
            assertThat(object(read(exactSceneRemoved.body()).get("revision")).get("timelines").toString())
                    .doesNotContain("scene-main", "video-main");
            HttpResponse<String> exactUndoTrack = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + undoTrackRevisionId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(exactUndoTrack.statusCode()).isEqualTo(200);
            assertThat(object(read(exactUndoTrack.body()).get("revision")).get("timelines").toString())
                    .contains("scene-main", "video-main");
            HttpResponse<String> exactRedoScene = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + redoSceneRevisionId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(exactRedoScene.statusCode()).isEqualTo(200);
            assertThat(object(read(exactRedoScene.body()).get("revision")).get("timelines").toString())
                    .doesNotContain("scene-main", "video-main");

            HttpResponse<String> exactBeforeUndo = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + editedRevisionId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(exactBeforeUndo.statusCode()).isEqualTo(200);
            assertThat(object(read(exactBeforeUndo.body()).get("revision")).get("timelines").toString())
                    .contains("scene-main", "video-main");
            HttpResponse<String> staleRestore = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", editedRevisionId,
                            "targetRevisionId", timelineRevision.get("revisionId"), "requestId", "timeline-restore-stale")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(staleRestore.statusCode()).isEqualTo(409);
            assertThat(staleRestore.body()).contains("REVISION_CONFLICT", currentRevisionId);
            HttpResponse<String> missingRestoreTarget = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", "missing-revision", "requestId", "timeline-restore-missing")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(missingRestoreTarget.statusCode()).isEqualTo(404);

            HttpResponse<String> missingWritePermission = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits", editBody,
                    PRINCIPAL, TENANT, Set.of("media:project:dev:read"), true);
            assertThat(missingWritePermission.statusCode()).isEqualTo(403);
            HttpResponse<String> missingRestoreWritePermission = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", editedRevisionId, "requestId", "timeline-restore-denied")),
                    PRINCIPAL, TENANT, Set.of("media:project:dev:read"), true);
            assertThat(missingRestoreWritePermission.statusCode()).isEqualTo(403);

            HttpResponse<String> stale = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-stale", "requestId", "timeline-create-stale")), PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(stale.statusCode()).isEqualTo(409);
            assertThat(stale.body()).contains("REVISION_CONFLICT", currentRevisionId);

            HttpResponse<String> otherOwner = send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, "principal-other", TENANT, PROJECT_PERMISSIONS, true);
            assertThat(otherOwner.statusCode()).isEqualTo(404);
            HttpResponse<String> otherOwnerRestore = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", timelineRevision.get("revisionId"), "requestId", "timeline-restore-other-owner")),
                    "principal-other", TENANT, PROJECT_PERMISSIONS, true);
            assertThat(otherOwnerRestore.statusCode()).isEqualTo(404);
            HttpResponse<String> otherTenant = send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, "tenant-other", PROJECT_PERMISSIONS, true);
            assertThat(otherTenant.statusCode()).isEqualTo(404);
            HttpResponse<String> otherTenantRestore = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", currentRevisionId,
                            "targetRevisionId", timelineRevision.get("revisionId"), "requestId", "timeline-restore-other-tenant")),
                    PRINCIPAL, "tenant-other", PROJECT_PERMISSIONS, true);
            assertThat(otherTenantRestore.statusCode()).isEqualTo(404);

            HttpResponse<String> ordinaryToken = send(base, "GET", "/dev/v1/context",
                    null, PRINCIPAL, TENANT, Set.of("media:project:dev:read"), false);
            assertThat(ordinaryToken.statusCode()).isEqualTo(401);
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void twoAuthenticatedHttpClientsRacingSameHeadCommitExactlyOneRevision() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-http-cas-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            Map<String, Object> context = read(send(base, "GET", "/dev/v1/context", null,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body());
            String workspaceId = (String) context.get("selectedAuthorizedWorkspaceId");
            HttpResponse<String> created = send(base, "POST", "/dev/v1/projects", JSON.writeValueAsString(Map.of(
                    "selectedAuthorizedWorkspaceId", workspaceId,
                    "title", "Concurrent edit",
                    "requestId", "create-concurrent-edit")), PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            Map<String, Object> createdBody = read(created.body());
            String projectId = (String) object(createdBody.get("project")).get("projectId");
            String initialRevisionId = (String) object(createdBody.get("initialRevision")).get("revisionId");
            HttpResponse<String> timeline = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-main", "requestId", "create-concurrent-timeline")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(timeline.statusCode()).as(timeline.body()).isEqualTo(201);
            String expectedHead = (String) object(read(timeline.body()).get("revision")).get("revisionId");
            String editPath = "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits";
            String firstBody = JSON.writeValueAsString(Map.of("expectedHeadRevisionId", expectedHead,
                    "requestId", "concurrent-edit-first",
                    "edits", List.of(Map.of("type", "addScene", "sceneId", "scene-first", "order", 0))));
            String secondBody = JSON.writeValueAsString(Map.of("expectedHeadRevisionId", expectedHead,
                    "requestId", "concurrent-edit-second",
                    "edits", List.of(Map.of("type", "addScene", "sceneId", "scene-second", "order", 1))));

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            CompletableFuture<HttpResponse<String>> firstClient = CompletableFuture.supplyAsync(() -> {
                ready.countDown();
                try {
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("CAS start was not released");
                    return send(base, "POST", editPath, firstBody, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
                } catch (Exception failure) {
                    throw new IllegalStateException("first authenticated HTTP client failed", failure);
                }
            });
            CompletableFuture<HttpResponse<String>> secondClient = CompletableFuture.supplyAsync(() -> {
                ready.countDown();
                try {
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("CAS start was not released");
                    return send(base, "POST", editPath, secondBody, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
                } catch (Exception failure) {
                    throw new IllegalStateException("second authenticated HTTP client failed", failure);
                }
            });
            boolean bothClientsReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertThat(bothClientsReady).isTrue();

            HttpResponse<String> first = firstClient.get(10, TimeUnit.SECONDS);
            HttpResponse<String> second = secondClient.get(10, TimeUnit.SECONDS);
            assertThat(List.of(first.statusCode(), second.statusCode())).containsExactlyInAnyOrder(201, 409);
            HttpResponse<String> winner = first.statusCode() == 201 ? first : second;
            HttpResponse<String> conflict = first.statusCode() == 409 ? first : second;
            String winningScene = first.statusCode() == 201 ? "scene-first" : "scene-second";
            String losingScene = first.statusCode() == 409 ? "scene-first" : "scene-second";
            String winningRevisionId = (String) object(read(winner.body()).get("revision")).get("revisionId");
            assertThat(conflict.body()).contains("REVISION_CONFLICT", winningRevisionId);

            Map<String, Object> current = object(read(send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("currentRevision"));
            assertThat(current.get("revisionId")).isEqualTo(winningRevisionId);
            List<?> timelines = (List<?>) current.get("timelines");
            Map<String, Object> graph = object(object(timelines.getFirst()).get("graph"));
            List<?> scenes = (List<?>) graph.get("scenes");
            assertThat(scenes).extracting(scene -> object(scene).get("sceneId")).containsExactly(winningScene);
            assertThat(scenes).extracting(scene -> object(scene).get("sceneId")).doesNotContain(losingScene);

            Map<String, Object> unchanged = object(read(send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + expectedHead,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("revision"));
            assertThat(unchanged.get("revisionId")).isEqualTo(expectedHead);
            Map<String, Object> unchangedGraph = object(
                    object(((List<?>) unchanged.get("timelines")).getFirst()).get("graph"));
            assertThat(unchangedGraph.get("scenes")).isEqualTo(List.of());
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void exactEditReceiptIsReadOnlyAndOwnerScoped() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-edit-receipt-");
        MediaRuntime mediaRuntime = runtime(root);
        InMemoryManagedStore store = new InMemoryManagedStore();
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store, true);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Edit receipt");
            String initial = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId();
            String timelineBase = projectRuntime.createTimeline(TENANT, PRINCIPAL, projectId,
                    initial, "timeline-main", "create-timeline").revisionId();
            String editPath = "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits";
            String receiptPath = editPath + "/receipt";
            Set<String> readOnly = Set.of("media:project:dev:read");
            String edit = JSON.writeValueAsString(Map.of("expectedHeadRevisionId", timelineBase,
                    "requestId", "request-edit", "edits", List.of(Map.of("type", "addScene", "sceneId", "one", "order", 0))));
            var invalid = send(base, "POST", editPath + "?unexpected=true", edit,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(invalid.statusCode()).as(invalid.body()).isEqualTo(400);
            var unknown = send(base, "POST", receiptPath, edit, PRINCIPAL, TENANT, readOnly, true);
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(200);
            assertThat(read(unknown.body())).isEqualTo(Map.of(
                    "scope", "DEV_ONLY", "requestId", "request-edit", "outcome", "OUTCOME_UNKNOWN"));
            assertThat(projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId()).isEqualTo(timelineBase);

            var committed = send(base, "POST", editPath, edit, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(committed.statusCode()).as(committed.body()).isEqualTo(201);
            String successor = (String) object(read(committed.body()).get("revision")).get("revisionId");
            var receipt = send(base, "POST", receiptPath, edit, PRINCIPAL, TENANT, readOnly, true);
            assertThat(receipt.statusCode()).as(receipt.body()).isEqualTo(200);
            assertThat(read(receipt.body())).isEqualTo(Map.of("scope", "DEV_ONLY", "requestId", "request-edit",
                    "outcome", "APPLIED", "revisionId", successor));

            var conflict = send(base, "POST", receiptPath, edit.replace("\"one\"", "\"two\""),
                    PRINCIPAL, TENANT, readOnly, true);
            assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(200);
            assertThat(read(conflict.body())).isEqualTo(Map.of(
                    "scope", "DEV_ONLY", "requestId", "request-edit", "outcome", "IDEMPOTENCY_CONFLICT"));
            assertThat(send(base, "POST", receiptPath, edit, "other-principal", TENANT, readOnly, true).statusCode())
                    .isEqualTo(404);
            assertThat(send(base, "POST", receiptPath, edit, PRINCIPAL, TENANT, Set.of("media:project:dev:write"), true)
                    .statusCode()).isEqualTo(403);
            assertThat(projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId()).isEqualTo(successor);
            Actor owner = new Actor(TENANT, PRINCIPAL);
            ProjectTimelineEngine ownerEngine = new ProjectTimelineEngine(store);
            var other = ownerEngine.createProject(owner, "another-workspace", "Foreign workspace project",
                    "foreign-workspace-create");
            String otherProjectId = other.project().projectId();
            String otherTimelineBase = ownerEngine.createTimeline(owner, otherProjectId,
                    other.initialRevision().revisionId(), "timeline-main", "foreign-timeline-create").revisionId();
            String otherEditPath = "/dev/v1/projects/" + otherProjectId + "/timelines/timeline-main/edits";
            String otherEdit = edit.replace(timelineBase, otherTimelineBase)
                    .replace("request-edit", "foreign-workspace-edit");
            String otherHead = ownerEngine.edit(owner, otherProjectId, "timeline-main", otherTimelineBase,
                    List.of(new ProjectTimelineEngine.AddScene(new Scene("one", 0))), "foreign-workspace-edit")
                    .revisionId();
            assertThat(send(base, "POST", otherEditPath + "/receipt", otherEdit, PRINCIPAL, TENANT, readOnly, true)
                    .statusCode()).isEqualTo(404);
            var foreignReplay = send(base, "POST", otherEditPath, otherEdit, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(foreignReplay.statusCode()).as(foreignReplay.body()).isEqualTo(404);
            assertThat(foreignReplay.body()).doesNotContain(otherHead);
            String newForeignEdit = otherEdit.replace(otherTimelineBase, otherHead)
                    .replace("foreign-workspace-edit", "foreign-workspace-edit-2").replace("one", "two");
            var foreignWrite = send(base, "POST", otherEditPath, newForeignEdit, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(foreignWrite.statusCode()).as(foreignWrite.body()).isEqualTo(404);
            assertThat(ownerEngine.project(owner, otherProjectId).headRevisionId()).isEqualTo(otherHead);

        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
        }
    }

    @Test
    void exactTimelineCreateReceiptIsReadOnlyAndOwnerScoped() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-timeline-create-receipt-");
        MediaRuntime mediaRuntime = runtime(root);
        InMemoryManagedStore store = new InMemoryManagedStore();
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(store, true);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Timeline create receipt");
            String initial = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId();
            String receiptPath = "/dev/v1/projects/" + projectId + "/timelines/receipt";
            String timelinePath = "/dev/v1/projects/" + projectId + "/timelines";
            Set<String> readOnly = Set.of("media:project:dev:read");
            String request = JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initial,
                    "timelineId", "timeline-main", "requestId", "create-timeline"));

            var unknown = send(base, "POST", receiptPath, request, PRINCIPAL, TENANT, readOnly, true);
            assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(200);
            assertThat(read(unknown.body())).isEqualTo(Map.of("scope", "DEV_ONLY", "requestId", "create-timeline",
                    "outcome", "OUTCOME_UNKNOWN"));
            assertThat(projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId()).isEqualTo(initial);

            var created = send(base, "POST", timelinePath, request, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            String createdRevision = (String) object(read(created.body()).get("revision")).get("revisionId");
            var applied = send(base, "POST", receiptPath, request, PRINCIPAL, TENANT, readOnly, true);
            assertThat(applied.statusCode()).as(applied.body()).isEqualTo(200);
            assertThat(read(applied.body())).isEqualTo(Map.of("scope", "DEV_ONLY", "requestId", "create-timeline",
                    "outcome", "APPLIED", "revisionId", createdRevision));
            assertThat(applied.headers().firstValue("Cache-Control")).contains("no-store");

            var changedRequest = send(base, "POST", receiptPath, request.replace("timeline-main", "timeline-other"),
                    PRINCIPAL, TENANT, readOnly, true);
            assertThat(changedRequest.statusCode()).as(changedRequest.body()).isEqualTo(200);
            assertThat(read(changedRequest.body())).isEqualTo(Map.of("scope", "DEV_ONLY", "requestId", "create-timeline",
                    "outcome", "IDEMPOTENCY_CONFLICT"));
            assertThat(send(base, "POST", receiptPath, request, "other-principal", TENANT, readOnly, true).statusCode())
                    .isEqualTo(404);
            var wrongTenant = send(base, "POST", receiptPath, request, PRINCIPAL, "tenant-other", readOnly, true);
            assertThat(wrongTenant.statusCode()).as(wrongTenant.body()).isEqualTo(404);
            assertThat(wrongTenant.body()).doesNotContain(createdRevision);
            assertThat(send(base, "POST", receiptPath, request, PRINCIPAL, TENANT,
                    Set.of("media:project:dev:write"), true).statusCode()).isEqualTo(403);

            String currentHead = projectRuntime.editTimeline(TENANT, PRINCIPAL, projectId, "timeline-main",
                    createdRevision, List.of(new ProjectTimelineEngine.AddScene(new Scene("scene-one", 0))),
                    "later-timeline-edit").revisionId();
            var historicalReceipt = send(base, "POST", receiptPath, request, PRINCIPAL, TENANT, readOnly, true);
            assertThat(read(historicalReceipt.body())).isEqualTo(Map.of("scope", "DEV_ONLY", "requestId", "create-timeline",
                    "outcome", "APPLIED", "revisionId", createdRevision));
            assertThat(projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId()).isEqualTo(currentHead);
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
        }
    }

    @Test
    void timelineCreateReceiptObservationIsDisabledWithoutExplicitFlag() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-timeline-create-receipt-disabled-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore(), false);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Receipt disabled");
            String initial = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId();
            String request = JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initial,
                    "timelineId", "timeline-main", "requestId", "create-timeline-disabled"));
            var response = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines/receipt", request,
                    PRINCIPAL, TENANT, Set.of("media:project:dev:read"), true);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
            assertThat(projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId()).isEqualTo(initial);
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
        }
    }

    @Test
    void devTimelinePersistsCreditRoleOnlyOnOverlayTracks() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-credit-role-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Credit role");
            String initialRevisionId = (String) object(read(send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("currentRevision")).get("revisionId");
            HttpResponse<String> timeline = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-credit", "requestId", "timeline-credit-create")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(timeline.statusCode()).as(timeline.body()).isEqualTo(201);
            String timelineRevisionId = (String) object(read(timeline.body()).get("revision")).get("revisionId");

            HttpResponse<String> edit = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-credit/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", timelineRevisionId,
                            "requestId", "timeline-credit-tracks",
                            "edits", List.of(
                                    Map.of("type", "addScene", "sceneId", "scene-credit", "order", 0),
                                    Map.of("type", "addTrack", "trackId", "credit-track", "sceneId", "scene-credit",
                                            "trackKind", "OVERLAY", "order", 0, "semanticRole", "CREDIT"),
                                    Map.of("type", "addTrack", "trackId", "generic-overlay", "sceneId", "scene-credit",
                                            "trackKind", "OVERLAY", "order", 1)))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(edit.statusCode()).as(edit.body()).isEqualTo(201);
            Map<String, Object> editRevision = object(read(edit.body()).get("revision"));
            String editRevisionId = (String) editRevision.get("revisionId");
            HttpResponse<String> reopened = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/revisions/" + editRevisionId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(reopened.statusCode()).as(reopened.body()).isEqualTo(200);
            Map<String, Object> graph = object(object(((List<?>) object(read(reopened.body()).get("revision"))
                    .get("timelines")).getFirst()).get("graph"));
            List<?> tracks = (List<?>) graph.get("tracks");
            assertThat(object(tracks.get(0))).containsEntry("kind", "OVERLAY")
                    .containsEntry("semanticRole", "CREDIT");
            assertThat(object(tracks.get(1))).containsEntry("kind", "OVERLAY")
                    .doesNotContainKey("semanticRole");

            String editPath = "/dev/v1/projects/" + projectId + "/timelines/timeline-credit/edits";
            HttpResponse<String> unknownRole = send(base, "POST", editPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", editRevisionId,
                            "requestId", "timeline-credit-unknown-role",
                            "edits", List.of(Map.of("type", "addTrack", "trackId", "unknown-role",
                                    "sceneId", "scene-credit", "trackKind", "OVERLAY", "order", 2,
                                    "semanticRole", "TITLE")))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(unknownRole.statusCode()).isEqualTo(400);
            assertThat(unknownRole.body()).contains("INVALID_REQUEST");

            HttpResponse<String> wrongKind = send(base, "POST", editPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", editRevisionId,
                            "requestId", "timeline-credit-wrong-kind",
                            "edits", List.of(Map.of("type", "addTrack", "trackId", "audio-credit",
                                    "sceneId", "scene-credit", "trackKind", "AUDIO", "order", 2,
                                    "semanticRole", "CREDIT")))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(wrongKind.statusCode()).isEqualTo(400);
            assertThat(wrongKind.body()).contains("INVALID_REQUEST");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(editRevisionId);
        } finally {
            server.stop(0);
            mediaRuntime.close();
        }
    }

    @Test
    void devTimelineSourceUseFailsClosedAndPreservesExactVersionWorkspaceAndRestoreHistory() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-clips-");
        AtomicBoolean workspaceReadUnavailable = new AtomicBoolean();
        MediaRuntime mediaRuntime = runtimeWithWorkspaceReadFailure(root, workspaceReadUnavailable);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore(), true);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String bytes = "clip source fixture";
            byte[] sourceBytes = bytes.getBytes(StandardCharsets.UTF_8);
            Map<String, Object> artifact = registerFixtureArtifact(mediaRuntime, projectRuntime,
                    PRINCIPAL, TENANT, sourceBytes, "clip-source-upload");
            String artifactId = (String) artifact.get("artifactId");
            String artifactVersionId = (String) artifact.get("artifactVersionId");
            HttpResponse<String> noArtifactRead = send(base, "GET", "/api/v1/artifacts/" + artifactId,
                    null, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(noArtifactRead.statusCode()).isEqualTo(403);

            String workspaceId = (String) read(send(base, "GET", "/dev/v1/context", null,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("selectedAuthorizedWorkspaceId");
            HttpResponse<String> created = send(base, "POST", "/dev/v1/projects", JSON.writeValueAsString(Map.of(
                    "selectedAuthorizedWorkspaceId", workspaceId, "title", "Clip test", "requestId", "clip-project-1")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            String projectId = (String) object(read(created.body()).get("project")).get("projectId");
            String revisionId = (String) object(read(created.body()).get("initialRevision")).get("revisionId");
            HttpResponse<String> timeline = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", revisionId, "timelineId", "timeline-main",
                            "requestId", "clip-timeline-create")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            revisionId = (String) object(read(timeline.body()).get("revision")).get("revisionId");
            HttpResponse<String> nodes = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", revisionId, "requestId", "clip-node-create", "edits", List.of(
                            Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                            Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                                    "trackKind", "VIDEO", "order", 0)))), PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(nodes.statusCode()).as(nodes.body()).isEqualTo(201);
            revisionId = (String) object(read(nodes.body()).get("revision")).get("revisionId");

            Map<String, Object> clip = Map.of(
                    "clipId", "clip-main", "sceneId", "scene-main", "trackId", "video-main",
                    "source", Map.of("artifactId", artifactId, "artifactVersionId", artifactVersionId),
                    "sourceIn", Map.of("ticks", "9007199254740993", "rateNumerator", "30000", "rateDenominator", "1001", "clock", "SOURCE_PRESENTATION"),
                    "sourceOut", Map.of("ticks", "9007199254743993", "rateNumerator", "30000", "rateDenominator", "1001", "clock", "SOURCE_PRESENTATION"),
                    "storyStart", Map.of("ticks", "0", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"),
                    "storyDuration", Map.of("ticks", "240", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"));
            String clipEditPath = "/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits";
            HttpResponse<String> noReadPermission = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", revisionId,
                            "requestId", "clip-put-no-permission",
                            "edits", List.of(Map.of("type", "putClip", "clip", clip)))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(noReadPermission.statusCode()).isEqualTo(403);
            assertThat(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true).body()).get("currentRevision").toString())
                    .contains(revisionId);

            Set<String> editorPermissions = new java.util.HashSet<>(PROJECT_PERMISSIONS);
            editorPermissions.add("media:artifact:read");
            HttpResponse<String> put = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", revisionId,
                            "requestId", "clip-put-exact",
                            "edits", List.of(Map.of("type", "putClip", "clip", clip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(put.statusCode()).as(put.body()).isEqualTo(503);
            assertThat(put.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(revisionId);

            // A receipt for an already applied source-bearing command must be revalidated before it is observed.
            var receiptSourceClip = new com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip(
                    "clip-main", "scene-main", "video-main",
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion(artifactId, artifactVersionId),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(0, 30, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.SOURCE_PRESENTATION),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(30, 30, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.SOURCE_PRESENTATION),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(0, 24, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.STORY),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(24, 24, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.STORY));
            Revision sourceReceiptRevision = projectRuntime.editTimeline(TENANT, PRINCIPAL, projectId,
                    "timeline-main", revisionId,
                    List.of(new ProjectTimelineEngine.PutClip(receiptSourceClip)), "clip-put-existing-receipt");
            String receiptPath = clipEditPath + "/receipt";
            HttpResponse<String> sourceEditReceipt = send(base, "POST", receiptPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", revisionId,
                            "requestId", "clip-put-existing-receipt",
                            "edits", List.of(Map.of("type", "putClip", "clip", clip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(sourceEditReceipt.statusCode()).as(sourceEditReceipt.body()).isEqualTo(503);
            assertThat(sourceEditReceipt.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
            String removedRevisionId = projectRuntime.editTimeline(TENANT, PRINCIPAL, projectId, "timeline-main",
                    sourceReceiptRevision.revisionId(), List.of(new ProjectTimelineEngine.RemoveClip("clip-main")),
                    "clip-remove-receipt-fixture").revisionId();

            Map<String, Object> foreignArtifact = registerFixtureArtifact(mediaRuntime, projectRuntime,
                    "principal-other", TENANT, "foreign source".getBytes(StandardCharsets.UTF_8),
                    "foreign-clip-source-upload");
            Map<String, Object> foreignSourceClip = new java.util.LinkedHashMap<>(clip);
            foreignSourceClip.put("clipId", "clip-foreign");
            foreignSourceClip.put("source", Map.of("artifactId", foreignArtifact.get("artifactId"),
                    "artifactVersionId", foreignArtifact.get("artifactVersionId")));
            HttpResponse<String> wrongPrincipal = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", removedRevisionId,
                            "requestId", "clip-put-foreign-owner",
                            "edits", List.of(Map.of("type", "putClip", "clip", foreignSourceClip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(wrongPrincipal.statusCode()).isEqualTo(404);
            Map<String, Object> missingArtifactClip = new java.util.LinkedHashMap<>(clip);
            missingArtifactClip.put("clipId", "clip-missing-source");
            missingArtifactClip.put("source", Map.of("artifactId", "artifact-missing", "artifactVersionId", artifactVersionId));
            HttpResponse<String> missingArtifact = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", removedRevisionId,
                            "requestId", "clip-put-missing-source",
                            "edits", List.of(Map.of("type", "putClip", "clip", missingArtifactClip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(missingArtifact.statusCode()).isEqualTo(404);
            Map<String, Object> staleSourceClip = new java.util.LinkedHashMap<>(clip);
            staleSourceClip.put("source", Map.of("artifactId", artifactId, "artifactVersionId", "stale-version"));
            HttpResponse<String> staleVersion = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", removedRevisionId,
                            "requestId", "clip-put-stale-source",
                            "edits", List.of(Map.of("type", "putClip", "clip", staleSourceClip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(staleVersion.statusCode()).isEqualTo(404);

            Map<String, Object> otherWorkspaceArtifact = registerFixtureArtifact(mediaRuntime, projectRuntime,
                    PRINCIPAL, TENANT, "other workspace source".getBytes(StandardCharsets.UTF_8),
                    "other-workspace-clip-source-upload", "workspace-other");
            Map<String, Object> otherWorkspaceClip = new java.util.LinkedHashMap<>(clip);
            otherWorkspaceClip.put("clipId", "clip-other-workspace");
            otherWorkspaceClip.put("source", Map.of("artifactId", otherWorkspaceArtifact.get("artifactId"),
                    "artifactVersionId", otherWorkspaceArtifact.get("artifactVersionId")));
            HttpResponse<String> crossWorkspace = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", removedRevisionId,
                            "requestId", "clip-put-other-workspace",
                            "edits", List.of(Map.of("type", "putClip", "clip", otherWorkspaceClip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(crossWorkspace.statusCode()).as(crossWorkspace.body()).isEqualTo(503);
            assertThat(crossWorkspace.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(removedRevisionId);

            // Seed a pre-guard immutable revision to prove restore rechecks current workspace correspondence.
            var legacySourceClip = new com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip(
                    "legacy-cross-workspace-clip", "scene-main", "video-main",
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion(
                            (String) otherWorkspaceArtifact.get("artifactId"),
                            (String) otherWorkspaceArtifact.get("artifactVersionId")),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(0, 30, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.SOURCE_PRESENTATION),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(30, 30, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.SOURCE_PRESENTATION),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(0, 24, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.STORY),
                    new com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime(24, 24, 1,
                            com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock.STORY));
            Revision legacyRevision = projectRuntime.editTimeline(TENANT, PRINCIPAL, projectId, "timeline-main",
                    removedRevisionId, List.of(new ProjectTimelineEngine.PutClip(legacySourceClip)),
                    "legacy-cross-workspace-edit");
            HttpResponse<String> restoreCrossWorkspace = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", legacyRevision.revisionId(),
                            "targetRevisionId", legacyRevision.revisionId(), "requestId", "restore-cross-workspace-source")),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(restoreCrossWorkspace.statusCode()).as(restoreCrossWorkspace.body()).isEqualTo(503);
            assertThat(restoreCrossWorkspace.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(legacyRevision.revisionId());

            workspaceReadUnavailable.set(true);
            HttpResponse<String> workspaceReadFailure = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", legacyRevision.revisionId(),
                            "requestId", "clip-put-workspace-read-failure",
                            "edits", List.of(Map.of("type", "putClip", "clip", clip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(workspaceReadFailure.statusCode()).as(workspaceReadFailure.body()).isEqualTo(503);
            assertThat(workspaceReadFailure.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE")
                    .doesNotContain("SOURCE_VERSION_NOT_FOUND");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(legacyRevision.revisionId());

            HttpResponse<String> restoreWorkspaceReadFailure = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", legacyRevision.revisionId(),
                            "targetRevisionId", legacyRevision.revisionId(), "requestId", "restore-workspace-read-failure")),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(restoreWorkspaceReadFailure.statusCode()).as(restoreWorkspaceReadFailure.body()).isEqualTo(503);
            assertThat(restoreWorkspaceReadFailure.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE")
                    .doesNotContain("SOURCE_VERSION_NOT_FOUND");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(legacyRevision.revisionId());

            Map<String, Object> wrongClockClip = new java.util.LinkedHashMap<>(clip);
            wrongClockClip.put("sourceIn", Map.of("ticks", "1", "rateNumerator", "1", "rateDenominator", "1", "clock", "STORY"));
            HttpResponse<String> wrongClock = send(base, "POST", clipEditPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", removedRevisionId,
                            "requestId", "clip-put-wrong-clock",
                            "edits", List.of(Map.of("type", "putClip", "clip", wrongClockClip)))),
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(wrongClock.statusCode()).isEqualTo(400);
            HttpResponse<String> extraField = send(base, "POST", clipEditPath,
                    "{\"expectedHeadRevisionId\":\"" + removedRevisionId + "\",\"requestId\":\"clip-edit-extra-field\",\"unexpected\":true,\"edits\":[]}",
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(extraField.statusCode()).isEqualTo(400);

            Map<String, Object> current = read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body());
            assertThat(object(current.get("currentRevision")).get("revisionId"))
                    .isEqualTo(legacyRevision.revisionId());

            workspaceReadUnavailable.set(false);
            String restorePath = "/dev/v1/projects/" + projectId + "/restore";
            String restoreBody = JSON.writeValueAsString(Map.of(
                    "expectedHeadRevisionId", legacyRevision.revisionId(),
                    "targetRevisionId", sourceReceiptRevision.revisionId(),
                    "requestId", "restore-good-source-replay"));
            HttpResponse<String> restored = send(base, "POST", restorePath, restoreBody,
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(restored.statusCode()).as(restored.body()).isEqualTo(503);
            assertThat(restored.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(legacyRevision.revisionId());

            // Even an existing exact restore receipt cannot bypass current source-use authorization.
            Revision seededRestoreReceipt = projectRuntime.restoreRevision(TENANT, PRINCIPAL, projectId,
                    legacyRevision.revisionId(), sourceReceiptRevision.revisionId(),
                    "restore-good-source-replay");
            Revision headAfterReceiptSeed = projectRuntime.editTimeline(TENANT, PRINCIPAL, projectId, "timeline-main",
                    seededRestoreReceipt.revisionId(),
                    List.of(new ProjectTimelineEngine.RemoveClip("clip-main")),
                    "remove-source-after-receipt-seed");
            HttpResponse<String> restoreReplayWorkspaceReadFailure = send(base, "POST", restorePath, restoreBody,
                    PRINCIPAL, TENANT, editorPermissions, true);
            assertThat(restoreReplayWorkspaceReadFailure.statusCode())
                    .as(restoreReplayWorkspaceReadFailure.body()).isEqualTo(503);
            assertThat(restoreReplayWorkspaceReadFailure.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
            assertThat(object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null,
                    PRINCIPAL, TENANT, editorPermissions, true).body()).get("currentRevision"))
                    .get("revisionId")).isEqualTo(headAfterReceiptSeed.revisionId());
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void fileNarrationSelectorsPreserveExactScriptAndRequireBothSourcesOnReplay() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-source-reference-authorized-");
        RecordingTimelineSourceAuthority sourceAuthority = new RecordingTimelineSourceAuthority();
        MediaRuntime mediaRuntime = runtimeWithSourceAuthority(root, sourceAuthority);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore(), true);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String workspaceId = projectRuntime.workspaceId(TENANT, PRINCIPAL);
            String sourceWorkspaceId = "workspace-source-reference";
            Map<String, Object> uploaded = registerFixtureArtifact(mediaRuntime, projectRuntime, PRINCIPAL, TENANT,
                    "timeline-source-reference".getBytes(StandardCharsets.UTF_8), "source-reference-upload",
                    sourceWorkspaceId);
            String artifactId = (String) uploaded.get("artifactId");
            String artifactVersionId = (String) uploaded.get("artifactVersionId");
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Source reference project");
            String initialRevisionId = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId();
            HttpResponse<String> timelineCreated = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-reference", "requestId", "source-reference-timeline")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(timelineCreated.statusCode()).as(timelineCreated.body()).isEqualTo(201);
            String timelineBaseRevisionId = (String) object(read(timelineCreated.body()).get("revision")).get("revisionId");
            HttpResponse<String> nodesCreated = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-reference/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", timelineBaseRevisionId,
                            "requestId", "source-reference-nodes", "edits", List.of(
                                    Map.of("type", "addScene", "sceneId", "scene-reference", "order", 0),
                                    Map.of("type", "addTrack", "trackId", "audio-reference",
                                            "sceneId", "scene-reference", "trackKind", "AUDIO", "order", 0)))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(nodesCreated.statusCode()).as(nodesCreated.body()).isEqualTo(201);
            String editHead = (String) object(read(nodesCreated.body()).get("revision")).get("revisionId");
            Map<String, Object> clip = Map.of(
                    "clipId", "clip-reference", "sceneId", "scene-reference", "trackId", "audio-reference",
                    "source", Map.of("artifactId", artifactId, "artifactVersionId", artifactVersionId),
                    "sourceIn", Map.of("ticks", "0", "rateNumerator", "30", "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                    "sourceOut", Map.of("ticks", "30", "rateNumerator", "30", "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                    "storyStart", Map.of("ticks", "0", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"),
                    "storyDuration", Map.of("ticks", "24", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"));
            var script = registerFixtureArtifact(mediaRuntime, projectRuntime, PRINCIPAL, TENANT,
                    "script bytes".getBytes(StandardCharsets.UTF_8), "script-upload", sourceWorkspaceId);
            var file = new java.util.LinkedHashMap<String, Object>(clip);
            var selection = Map.of("narrationId", "n1", "approvedScript", Map.of("artifactId", script.get("artifactId"),
                            "versionId", script.get("artifactVersionId")),
                    "locale", "en-US", "purposeRef", "purpose1", "contentSha256", "a".repeat(64),
                    "performanceApprovalRef", "approval+1", "voiceRightsRef", "voice1", "timeMapRef", "map1");
            file.put("fileNarrationSource", selection);
            String path = "/dev/v1/projects/" + projectId + "/timelines/timeline-reference/edits";
            var permissions = new java.util.HashSet<>(PROJECT_PERMISSIONS);
            permissions.add("media:artifact:read");
            var edit = Map.of("expectedHeadRevisionId", editHead, "requestId", "narration-edit",
                    "edits", List.of(Map.of("type", "putClip", "clip", file)));
            var forged = new java.util.LinkedHashMap<String, Object>(selection);
            forged.put("approved", true);
            file.put("fileNarrationSource", forged);
            assertThat(send(base, "POST", path, JSON.writeValueAsString(edit),
                    PRINCIPAL, TENANT, permissions, true).statusCode()).isEqualTo(400);
            file.put("fileNarrationSource", selection);
            String body = JSON.writeValueAsString(edit);
            var response = send(base, "POST", path, body, PRINCIPAL, TENANT, permissions, true);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
            assertThat(JSON.readTree(response.body()).at("/revision/timelines/0/graph/clips/0/fileNarrationSource"))
                    .isEqualTo(JSON.valueToTree(selection));
            assertThat(sourceAuthority.resolveCalls()).isEqualTo(2);
            var receipt = send(base, "POST", path + "/receipt", body, PRINCIPAL, TENANT, permissions, true);
            assertThat(receipt.statusCode()).as(receipt.body()).isEqualTo(200);
            assertThat(sourceAuthority.resolveCalls()).isEqualTo(4);
            assertThat(sourceAuthority.revalidateCalls()).isEqualTo(4);
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void timelineSourceReferenceBindsCurrentProjectAndRevalidatesRightsBeforeEditReplayAndRestore() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-source-reference-authorized-");
        RecordingTimelineSourceAuthority sourceAuthority = new RecordingTimelineSourceAuthority();
        MediaRuntime mediaRuntime = runtimeWithSourceAuthority(root, sourceAuthority);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore(), true);
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            String workspaceId = projectRuntime.workspaceId(TENANT, PRINCIPAL);
            String sourceWorkspaceId = "workspace-source-reference";
            Map<String, Object> uploaded = registerFixtureArtifact(mediaRuntime, projectRuntime, PRINCIPAL, TENANT,
                    "timeline-source-reference".getBytes(StandardCharsets.UTF_8), "source-reference-upload",
                    sourceWorkspaceId);
            String artifactId = (String) uploaded.get("artifactId");
            String artifactVersionId = (String) uploaded.get("artifactVersionId");
            String projectId = createProject(base, PRINCIPAL, TENANT, PROJECT_PERMISSIONS, "Source reference project");
            String initialRevisionId = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId();
            HttpResponse<String> timelineCreated = send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", initialRevisionId,
                            "timelineId", "timeline-reference", "requestId", "source-reference-timeline")),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(timelineCreated.statusCode()).as(timelineCreated.body()).isEqualTo(201);
            String timelineBaseRevisionId = (String) object(read(timelineCreated.body()).get("revision")).get("revisionId");
            HttpResponse<String> nodesCreated = send(base, "POST",
                    "/dev/v1/projects/" + projectId + "/timelines/timeline-reference/edits",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", timelineBaseRevisionId,
                            "requestId", "source-reference-nodes", "edits", List.of(
                                    Map.of("type", "addScene", "sceneId", "scene-reference", "order", 0),
                                    Map.of("type", "addTrack", "trackId", "video-reference",
                                            "sceneId", "scene-reference", "trackKind", "VIDEO", "order", 0)))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(nodesCreated.statusCode()).as(nodesCreated.body()).isEqualTo(201);
            String editHead = (String) object(read(nodesCreated.body()).get("revision")).get("revisionId");
            Revision sourceRevision = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId);
            TimelineSnapshot sourceTimeline = sourceRevision.timelines().stream()
                    .filter(snapshot -> snapshot.timelineId().equals("timeline-reference")).findFirst().orElseThrow();
            Map<String, Object> clip = Map.of(
                    "clipId", "clip-reference", "sceneId", "scene-reference", "trackId", "video-reference",
                    "source", Map.of("artifactId", artifactId, "artifactVersionId", artifactVersionId),
                    "sourceIn", Map.of("ticks", "0", "rateNumerator", "30", "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                    "sourceOut", Map.of("ticks", "30", "rateNumerator", "30", "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                    "storyStart", Map.of("ticks", "0", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"),
                    "storyDuration", Map.of("ticks", "24", "rateNumerator", "24", "rateDenominator", "1", "clock", "STORY"));
            String editPath = "/dev/v1/projects/" + projectId + "/timelines/timeline-reference/edits";
            String sourceEdit = JSON.writeValueAsString(Map.of("expectedHeadRevisionId", editHead,
                    "requestId", "source-reference-edit", "edits", List.of(Map.of("type", "putClip", "clip", clip))));
            Set<String> editPermissions = new java.util.HashSet<>(PROJECT_PERMISSIONS);
            editPermissions.add("media:artifact:read");

            HttpResponse<String> appended = send(base, "POST", editPath, sourceEdit,
                    PRINCIPAL, TENANT, editPermissions, true);
            assertThat(appended.statusCode()).as(appended.body()).isEqualTo(201);
            assertThat(sourceAuthority.resolveCalls()).isEqualTo(1);
            assertThat(sourceAuthority.revalidateCalls()).isEqualTo(1);
            assertThat(sourceAuthority.requests().getFirst().projectReferenceBinding()).isEqualTo(
                    new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                            sourceWorkspaceId, workspaceId, projectId, editHead, editHead,
                            "timeline-reference", sourceTimeline.semanticVersionId()));
            assertThat(sourceAuthority.requests().getFirst().useMode())
                    .isEqualTo(MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE);
            assertThat(sourceAuthority.requests().getFirst().providerId()).isEmpty();

            HttpResponse<String> receipt = send(base, "POST", editPath + "/receipt", sourceEdit,
                    PRINCIPAL, TENANT, editPermissions, true);
            assertThat(receipt.statusCode()).as(receipt.body()).isEqualTo(200);
            assertThat(read(receipt.body())).containsEntry("outcome", "APPLIED");
            assertThat(sourceAuthority.resolveCalls()).isEqualTo(2);
            assertThat(sourceAuthority.revalidateCalls()).isEqualTo(2);

            String sourceRevisionId = (String) object(read(appended.body()).get("revision")).get("revisionId");
            Revision afterSource = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId);
            HttpResponse<String> removed = send(base, "POST", editPath,
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", afterSource.revisionId(),
                            "requestId", "source-reference-remove",
                            "edits", List.of(Map.of("type", "removeClip", "clipId", "clip-reference")))),
                    PRINCIPAL, TENANT, PROJECT_PERMISSIONS, true);
            assertThat(removed.statusCode()).as(removed.body()).isEqualTo(201);
            String restoreHead = (String) object(read(removed.body()).get("revision")).get("revisionId");
            HttpResponse<String> restored = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", restoreHead,
                            "targetRevisionId", sourceRevisionId, "requestId", "source-reference-restore")),
                    PRINCIPAL, TENANT, editPermissions, true);
            assertThat(restored.statusCode()).as(restored.body()).isEqualTo(201);
            var restoreBinding = sourceAuthority.requests().getLast().projectReferenceBinding();
            Revision restoreTarget = projectRuntime.revision(TENANT, PRINCIPAL, projectId, sourceRevisionId);
            assertThat(restoreBinding).isEqualTo(new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                    sourceWorkspaceId, workspaceId, projectId, restoreHead, sourceRevisionId, "timeline-reference",
                    restoreTarget.timelines().stream().filter(snapshot -> snapshot.timelineId().equals("timeline-reference"))
                            .findFirst().orElseThrow().semanticVersionId()));

            String unchangedHead = projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId();
            sourceAuthority.setStatus(MediaSourceAuthorizationContracts.Status.REVOKED);
            HttpResponse<String> revokedRestore = send(base, "POST", "/dev/v1/projects/" + projectId + "/restore",
                    JSON.writeValueAsString(Map.of("expectedHeadRevisionId", unchangedHead,
                            "targetRevisionId", sourceRevisionId, "requestId", "source-reference-revoked-restore")),
                    PRINCIPAL, TENANT, editPermissions, true);
            assertThat(revokedRestore.statusCode()).isEqualTo(404);
            assertThat(projectRuntime.currentRevision(TENANT, PRINCIPAL, projectId).revisionId()).isEqualTo(unchangedHead);

            sourceAuthority.setStatus(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            HttpResponse<String> unavailableReplay = send(base, "POST", editPath + "/receipt", sourceEdit,
                    PRINCIPAL, TENANT, editPermissions, true);
            assertThat(unavailableReplay.statusCode()).isEqualTo(503);
            assertThat(unavailableReplay.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE");
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void contextProjectsArtifactCapabilitiesFromVerifiedDevTokenPermissions() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-capabilities-");
        MediaRuntime mediaRuntime = runtime(root);
        MediaDevProjectTimelineRuntime projectRuntime = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(mediaRuntime, projectRuntime);
        try {
            String base = base(server);
            Set<String> projectRead = Set.of("media:project:dev:read");
            assertCapabilities(base, projectRead, false, false);

            Set<String> uploadOnlyMissingWrite = new java.util.HashSet<>(projectRead);
            uploadOnlyMissingWrite.add("media:artifact:create");
            assertCapabilities(base, uploadOnlyMissingWrite, false, false);

            Set<String> upload = new java.util.HashSet<>(projectRead);
            upload.addAll(Set.of("media:artifact:create", "media:artifact:write"));
            assertCapabilities(base, upload, true, false);

            Set<String> read = new java.util.HashSet<>(projectRead);
            read.add("media:artifact:read");
            assertCapabilities(base, read, false, true);

            Set<String> all = new java.util.HashSet<>(upload);
            all.add("media:artifact:read");
            assertCapabilities(base, all, true, true);
        } finally {
            server.stop(0);
            projectRuntime.close();
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void assertCapabilities(String base, Set<String> permissions,
            boolean expectedUpload, boolean expectedRead) throws Exception {
        HttpResponse<String> response = send(base, "GET", "/dev/v1/context", null,
                PRINCIPAL, TENANT, permissions, true);
        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> context = read(response.body());
        assertThat(context.get("scope")).isEqualTo("DEV_ONLY");
        assertThat(object(context.get("capabilities"))).containsExactlyInAnyOrderEntriesOf(Map.of(
                "artifactUpload", expectedUpload,
                "artifactRead", expectedRead));
    }

    @Test
    void disabledLocalProjectRuntimeDoesNotExposeDevRoute() throws Exception {
        Path root = Files.createTempDirectory("media-dev-project-disabled-");
        MediaRuntime mediaRuntime = runtime(root);
        HttpServer server = server(mediaRuntime, null);
        try {
            HttpResponse<String> response = send(base(server), "GET", "/dev/v1/context",
                    null, PRINCIPAL, TENANT, Set.of("media:project:dev:read"), true);
            assertThat(response.statusCode()).isEqualTo(404);
            assertThat(response.body()).contains("NOT_FOUND");

            HttpResponse<String> unavailableSceneGraphRoute = send(base(server), "POST",
                    "/dev/v1/projects/project-disabled/storyboard-scene-graphs/resolve", "{}",
                    PRINCIPAL, TENANT, Set.of("media:project:dev:read", "media:artifact:read"), true);
            assertThat(unavailableSceneGraphRoute.statusCode()).isEqualTo(404);
            assertThat(unavailableSceneGraphRoute.body()).contains("NOT_FOUND");

            HttpResponse<String> policy = send(base(server), "GET", "/dev/v1/artifact-upload-policy",
                    null, PRINCIPAL, TENANT, ARTIFACT_CREATE_PERMISSION, true);
            assertThat(policy.statusCode()).isEqualTo(200);
            assertThat(read(policy.body())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "schemaVersion", "media.dev.artifact-upload-policy.v1",
                    "scope", "DEV_ONLY",
                    "maxChunkBytes", 131_072));

            HttpResponse<String> missingPermission = send(base(server), "GET", "/dev/v1/artifact-upload-policy",
                    null, PRINCIPAL, TENANT, Set.of("media:artifact:read"), true);
            assertThat(missingPermission.statusCode()).isEqualTo(403);
            HttpResponse<String> ordinaryToken = send(base(server), "GET", "/dev/v1/artifact-upload-policy",
                    null, PRINCIPAL, TENANT, ARTIFACT_CREATE_PERMISSION, false);
            assertThat(ordinaryToken.statusCode()).isEqualTo(401);
        } finally {
            server.stop(0);
            mediaRuntime.close();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void devProjectRoutesRemainOutsideCanonicalProductionManifest() {
        assertThat(MediaRouteManifest.requiredPermission("GET", "/dev/v1/context")).isNull();
        assertThat(MediaRouteManifest.requiredPermission("POST", "/dev/v1/projects")).isNull();
        assertThat(MediaRouteManifest.isKnownPath("/dev/v1/projects")).isFalse();
        assertThat(MediaRouteManifest.requiredPermission("POST", "/dev/v1/projects/p/timelines/t/edits")).isNull();
        assertThat(MediaRouteManifest.isKnownPath("/dev/v1/projects/p/timelines/t/edits")).isFalse();
        assertThat(MediaRouteManifest.requiredPermission("POST", "/dev/v1/projects/p/restore")).isNull();
        assertThat(MediaRouteManifest.isKnownPath("/dev/v1/projects/p/restore")).isFalse();
        assertThat(MediaRouteManifest.requiredPermission("GET", "/dev/v1/artifact-upload-policy")).isNull();
        assertThat(MediaRouteManifest.isKnownPath("/dev/v1/artifact-upload-policy")).isFalse();
        assertThat(MediaRouteManifest.requiredPermission("GET",
                "/dev/v1/projects/p/source-artifacts/a/metadata")).isNull();
        assertThat(MediaRouteManifest.isKnownPath("/dev/v1/projects/p/source-artifacts/a/metadata")).isFalse();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET",
                "/dev/v1/projects/p/source-artifacts/a/metadata"))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_READ);
    }

    private static MediaRuntime runtime(Path root) {
        return runtime(root, new NoEffectProvider());
    }

    private static MediaRuntime runtime(Path root, MediaProcessingProvider provider) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(provider),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    private static MediaRuntime runtimeWithSourceAuthority(
            Path root, MediaSourceAuthorizationContracts.Authority sourceAuthority) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(),
                List.of(new NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                List.of(), sourceAuthority, null, CLOCK);
    }

    private static MediaRuntime runtimeWithWorkspaceReadFailure(Path root, AtomicBoolean unavailable) {
        LocalMediaRuntimeSupport.FileArtifactStore delegate = new LocalMediaRuntimeSupport.FileArtifactStore(root);
        MediaArtifactStore artifactStore = (MediaArtifactStore) java.lang.reflect.Proxy.newProxyInstance(
                MediaArtifactStore.class.getClassLoader(), new Class<?>[] {MediaArtifactStore.class},
                (proxy, method, args) -> {
                    if ("lifecycleWorkspaceId".equals(method.getName()) && args != null
                            && args.length == 4 && unavailable.get()) {
                        throw new IllegalStateException("simulated artifact workspace read outage");
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                });
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                artifactStore,
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    private static void awaitRunning(MediaRuntime runtime, String jobId) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JobStatus status = runtime.job(TENANT, PRINCIPAL, jobId).orElseThrow().status();
            if (status == JobStatus.RUNNING) return;
            if (status != JobStatus.ACCEPTED) throw new AssertionError("job left active state before cancellation: " + status);
            Thread.sleep(5);
        }
        throw new AssertionError("job did not become RUNNING before cancellation");
    }

    private static HttpServer server(MediaRuntime runtime, MediaDevProjectTimelineRuntime projectRuntime) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new MediaSecurityFilter(
                new MediaHttpHandler(runtime, null, null, projectRuntime), "dev", devEnvironment(), CLOCK));
        server.start();
        return server;
    }

    private static String base(HttpServer server) { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private static HttpResponse<String> send(String base, String method, String path, String body,
            String principal, String tenant, Set<String> permissions, boolean devOnly) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + token(principal, tenant, permissions, devOnly))
                .header("X-Tenant-Id", tenant);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String createProject(String base, String principal, String tenant,
            Set<String> permissions, String title) throws Exception {
        Map<String, Object> context = read(send(base, "GET", "/dev/v1/context", null,
                principal, tenant, permissions, true).body());
        HttpResponse<String> created = send(base, "POST", "/dev/v1/projects", JSON.writeValueAsString(Map.of(
                "selectedAuthorizedWorkspaceId", context.get("selectedAuthorizedWorkspaceId"),
                "title", title,
                "requestId", "source-metadata-project-" + principal)), principal, tenant, permissions, true);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return (String) object(read(created.body()).get("project")).get("projectId");
    }

    private static Map<String, Object> registerFixtureArtifact(
            MediaRuntime runtime, MediaDevProjectTimelineRuntime projectRuntime,
            String principal, String tenant, byte[] sourceBytes, String idempotencyKey) throws Exception {
        return registerFixtureArtifact(runtime, projectRuntime, principal, tenant, sourceBytes, idempotencyKey,
                projectRuntime.workspaceId(tenant, principal));
    }

    private static Map<String, Object> registerFixtureArtifact(
            MediaRuntime runtime, MediaDevProjectTimelineRuntime projectRuntime,
            String principal, String tenant, byte[] sourceBytes, String idempotencyKey,
            String workspaceId) throws Exception {
        String digest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(sourceBytes));
        var actor = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                tenant, principal, CLOCK.instant(),
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
        var request = new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                tenant, principal, "source.mov", "video/quicktime", sourceBytes.length, digest,
                "INTERNAL", Duration.ofMinutes(10), Map.of());
        var session = runtime.beginUpload(request, idempotencyKey, actor, idempotencyKey, workspaceId);
        int chunkIndex = 0;
        for (int offset = 0; offset < sourceBytes.length; offset += runtime.config().maximumChunkBytes()) {
            byte[] chunk = java.util.Arrays.copyOfRange(sourceBytes, offset,
                    Math.min(sourceBytes.length, offset + runtime.config().maximumChunkBytes()));
            runtime.appendUploadChunk(actor, session.uploadId(), chunkIndex++, chunk);
        }
        var artifact = runtime.completeUpload(actor, session.uploadId());
        return Map.of("artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId(),
                "sha256", artifact.sha256());
    }

    private static String token(String principal, String tenant, Set<String> permissions, boolean devOnly) throws Exception {
        String header = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String permissionJson = permissions.stream().sorted().map(permission -> "\"" + permission + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String payload = "{\"sub\":\"" + principal + "\",\"tenant_id\":\"" + tenant
                + "\",\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\","
                + (devOnly ? "\"dev_only\":true," : "")
                + "\"iat\":" + CLOCK.instant().getEpochSecond() + ",\"exp\":"
                + CLOCK.instant().plusSeconds(120).getEpochSecond() + ",\"permissions\":[" + permissionJson + "]}";
        String signingInput = header + "." + encode(payload);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> devEnvironment() {
        return Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true", "MEDIA_DEV_JWT_HMAC_SECRET", SECRET);
    }

    private static Map<String, Object> read(String json) throws Exception {
        return JSON.readValue(json, new TypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) { return (Map<String, Object>) value; }

    private static final class InMemoryManagedStore
            implements ManagedProjectTimelineStore, StoryboardSceneGraphResolver.Authority {
        private final ProjectTimelineStore delegate = new InMemoryProjectTimelineStore();
        private volatile String sceneGraphArtifactId;
        private volatile String sceneGraphArtifactVersionId;
        private final AtomicInteger sceneGraphResolveCalls = new AtomicInteger();

        int sceneGraphResolveCalls() { return sceneGraphResolveCalls.get(); }

        void setSceneGraphArtifact(String artifactId, String versionId) {
            this.sceneGraphArtifactId = artifactId;
            this.sceneGraphArtifactVersionId = versionId;
        }

        @Override public StoryboardSceneGraphResolver.Result resolve(Actor actor,
                StoryboardSceneGraphResolver.Request request) {
            sceneGraphResolveCalls.incrementAndGet();
            if (sceneGraphArtifactId == null || sceneGraphArtifactVersionId == null) {
                return StoryboardSceneGraphResolver.negative(
                        StoryboardSceneGraphResolver.Resolution.UNKNOWN, Instant.now());
            }
            List<StoryboardSceneGraphResolver.SceneGraphSnapshot> graphs = request.sceneRefs().stream()
                    .map(ref -> new StoryboardSceneGraphResolver.SceneGraphSnapshot(
                            new StoryboardSceneGraphResolver.SceneGraphRef(actor.tenantId(), request.projectId(),
                                    ref.sceneGraphId(), ref.semanticVersion()),
                            "sha256:" + "0".repeat(64),
                            List.of(new StoryboardSceneGraphResolver.AssetVersionRef(
                                    new StoryboardSceneGraphResolver.MediaAssetRef(actor.tenantId(),
                                            request.projectId(), "asset-scene-graph"),
                                    new StoryboardSceneGraphResolver.ArtifactVersionRef(actor.tenantId(),
                                            sceneGraphArtifactId, sceneGraphArtifactVersionId)))))
                    .toList();
            return StoryboardSceneGraphResolver.resolved(Instant.now(),
                    new StoryboardSceneGraphResolver.ScenePlanRef(actor.tenantId(), request.projectId(),
                            request.scenePlanRef().scenePlanId(), request.scenePlanRef().semanticVersion()),
                    new StoryboardSceneGraphResolver.ProjectRevisionRef(actor.tenantId(), request.projectId(),
                            request.projectRevisionRef().revisionId()),
                    new StoryboardSceneGraphResolver.TimelineRef(actor.tenantId(), request.projectId(),
                            request.timelineRef().timelineId(), request.timelineRef().semanticVersionId()), graphs);
        }

        @Override public Created create(Actor actor, String workspaceId, String title, String requestId,
                                        String projectId, String initialRevisionId) {
            return delegate.create(actor, workspaceId, title, requestId, projectId, initialRevisionId);
        }
        @Override public Project project(Actor actor, String projectId) { return delegate.project(actor, projectId); }
        @Override public Revision revision(Actor actor, String projectId, String revisionId) {
            return delegate.revision(actor, projectId, revisionId);
        }
        @Override public Revision commit(Actor actor, String projectId, String expectedHeadRevisionId,
                                         String newRevisionId, List<TimelineSnapshot> timelines) {
            return delegate.commit(actor, projectId, expectedHeadRevisionId, newRevisionId, timelines);
        }
        @Override public ProjectListResult listProjects(ProjectListQuery query) { return delegate.listProjects(query); }
        @Override public Revision replayCommand(Actor actor, String projectId, String operationRef,
                                                 String requestId, String fingerprint) {
            return delegate.replayCommand(actor, projectId, operationRef, requestId, fingerprint);
        }
        @Override public Revision commitCommand(Actor actor, String projectId, String expectedHeadRevisionId,
                                                 String operationRef, String requestId, String fingerprint,
                                                 String newRevisionId, List<TimelineSnapshot> timelines) {
            return delegate.commitCommand(actor, projectId, expectedHeadRevisionId, operationRef, requestId,
                    fingerprint, newRevisionId, timelines);
        }
        @Override public void close() { }
    }

    private static class NoEffectProvider implements MediaProcessingProvider {
        @Override public String providerId() { return "dev-project-http-no-effect"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.failedFuture(new AssertionError("project routes must not invoke processing"));
        }
    }

    /** Test-only owner rights and policy fixture; it does not represent a registered real source grant. */
    static final class RecordingTimelineSourceAuthority
            implements MediaSourceAuthorizationContracts.Authority {
        private final Clock clock;

        RecordingTimelineSourceAuthority() { this(CLOCK); }
        RecordingTimelineSourceAuthority(Clock clock) { this.clock = clock; }

        private final AtomicReference<MediaSourceAuthorizationContracts.Status> status =
                new AtomicReference<>(MediaSourceAuthorizationContracts.Status.ALLOWED);
        private final AtomicInteger decisionSequence = new AtomicInteger();
        private final AtomicInteger resolveCalls = new AtomicInteger();
        private final AtomicInteger revalidateCalls = new AtomicInteger();
        private final List<MediaSourceAuthorizationContracts.Request> requests = new CopyOnWriteArrayList<>();

        void setStatus(MediaSourceAuthorizationContracts.Status next) { status.set(next); }
        int resolveCalls() { return resolveCalls.get(); }
        int revalidateCalls() { return revalidateCalls.get(); }
        List<MediaSourceAuthorizationContracts.Request> requests() { return List.copyOf(requests); }
        @Override public String authorityId() { return "fixture-project-timeline-source-authority"; }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }

        @Override
        public MediaSourceAuthorizationContracts.Decision resolve(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            resolveCalls.incrementAndGet();
            requests.add(request);
            var current = status.get();
            if (current != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return new MediaSourceAuthorizationContracts.Decision(current, null);
            }
            return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.ALLOWED, evidence(request));
        }

        @Override
        public MediaSourceAuthorizationContracts.Decision revalidate(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            revalidateCalls.incrementAndGet();
            var current = status.get();
            if (current != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return new MediaSourceAuthorizationContracts.Decision(current, null);
            }
            if (expectedEvidence == null || !expectedEvidence.matches(request)) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
            return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence);
        }

        private MediaSourceAuthorizationContracts.Evidence evidence(
                MediaSourceAuthorizationContracts.Request request) {
            int sequence = decisionSequence.incrementAndGet();
            String decisionId = "fixture-rights-decision-" + sequence;
            Instant verifiedAt = clock.instant();
            return new MediaSourceAuthorizationContracts.Evidence(
                    authorityId(), decisionId, request.tenantId(), request.principalId(), "fixture-source-owner",
                    request.artifactId(), request.sourceVersion(), request.sourceSha256(), request.operation(),
                    request.purpose(), "", "", request.processingBoundary(), request.processingRegion(),
                    request.providerRetention(), Set.of(request.operation()), Set.of("local"),
                    Set.of(com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE),
                    decisionId, "fixture-source-read-policy-" + sequence,
                    "fixture-project-write-policy-" + sequence, "fixture-policy-v1",
                    MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", "fixture-source-clock", 0, verifiedAt, verifiedAt.plusSeconds(300),
                    request.sourceVersionId(), request.useMode(), request.projectReferenceBinding());
        }
    }

    private static final class CancellationProvider extends NoEffectProvider {
        private final AtomicInteger cancellationCalls;
        private final AtomicInteger cooperativeSignals;
        private CancellationProvider(AtomicInteger cancellationCalls, AtomicInteger cooperativeSignals) {
            this.cancellationCalls = cancellationCalls;
            this.cooperativeSignals = cooperativeSignals;
        }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            context.cancellation().onCancel(cooperativeSignals::incrementAndGet);
            return new CompletableFuture<>();
        }
        @Override public com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome cancel(
                String tenantId, String principalId, String correlationId, String jobId) {
            cancellationCalls.incrementAndGet();
            return com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome.UNSUPPORTED;
        }
    }
}
