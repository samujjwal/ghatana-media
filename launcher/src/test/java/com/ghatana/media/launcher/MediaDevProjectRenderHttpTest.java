package com.ghatana.media.launcher;

import com.ghatana.media.production.timeline.InMemoryProjectTimelineStore;
import com.ghatana.media.production.timeline.StoryboardPlanner;
import com.ghatana.media.runtime.ManagedProjectTimelineStore;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Created;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Project;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectTimelineStore;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TimelineSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Disabled;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Project -> exact source version -> render -> registered artifact -> reopen, through the DEV_ONLY HTTP host.
 * Covers duplicate request replay, runtime restart readback, denied access, interrupted/failed registration
 * resume, and typed unsupported inputs. The GIF is decoded independently with ImageIO.
 */
class MediaDevProjectRenderHttpTest {
    static final String TENANT = "tenant-local";
    private static final String PRINCIPAL = "principal-local";
    static final String WORKSPACE = MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, PRINCIPAL);
    private static final String OTHER = "principal-other";

    @Test
    void renderFingerprintDiagnosticsReportOnlyChangedKnownFields() {
        var original = new com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession(
                "upload", TENANT, PRINCIPAL, "render.mp4", "video/mp4", 42, "a".repeat(64),
                "INTERNAL", Duration.ofDays(30), Instant.EPOCH, Instant.EPOCH.plusSeconds(60),
                42, 1, com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus.COMPLETED,
                Map.of("width", 320L, "sources", List.of(Map.of("count", 2L)), "purpose", "project-render"));
        var same = new UploadRequest(TENANT, PRINCIPAL, "render.mp4", "video/mp4", 42, "a".repeat(64),
                "INTERNAL", Duration.ofDays(30),
                Map.of("width", 320, "sources", List.of(Map.of("count", 2)), "purpose", "project-render"));
        assertThat(MediaDevProjectRenderRuntime.changedRenderUploadFields(same, original)).isEmpty();
        var changed = new UploadRequest(TENANT, PRINCIPAL, "render.mp4", "video/mp4", 43, "b".repeat(64),
                "INTERNAL", Duration.ofDays(30),
                Map.of("width", 320, "sources", List.of(Map.of("count", 3)), "purpose", "project-render",
                        "untrusted-key", "untrusted-value"));
        assertThat(MediaDevProjectRenderRuntime.changedRenderUploadFields(changed, original))
                .containsExactly("outputSize", "outputSha256", "sources", "otherMetadata");
    }

    @Test
    void deadlineBoundRegistrationRejectsLegacyResolverAndFencesResolverCompletion() {
        var principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, CLOCK.instant());
        var authority = new MediaDevProjectRenderRuntime.RegistrationAuthority(TENANT, PRINCIPAL, WORKSPACE,
                MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE,
                MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                null, null, null, null);
        var legacy = new MediaDevProjectRenderRuntime.RegistrationContext(principal, WORKSPACE, "quality-request",
                ignored -> authority);
        assertThatThrownBy(() -> legacy.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE,
                new MediaDevQualityOptimizationRuntime.Run()))
                .isInstanceOf(MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException.class);

        AtomicInteger remainingChecks = new AtomicInteger();
        MediaDevProjectRenderRuntime.DeadlineRegistrationAuthorityResolver resolver = (scope, deadline) -> authority;
        var bounded = new MediaDevProjectRenderRuntime.RegistrationContext(
                principal, WORKSPACE, "quality-request", resolver);
        assertThat(bounded.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE, () -> 10L))
                .isSameAs(authority);
        assertThatThrownBy(() -> bounded.authorize(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE,
                () -> remainingChecks.getAndIncrement() == 0 ? 10L : 0L))
                .isInstanceOf(com.ghatana.media.runtime.MediaOperationDeadline.DeadlineExceededException.class);
        assertThat(remainingChecks).hasValue(2);
    }
    private static final String SECRET = "test-only-dev-project-secret-at-least-32-bytes";
    private static final String ISSUER = "urn:ghatana:media:dev-only";
    private static final String AUDIENCE = "ghatana-media-dev";
    private static final java.time.Clock CLOCK =
            java.time.Clock.fixed(Instant.parse("2026-11-13T20:00:00Z"), java.time.ZoneOffset.UTC);
    static final Set<String> RENDER_PERMISSIONS = Set.of(
            "media:project:dev:create", "media:project:dev:read", "media:project:dev:write",
            "media:artifact:read", "media:artifact:create");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules()).build();
    private static final int RED = 0xffff0000;
    private static final int BLUE = 0xff0000ff;

    @Test
    void deadlineBoundRegistrationFailsClosedForLegacyCustomRegistrarsBeforeEffects() {
        AtomicInteger effects = new AtomicInteger();
        MediaDevProjectRenderRuntime.OutputRegistrar legacy = (context, request, key, bytes) -> {
            effects.incrementAndGet();
            return null;
        };

        assertThatThrownBy(() -> legacy.register(null, null, "deadline-test", new byte[] {1}, () -> Long.MAX_VALUE,
                () -> { }))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Deadline-bound output registration");
        assertThat(effects).hasValue(0);
    }

    @Test
    void localFileStoreRefusesDeadlineBoundBeginBeforeCreatingUploadFiles() throws Exception {
        Path root = Files.createTempDirectory("media-deadline-local-store-");
        try (var store = new LocalMediaRuntimeSupport.FileArtifactStore(root)) {
            UploadRequest request = new UploadRequest(TENANT, PRINCIPAL, "bounded.bin", "application/octet-stream",
                    1, "a".repeat(64), "INTERNAL", Duration.ofDays(1), Map.of(), null);
            assertThatThrownBy(() -> store.beginWithLifecycleIntent(request, "bounded-upload", "INTERNAL",
                    "bounded-origin", WORKSPACE, () -> Long.MAX_VALUE))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("Deadline-bound upload begin");
            try (var files = Files.list(root.resolve("uploads"))) {
                assertThat(files).isEmpty();
            }
        }
    }

    @Test
    void renderIsBlockedBeforeSourceReadWhenWorkspaceScopedAuthorityIsUnavailable() throws Exception {
        Path root = Files.createTempDirectory("media-dev-render-rights-block-");
        MediaRuntime runtime = runtimeWithMetadataReferenceAuthority(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger sourceReads = new AtomicInteger();
        MediaDevProjectRenderRuntime.OutputRegistrar registrar = (context, request, key, bytes) -> {
            registrations.incrementAndGet();
            throw new AssertionError("blocked source use must not reach output registration");
        };
        HttpServer server = server(runtime, projects,
                new MediaDevProjectRenderRuntime(runtime, projects, registrar, null,
                        (tenant, principal, artifactId, version, target, maxBytes) -> {
                            sourceReads.incrementAndGet();
                            return runtime.copyArtifactContent(tenant, principal, artifactId, version, target, maxBytes);
                        }));
        try {
            Fixture fixture = twoClipProject(base(server), runtime, "rights-blocked-project");
            HttpResponse<String> response = send(base(server), "POST",
                    "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    renderRequest("rights-blocked-render", fixture.revisionId()), PRINCIPAL, RENDER_PERMISSIONS);

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).contains("SOURCE_USE_AUTHORITY_UNAVAILABLE", "UNAVAILABLE", "DEV_ONLY");
            assertThat(sourceReads).as("authority must be checked before source bytes are read").hasValue(0);
            assertThat(registrations).hasValue(0);
            String scrape = runtime.prometheusMetrics();
            assertThat(scrape).contains(
                    "media_workflow_stage_duration_seconds_count{contract_version=\"v1\",service=\"launcher\",stage=\"render\"} 1");
            assertThat(scrape).doesNotContain(TENANT, PRINCIPAL, fixture.projectId(), "rights-blocked-render",
                    fixture.redArtifact().artifactId(), fixture.redArtifact().versionId(),
                    fixture.blueArtifact().artifactId(), fixture.blueArtifact().versionId());
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void testOnlyProjectRenderAuthorityExecutesStoryboardPlanAndDenialHasNoEffects() throws Exception {
        Path root = Files.createTempDirectory("media-dev-storyboard-render-binding-");
        InMemoryManagedStore store = new InMemoryManagedStore();
        AtomicReference<MediaSourceAuthorizationContracts.Status> rightsStatus =
                new AtomicReference<>(MediaSourceAuthorizationContracts.Status.ALLOWED);
        MediaRuntime runtime = runtimeWithTestOnlyProjectRenderAuthority(root, rightsStatus);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(store);
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger sourceReads = new AtomicInteger();
        MediaDevProjectRenderRuntime.OutputRegistrar canonical = MediaDevProjectRenderRuntime.canonicalRegistrar(runtime);
        MediaDevProjectRenderRuntime renderer = new MediaDevProjectRenderRuntime(runtime, projects,
                new MediaDevProjectRenderRuntime.OutputRegistrar() {
                    @Override public MediaDevProjectRenderRuntime.Registered register(
                            MediaDevProjectRenderRuntime.RegistrationContext context, UploadRequest request,
                            String key, byte[] bytes) {
                    registrations.incrementAndGet();
                    return canonical.register(context, request, key, bytes);
                    }

                    @Override public MediaDevProjectRenderRuntime.Registered register(
                            MediaDevProjectRenderRuntime.RegistrationContext context, UploadRequest request,
                            String key, byte[] bytes, Runnable beforeCommit) {
                        registrations.incrementAndGet();
                        return canonical.register(context, request, key, bytes, beforeCommit);
                    }
                }, null, (tenant, principal, artifactId, version, target, maxBytes) -> {
                    sourceReads.incrementAndGet();
                    return runtime.copyArtifactContent(tenant, principal, artifactId, version, target, maxBytes);
                });
        HttpServer server = server(runtime, projects, renderer);
        try {
            String base = base(server);
            Fixture fixture = twoClipProject(base, runtime, "storyboard-render-binding");
            String head = edit(base, fixture.projectId(), "timeline-main", fixture.revisionId(), List.of(
                    putClip("clip-blue-extra", "video-main", fixture.blueArtifact(), 48, 24)), false);
            var revision = projects.revision(TENANT, PRINCIPAL, fixture.projectId(), head);
            var timeline = revision.timelines().stream().filter(item -> item.timelineId().equals("timeline-main"))
                    .findFirst().orElseThrow();
            var actor = new Actor(TENANT, PRINCIPAL);
            var red = new com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion(
                    fixture.redArtifact().artifactId(), fixture.redArtifact().versionId());
            var blue = new com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion(
                    fixture.blueArtifact().artifactId(), fixture.blueArtifact().versionId());
            var timebase = new StoryboardPlanner.StoryTimebase("story-clock", "story-stream", "story-origin",
                    0, 100, 1);
            var authoredScene = new StoryboardPlanner.AuthoredScene("scene-story", 0, "Authored scene",
                    new RationalTime(0, 100, 1, Clock.STORY), new RationalTime(500, 100, 1, Clock.STORY), List.of(
                    new StoryboardPlanner.ShotInput("shot-red", 0, "Red base", new RationalTime(0, 100, 1, Clock.STORY),
                            new RationalTime(200, 100, 1, Clock.STORY), List.of(red)),
                    new StoryboardPlanner.ShotInput("shot-blue", 1, "Blue overlap", new RationalTime(100, 100, 1, Clock.STORY),
                            new RationalTime(200, 100, 1, Clock.STORY), List.of(blue)),
                    new StoryboardPlanner.ShotInput("shot-gap", 2, "Blue after gap", new RationalTime(400, 100, 1, Clock.STORY),
                            new RationalTime(100, 100, 1, Clock.STORY), List.of(blue))));
            var planner = new StoryboardPlanner((ignoredActor, source, purpose) -> StoryboardPlanner.SourceDecision.UNKNOWN,
                    projects.storyboardTimelineEngine());
            var draft = planner.prepareForReceiptLookup(actor, fixture.projectId(), head, "saved-plan", "v1",
                    new StoryboardPlanner.AuthoredBrief("brief", "v1", "preview", "Owner-authored preview", List.of()),
                    List.of(authoredScene), timebase, List.of());
            var bound = planner.bind(actor, draft, head,
                    new StoryboardPlanner.ScenePlanRef(TENANT, fixture.projectId(), "saved-plan", "v1"),
                    List.of(new StoryboardPlanner.SceneGraphRef(TENANT, fixture.projectId(), "graph", "graph-v1")),
                    new StoryboardPlanner.TimelineRef(TENANT, fixture.projectId(), timeline.timelineId(),
                            timeline.semanticVersionId()));
            store.setSavedStoryboardPlan(new StoryboardPlanner.SavedPlan(bound, "test-persisted-receipt",
                    StoryboardPlanner.EditionState.PERSISTED_DRAFT, CLOCK.instant()));

            var binding = new MediaDevProjectRenderRuntime.StoryboardRenderBinding("saved-plan", "v1", "BLACK", List.of(
                    new MediaDevProjectRenderRuntime.ShotClipBinding("scene-story", "shot-red", "clip-red", 2),
                    new MediaDevProjectRenderRuntime.ShotClipBinding("scene-story", "shot-blue", "clip-blue", 1),
                    new MediaDevProjectRenderRuntime.ShotClipBinding("scene-story", "shot-gap", "clip-blue-extra", 0)));
            var request = new MediaDevProjectRenderRuntime.RenderRequest("storyboard-plan-render", head,
                    timeline.timelineId(), 32, 32, 25, MediaDevProjectRenderRuntime.Format.GIF, binding);
            var authenticated = new AuthenticatedPrincipal(TENANT, PRINCIPAL, CLOCK.instant());
            var registration = new MediaDevProjectRenderRuntime.RegistrationContext(authenticated, WORKSPACE,
                    request.requestId(), scope -> {
                        throw new AssertionError("projection must not request registration authority");
                    });
            var resolved = renderer.resolveStoryboard(registration, projects.project(TENANT, PRINCIPAL,
                    fixture.projectId()), revision, timeline, request);
            assertThat(resolved.clips().stream().map(clip -> clip.clipId()).toList())
                    .containsExactly("clip-blue-extra", "clip-blue", "clip-red");
            Map<String, com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip> byId =
                    resolved.clips().stream().collect(java.util.stream.Collectors.toMap(
                            clip -> clip.clipId(), clip -> clip));
            assertThat(byId.get("clip-red").storyStart().ticks()).isZero();
            assertThat(byId.get("clip-red").storyEnd().ticks()).isEqualTo(200);
            assertThat(byId.get("clip-blue").storyStart().ticks()).isEqualTo(100);
            assertThat(byId.get("clip-blue").storyEnd().ticks()).isEqualTo(300);
            assertThat(byId.get("clip-blue-extra").storyStart().ticks()).isEqualTo(400);
            assertThat(byId.get("clip-blue-extra").storyEnd().ticks()).isEqualTo(500);
            assertThat(resolved.shots().stream().map(shot -> shot.shotId()).toList())
                    .containsExactly("shot-red", "shot-blue", "shot-gap");
            assertThat(resolved.shots().get(0).layerOrder()).isEqualTo(2);
            assertThat(resolved.shots().get(1).layerOrder()).isEqualTo(1);
            assertThat(resolved.shots().get(2).layerOrder()).isZero();

            Map<String, Object> requestBody = Map.of("requestId", request.requestId(), "revisionId", head,
                    "timelineId", timeline.timelineId(), "width", 32, "height", 32, "framesPerSecond", 25,
                    "storyboardRenderBinding", Map.of("scenePlanId", "saved-plan", "semanticVersion", "v1",
                            "gapPolicy", "BLACK", "shotBindings", List.of(
                                    Map.of("sceneId", "scene-story", "shotId", "shot-red", "clipId", "clip-red", "layerOrder", 2),
                                    Map.of("sceneId", "scene-story", "shotId", "shot-blue", "clipId", "clip-blue", "layerOrder", 1),
                                    Map.of("sceneId", "scene-story", "shotId", "shot-gap", "clipId", "clip-blue-extra", "layerOrder", 0))));
            HttpResponse<String> rendered = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    JSON.writeValueAsString(requestBody), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(rendered.statusCode()).as(rendered.body()).isEqualTo(201);
            Map<String, Object> renderedView = read(rendered.body());
            String renderId = (String) renderedView.get("renderId");
            Map<String, Object> lineage = object(renderedView.get("lineage"));
            assertThat(lineage).containsEntry("storyboardPlanId", "saved-plan")
                    .containsEntry("storyboardPlanSemanticVersion", "v1")
                    .containsEntry("storyboardGapPolicy", "BLACK")
                    .containsEntry("storyboardRenderDisposition", "DEV_ONLY_PREVIEW")
                    .containsEntry("frameCount", 125);
            List<?> storyboardSceneGraphs = (List<?>) lineage.get("storyboardSceneGraphs");
            assertThat(storyboardSceneGraphs).hasSize(1);
            assertThat(storyboardSceneGraphs.get(0)).isEqualTo(Map.of(
                    "tenantId", TENANT, "projectId", fixture.projectId(), "sceneGraphId", "graph",
                    "semanticVersion", "graph-v1", "sceneId", "scene-story", "authoredSceneOrder", 0));
            assertThat(((List<?>) lineage.get("storyboardShots")).stream()
                    .map(value -> object(value).get("shotId")).toList())
                    .containsExactly("shot-red", "shot-blue", "shot-gap");
            assertThat(((List<?>) lineage.get("sources")).stream()
                    .map(value -> object(value).get("clipId")).toList())
                    .containsExactly("clip-blue-extra", "clip-blue", "clip-red");
            List<BufferedImage> frames = decodeGif(artifactBytes(runtime, renderId));
            assertThat(frames).hasSize(125);
            assertThat(frames.get(25).getRGB(16, 16)).as("explicit layerOrder puts red over blue in their overlap")
                    .isEqualTo(RED);
            assertThat(frames.get(50).getRGB(16, 16)).as("blue remains after red's authored interval ends")
                    .isEqualTo(BLUE);
            assertThat(frames.get(80).getRGB(16, 16)).as("authored gap remains black")
                    .isEqualTo(0xff000000);
            assertThat(frames.get(100).getRGB(16, 16)).as("the later shot starts at its authored time")
                    .isEqualTo(BLUE);
            assertThat(sourceReads).hasValue(2);
            assertThat(registrations).hasValue(1);

            // TEST_ONLY rights are revoked for the next exact render attempt. The real route and canonical
            // renderer must refuse before a source read or a second immutable output registration.
            rightsStatus.set(MediaSourceAuthorizationContracts.Status.DENIED);
            requestBody = new java.util.LinkedHashMap<>(requestBody);
            requestBody.put("requestId", "storyboard-plan-render-denied");
            HttpResponse<String> refused = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    JSON.writeValueAsString(requestBody), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
            assertThat(refused.body()).contains("SOURCE_USE_NOT_AUTHORIZED");
            assertThat(sourceReads).as("denied exact source rights prevent additional byte reads").hasValue(2);
            assertThat(registrations).as("denied exact source rights prevent another output registration").hasValue(1);
        } finally {
            server.stop(0);
            projects.close();
            runtime.close();
        }
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void rendersExactRevisionToDecodableArtifactReplaysDuplicateAndReopensAfterRestart() throws Exception {
        Path root = Files.createTempDirectory("media-dev-render-http-");
        InMemoryManagedStore projectStore = new InMemoryManagedStore();
        MediaRuntime runtime = runtime(root);
        HttpServer server = server(runtime, new MediaDevProjectTimelineRuntime(projectStore), null);
        String projectId;
        String renderId;
        String sha256;
        Map<String, Object> renderBody;
        try {
            String base = base(server);
            Fixture fixture = twoClipProject(base, runtime, "render-project-1");
            projectId = fixture.projectId();

            HttpResponse<String> first = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("render-1", fixture.revisionId()), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
            renderBody = read(first.body());
            assertThat(renderBody).containsEntry("replayed", false).containsEntry("scope", "DEV_ONLY");
            Map<String, Object> artifact = object(renderBody.get("artifact"));
            renderId = (String) renderBody.get("renderId");
            sha256 = (String) artifact.get("sha256");
            assertThat(artifact).containsEntry("contentType", "image/gif")
                    .containsEntry("artifactVersionId",
                            runtime.artifact(TENANT, PRINCIPAL, renderId).orElseThrow().versionId());
            Map<String, Object> lineage = object(renderBody.get("lineage"));
            assertThat(lineage).containsEntry("projectId", projectId)
                    .containsEntry("revisionId", fixture.revisionId())
                    .containsEntry("timelineId", "timeline-main")
                    .containsEntry("engine", MediaDevProjectRenderRuntime.ENGINE)
                    .containsEntry("frameCount", 20);
            List<?> sources = (List<?>) lineage.get("sources");
            assertThat(sources).hasSize(2);
            assertThat(object(sources.get(0))).containsEntry("artifactId", fixture.redArtifact().artifactId())
                    .containsEntry("artifactVersionId", fixture.redArtifact().versionId())
                    .containsEntry("startFrame", 0).containsEntry("endFrameExclusive", 10);

            // Independent decode of the registered bytes, read back through the canonical artifact store.
            List<BufferedImage> frames = decodeGif(artifactBytes(runtime, renderId));
            assertThat(frames).hasSize(20);
            assertThat(frames.get(0).getWidth()).isEqualTo(32);
            assertThat(frames.get(0).getHeight()).isEqualTo(24);
            assertThat(frames.get(5).getRGB(16, 12)).isEqualTo(RED);
            assertThat(frames.get(15).getRGB(16, 12)).isEqualTo(BLUE);

            HttpResponse<String> duplicate = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("render-1", fixture.revisionId()), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(duplicate.statusCode()).as(duplicate.body()).isEqualTo(200);
            assertThat(read(duplicate.body())).containsEntry("renderId", renderId).containsEntry("replayed", true);

            // Same requestId reused for a different revision is a conflict, never a second output.
            HttpResponse<String> reuse = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    JSON.writeValueAsString(Map.of("requestId", "render-1", "revisionId", fixture.revisionId(),
                            "timelineId", "timeline-main", "width", 16, "height", 12, "framesPerSecond", 10)),
                    PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(reuse.statusCode()).as(reuse.body()).isEqualTo(409);
            HttpResponse<String> noTimeline = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("render-initial", fixture.initialRevisionId()), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(noTimeline.statusCode()).isEqualTo(422);
            assertThat(noTimeline.body()).contains("TIMELINE_NOT_FOUND");
        } finally {
            server.stop(0);
            runtime.close();
        }

        // Restart: a fresh runtime over the same durable artifact root reopens the same media.
        MediaRuntime restarted = runtime(root);
        HttpServer again = server(restarted, new MediaDevProjectTimelineRuntime(projectStore), null);
        try {
            String base = base(again);
            HttpResponse<String> reopened = send(base, "GET",
                    "/dev/v1/projects/" + projectId + "/renders/" + renderId, null, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(reopened.statusCode()).as(reopened.body()).isEqualTo(200);
            Map<String, Object> view = read(reopened.body());
            assertThat(object(view.get("artifact"))).containsEntry("sha256", sha256);
            assertThat(view.get("lineage")).isEqualTo(renderBody.get("lineage"));
            assertThat(decodeGif(artifactBytes(restarted, renderId))).hasSize(20);

            String revisionId = (String) object(renderBody.get("lineage")).get("revisionId");
            HttpResponse<String> retryAfterRestart = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("render-1", revisionId), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(retryAfterRestart.statusCode()).as(retryAfterRestart.body()).isEqualTo(200);
            assertThat(read(retryAfterRestart.body())).containsEntry("renderId", renderId);

            // Denied: another principal, missing artifact permissions, and an unrelated artifact id.
            assertThat(send(base, "GET", "/dev/v1/projects/" + projectId + "/renders/" + renderId, null,
                    OTHER, RENDER_PERMISSIONS).statusCode()).isIn(403, 404);
            assertThat(send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("render-other", revisionId), OTHER, RENDER_PERMISSIONS).statusCode()).isIn(403, 404);
            Set<String> projectOnly = Set.of("media:project:dev:read", "media:project:dev:write");
            HttpResponse<String> noArtifactPermission = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("render-2", revisionId), PRINCIPAL, projectOnly);
            assertThat(noArtifactPermission.statusCode()).isEqualTo(403);
            assertThat(send(base, "GET", "/dev/v1/projects/" + projectId + "/renders/not-a-render", null,
                    PRINCIPAL, RENDER_PERMISSIONS).statusCode()).isEqualTo(404);
        } finally {
            again.stop(0);
            restarted.close();
        }
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void interruptedOrFailedRegistrationIsTypedAndResumesToTheSameArtifact() throws Exception {
        Path root = Files.createTempDirectory("media-dev-render-interrupt-");
        InMemoryManagedStore projectStore = new InMemoryManagedStore();
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(projectStore);
        AtomicInteger attempts = new AtomicInteger();
        MediaDevProjectRenderRuntime.OutputRegistrar crashBeforeComplete = (context, request, key, bytes) -> {
            attempts.incrementAndGet();
            var session = runtime.beginUpload(request, key);
            // Same canonical chunk boundary as the real registrar: process loss after durable append.
            runtime.appendChunk(request.tenantId(), request.principalId(), session.uploadId(), 0, java.util.Arrays.copyOf(bytes,
                    Math.min(bytes.length, runtime.config().maximumChunkBytes())));
            throw new IllegalStateException("simulated process loss before completion");
        };
        HttpServer failing = server(runtime, projects,
                new MediaDevProjectRenderRuntime(runtime, projects, crashBeforeComplete));
        Fixture fixture;
        try {
            fixture = twoClipProject(base(failing), runtime, "render-project-2");
            HttpResponse<String> failed = send(base(failing), "POST",
                    "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    renderRequest("render-resume", fixture.revisionId()), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(failed.statusCode()).as(failed.body()).isEqualTo(502);
            assertThat(failed.body()).contains("RENDER_REGISTRATION_FAILED");
            assertThat(attempts).hasValue(1);
        } finally {
            failing.stop(0);
        }
        // Canonical registrar on the same runtime resumes the open upload (verified chunk replay) and completes.
        HttpServer healthy = server(runtime, projects, null);
        try {
            HttpResponse<String> resumed = send(base(healthy), "POST",
                    "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    renderRequest("render-resume", fixture.revisionId()), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(resumed.statusCode()).as(resumed.body()).isEqualTo(201);
            Map<String, Object> body = read(resumed.body());
            assertThat(body).containsEntry("replayed", false);
            assertThat(decodeGif(artifactBytes(runtime, (String) body.get("renderId")))).hasSize(20);
            HttpResponse<String> replay = send(base(healthy), "POST",
                    "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    renderRequest("render-resume", fixture.revisionId()), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(read(replay.body())).containsEntry("renderId", body.get("renderId"))
                    .containsEntry("replayed", true);
        } finally {
            healthy.stop(0);
            runtime.close();
        }
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void unsupportedTracksAndSourcesReturnTypedErrorsWithoutAnOutput() throws Exception {
        Path root = Files.createTempDirectory("media-dev-render-unsupported-");
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(runtime, projects, null);
        try {
            String base = base(server);
            MediaArtifact video = upload(runtime, "clip.mov", "video/quicktime",
                    "not-an-image".getBytes(StandardCharsets.UTF_8), "unsupported-source");
            String projectId = createProject(base, "unsupported-project");
            String head = currentHead(base, projectId);
            head = edit(base, projectId, null, head, List.of(), true);
            head = edit(base, projectId, "timeline-main", head, List.of(
                    Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                    Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                            "trackKind", "VIDEO", "order", 0),
                    Map.of("type", "addTrack", "trackId", "audio-main", "sceneId", "scene-main",
                            "trackKind", "AUDIO", "order", 1)), false);

            HttpResponse<String> empty = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("empty", head), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(empty.statusCode()).isEqualTo(422);
            assertThat(empty.body()).contains("RENDER_EMPTY_TIMELINE");

            String withVideo = edit(base, projectId, "timeline-main", head, List.of(
                    putClip("clip-video", "video-main", video, 0, 24)), false);
            HttpResponse<String> notImage = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("not-image", withVideo), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(notImage.statusCode()).isEqualTo(422);
            assertThat(notImage.body()).contains("SOURCE_FORMAT_NOT_SUPPORTED");

            MediaArtifact png = upload(runtime, "red.png", "image/png", png(RED), "audio-track-source");
            String withAudio = edit(base, projectId, "timeline-main", withVideo, List.of(
                    Map.of("type", "removeClip", "clipId", "clip-video"),
                    putClip("clip-audio", "audio-main", png, 0, 24)), false);
            HttpResponse<String> audioTrack = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("audio-track", withAudio), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(audioTrack.statusCode()).isEqualTo(422);
            assertThat(audioTrack.body()).contains("TRACK_KIND_NOT_SUPPORTED");

            String tooLong = edit(base, projectId, "timeline-main", withAudio, List.of(
                    Map.of("type", "removeClip", "clipId", "clip-audio"),
                    putClip("clip-long", "video-main", png, 0, 24 * 30)), false);
            HttpResponse<String> limit = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    renderRequest("too-long", tooLong), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(limit.statusCode()).isEqualTo(422);
            assertThat(limit.body()).contains("RENDER_LIMIT_EXCEEDED");

            HttpResponse<String> badFps = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders",
                    JSON.writeValueAsString(Map.of("requestId", "bad-fps", "revisionId", head,
                            "timelineId", "timeline-main", "width", 32, "height", 24, "framesPerSecond", 30)),
                    PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(badFps.statusCode()).isEqualTo(400);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    void videoAudioCaptionRenderReplaysAfterRuntimeRestart() throws Exception {
        String ffmpeg = tool("GHATANA_MEDIA_FFMPEG");
        String ffprobe = tool("GHATANA_MEDIA_FFPROBE");
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null && ffprobe != null,
                "set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE to runnable absolute tool paths");
        Path asset = null;
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("examples/media-reference-pack/j16-animated-stock-v3/source.mp4");
            if (Files.isRegularFile(candidate)) { asset = candidate; break; }
        }
        assertThat(asset).as("authored J16 video fixture").isNotNull();
        Path root = Files.createTempDirectory("media-render-video-replay-");
        var status = new AtomicReference<>(MediaSourceAuthorizationContracts.Status.ALLOWED);
        var store = new InMemoryManagedStore();
        var tools = Map.of(MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg,
                MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe);
        MediaRuntime runtime = runtimeWithTestOnlyProjectRenderAuthority(root, status);
        var projects = new MediaDevProjectTimelineRuntime(store);
        HttpServer server = server(runtime, projects, new MediaDevProjectRenderRuntime(runtime, projects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), MediaDevProjectRenderRuntime.mp4RendererFrom(tools)));
        String projectId;
        String body;
        Map<String, Object> first;
        try {
            String base = base(server);
            MediaArtifact video = upload(runtime, "source.mp4", "video/mp4", Files.readAllBytes(asset), "video-replay-source");
            MediaArtifact audio = upload(runtime, "audio.wav", "audio/wav", toneWav(48_000, 1), "video-replay-audio");
            MediaArtifact caption = upload(runtime, "captions.vtt", "text/vtt",
                    "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nCaption\n".getBytes(StandardCharsets.UTF_8), "video-replay-caption");
            projectId = createProject(base, "video-replay-project");
            String head = edit(base, projectId, null, currentHead(base, projectId), List.of(), true);
            head = edit(base, projectId, "timeline-main", head, List.of(
                    Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                    Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main", "trackKind", "VIDEO", "order", 0),
                    Map.of("type", "addTrack", "trackId", "audio-main", "sceneId", "scene-main", "trackKind", "AUDIO", "order", 1),
                    Map.of("type", "addTrack", "trackId", "caption-main", "sceneId", "scene-main", "trackKind", "CAPTION", "order", 2)), false);
            List<Map<String, Object>> clips = new java.util.ArrayList<>();
            for (var entry : Map.of("video-main", video, "audio-main", audio, "caption-main", caption).entrySet()) {
                clips.add(Map.of("type", "putClip", "clip", Map.of("clipId", "clip-" + entry.getKey(),
                        "sceneId", "scene-main", "trackId", entry.getKey(), "source", Map.of("artifactId", entry.getValue().artifactId(),
                                "artifactVersionId", entry.getValue().versionId()), "sourceIn", time(0, "SOURCE_PRESENTATION"),
                        "sourceOut", time(24, "SOURCE_PRESENTATION"), "storyStart", time(0, "STORY"), "storyDuration", time(24, "STORY"))));
            }
            head = edit(base, projectId, "timeline-main", head, clips, false);
            body = JSON.writeValueAsString(Map.of("requestId", "video-replay", "revisionId", head,
                    "timelineId", "timeline-main", "width", 320, "height", 180, "framesPerSecond", 10, "format", "mp4"));
            HttpResponse<String> response = send(base, "POST", "/dev/v1/projects/" + projectId + "/renders", body, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
            first = read(response.body());
            assertThat(object(first.get("lineage"))).containsEntry("format", "mp4")
                    .containsEntry("framesPerSecond", 10);
        } finally {
            server.stop(0);
            runtime.close();
        }
        MediaRuntime restarted = runtimeWithTestOnlyProjectRenderAuthority(root, status);
        var reopenedProjects = new MediaDevProjectTimelineRuntime(store);
        HttpServer again = server(restarted, reopenedProjects, new MediaDevProjectRenderRuntime(restarted, reopenedProjects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(restarted), MediaDevProjectRenderRuntime.mp4RendererFrom(tools)));
        try {
            HttpResponse<String> replay = send(base(again), "POST", "/dev/v1/projects/" + projectId + "/renders", body,
                    PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("renderId", first.get("renderId"))
                    .containsEntry("lineage", first.get("lineage"));
        } finally {
            again.stop(0);
            restarted.close();
        }
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void mp4RenderMuxesStillsAndNarrationVerifiesWithFfprobeAndReplaysDeterministically() throws Exception {
        String ffmpeg = tool("GHATANA_MEDIA_FFMPEG");
        String ffprobe = tool("GHATANA_MEDIA_FFPROBE");
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null && ffprobe != null,
                "set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE to runnable absolute tool paths");
        Path root = Files.createTempDirectory("media-dev-render-mp4-");
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        var renderer = MediaDevProjectRenderRuntime.mp4RendererFrom(Map.of(
                MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg, MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe));
        HttpServer server = server(runtime, projects, new MediaDevProjectRenderRuntime(runtime, projects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), renderer));
        try {
            String base = base(server);
            Fixture fixture = twoClipProject(base, runtime, "mp4-project");
            MediaArtifact narration = upload(runtime, "narration.wav", "audio/wav", toneWav(48_000, 2), "mp4-narration");
            String head = edit(base, fixture.projectId(), "timeline-main", fixture.revisionId(), List.of(
                    Map.of("type", "addTrack", "trackId", "audio-main", "sceneId", "scene-main",
                            "trackKind", "AUDIO", "order", 1),
                    Map.of("type", "putClip", "clip", Map.of(
                            "clipId", "clip-narration", "sceneId", "scene-main", "trackId", "audio-main",
                            "source", Map.of("artifactId", narration.artifactId(),
                                    "artifactVersionId", narration.versionId()),
                            "sourceIn", time(0, "SOURCE_PRESENTATION"), "sourceOut", time(48, "SOURCE_PRESENTATION"),
                            "storyStart", time(0, "STORY"), "storyDuration", time(48, "STORY")))), false);
            String body = JSON.writeValueAsString(Map.of("requestId", "mp4-1", "revisionId", head,
                    "timelineId", "timeline-main", "width", 32, "height", 24, "framesPerSecond", 10, "format", "mp4"));
            HttpResponse<String> rendered = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    body, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(rendered.statusCode()).as(rendered.body()).isEqualTo(201);
            Map<String, Object> view = read(rendered.body());
            assertThat(object(view.get("artifact"))).containsEntry("contentType", "video/mp4");
            Map<String, Object> lineage = object(view.get("lineage"));
            assertThat(lineage).containsEntry("format", "mp4")
                    .containsEntry("engine", MediaDevProjectRenderRuntime.MP4_ENGINE);
            assertThat(object(lineage.get("encoding"))).containsEntry("videoCodec", "h264")
                    .containsEntry("audioCodec", "aac").containsEntry("videoPtsExact", true);
            assertThat((List<?>) lineage.get("sources")).hasSize(3);

            // Independent verification of the registered bytes with ffprobe/ffmpeg.
            String renderId = (String) view.get("renderId");
            Path mp4 = Files.createTempFile(root, "render-", ".mp4");
            Files.write(mp4, artifactBytes(runtime, renderId));
            String probe = run(ffprobe, "-v", "error", "-show_entries", "stream=codec_name:format=duration",
                    "-of", "default=nw=1", mp4.toString());
            assertThat(probe).contains("codec_name=h264", "codec_name=aac");
            double duration = Double.parseDouble(probe.lines().filter(l -> l.startsWith("duration="))
                    .findFirst().orElseThrow().substring("duration=".length()));
            assertThat(duration).isBetween(1.9, 2.1);
            // Each still is exactly one held frame: PTS 0 (red) then PTS 1 s (blue).
            String pts = run(ffprobe, "-v", "error", "-select_streams", "v:0", "-show_entries", "frame=pts_time",
                    "-of", "csv=p=0", mp4.toString());
            assertThat(pts.lines().map(l -> l.strip().replaceAll(",+$", "")).filter(l -> !l.isEmpty()).map(Double::parseDouble).toList())
                    .containsExactly(0.0, 1.0);
            assertThat(decodedFrameColors(ffmpeg, mp4, root)).containsExactly("red", "blue");

            HttpResponse<String> replay = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    body, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("renderId", renderId).containsEntry("replayed", true);

            HttpResponse<String> odd = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    JSON.writeValueAsString(Map.of("requestId", "mp4-odd", "revisionId", head,
                            "timelineId", "timeline-main", "width", 33, "height", 24, "framesPerSecond", 10,
                            "format", "mp4")), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(odd.statusCode()).isEqualTo(422);
            assertThat(odd.body()).contains("RENDER_UNSUPPORTED_FRAME_GEOMETRY");
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void mp4WithoutConfiguredCodecIsTypedUnavailableAndUnknownFormatIsRejected() throws Exception {
        Path root = Files.createTempDirectory("media-dev-render-mp4-off-");
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = server(runtime, projects, new MediaDevProjectRenderRuntime(runtime, projects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), null));
        try {
            String base = base(server);
            Fixture fixture = twoClipProject(base, runtime, "mp4-off-project");
            HttpResponse<String> unavailable = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    JSON.writeValueAsString(Map.of("requestId", "mp4-off", "revisionId", fixture.revisionId(),
                            "timelineId", "timeline-main", "width", 32, "height", 24, "framesPerSecond", 10,
                            "format", "mp4")), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
            assertThat(unavailable.body()).contains("RENDER_CODEC_UNAVAILABLE");
            HttpResponse<String> unknown = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    JSON.writeValueAsString(Map.of("requestId", "webm", "revisionId", fixture.revisionId(),
                            "timelineId", "timeline-main", "width", 32, "height", 24, "framesPerSecond", 10,
                            "format", "webm")), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(unknown.statusCode()).isEqualTo(400);
            assertThatThrownBy(() -> MediaDevProjectRenderRuntime.mp4RendererFrom(Map.of(
                    MediaDevProjectRenderRuntime.FFMPEG_ENV, "ffmpeg", MediaDevProjectRenderRuntime.FFPROBE_ENV, "ffprobe")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("absolute");
            assertThat(MediaDevProjectRenderRuntime.mp4RendererFrom(Map.of())).isNull();
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    private static Map<String, Object> audioClip(String clipId, String trackId, MediaArtifact artifact,
                                                 long sourceTicks, long startTicks, long durationTicks) {
        return Map.of("type", "putClip", "clip", Map.of(
                "clipId", clipId, "sceneId", "scene-main", "trackId", trackId,
                "source", Map.of("artifactId", artifact.artifactId(), "artifactVersionId", artifact.versionId()),
                "sourceIn", time(0, "SOURCE_PRESENTATION"), "sourceOut", time(sourceTicks, "SOURCE_PRESENTATION"),
                "storyStart", time(startTicks, "STORY"), "storyDuration", time(durationTicks, "STORY")));
    }

    private static byte[] pcmWav(int sampleRate, int channels, double seconds, double hz) {
        int frames = (int) Math.round(sampleRate * seconds);
        java.nio.ByteBuffer wav = java.nio.ByteBuffer.allocate(44 + frames * channels * 2)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + frames * channels * 2)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) channels).putInt(sampleRate).putInt(sampleRate * channels * 2)
                .putShort((short) (channels * 2)).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(frames * channels * 2);
        for (int i = 0; i < frames; i++) {
            short v = (short) Math.round(8_000 * Math.sin(2 * Math.PI * hz * i / sampleRate));
            for (int c = 0; c < channels; c++) wav.putShort(v);
        }
        return wav.array();
    }

    /** Decodes the MP4 audio with FFmpeg to mono 48 kHz s16le and returns the samples. */
    private static short[] decodedAudio(String ffmpeg, Path mp4) throws Exception {
        Process p = new ProcessBuilder(ffmpeg, "-v", "error", "-i", mp4.toString(), "-map", "0:a:0", "-f", "s16le",
                "-ac", "1", "-ar", "48000", "-").start();
        byte[] pcm = p.getInputStream().readAllBytes();
        assertThat(p.waitFor()).isZero();
        short[] out = new short[pcm.length / 2];
        java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out);
        return out;
    }

    private static double rms(short[] pcm, double from, double to) {
        int a = (int) (from * 48_000), z = Math.min((int) (to * 48_000), pcm.length);
        double sum = 0;
        for (int i = a; i < z; i++) sum += (double) pcm[i] * pcm[i];
        return Math.sqrt(sum / Math.max(1, z - a));
    }

    /** Goertzel amplitude of one frequency in [from, to) seconds (peak-equivalent sample units). */
    private static double toneAmplitude(short[] pcm, double from, double to, double hz) {
        int a = (int) (from * 48_000), z = Math.min((int) (to * 48_000), pcm.length);
        double re = 0, im = 0;
        for (int i = a; i < z; i++) {
            double ph = 2 * Math.PI * hz * (i - a) / 48_000.0;
            re += pcm[i] * Math.cos(ph);
            im -= pcm[i] * Math.sin(ph);
        }
        return 2 * Math.sqrt(re * re + im * im) / Math.max(1, z - a);
    }

    private static Map<String, Object> captionClip(String clipId, String trackId, MediaArtifact vtt,
                                                   long sourceInTicks, long sourceOutTicks, long startTicks,
                                                   long durationTicks) {
        return Map.of("type", "putClip", "clip", Map.of(
                "clipId", clipId, "sceneId", "scene-main", "trackId", trackId,
                "source", Map.of("artifactId", vtt.artifactId(), "artifactVersionId", vtt.versionId()),
                "sourceIn", time(sourceInTicks, "SOURCE_PRESENTATION"),
                "sourceOut", time(sourceOutTicks, "SOURCE_PRESENTATION"),
                "storyStart", time(startTicks, "STORY"), "storyDuration", time(durationTicks, "STORY")));
    }

    private static String captionHead(String base, Fixture fixture, int captionTracks,
                                      List<Map<String, Object>> clipEdits) throws Exception {
        List<Map<String, Object>> edits = new java.util.ArrayList<>();
        for (int i = 0; i < captionTracks; i++) {
            edits.add(Map.of("type", "addTrack", "trackId", "caption-" + i, "sceneId", "scene-main",
                    "trackKind", "CAPTION", "order", i + 1));
        }
        String head = edit(base, fixture.projectId(), "timeline-main", fixture.revisionId(), edits, false);
        return edit(base, fixture.projectId(), "timeline-main", head, clipEdits, false);
    }

    private static final String CUES = "\uFEFFWEBVTT - fixture\n\nNOTE not a cue\nstill the note\n\n"
            + "STYLE\n::cue { color: red }\n\n"
            + "00:00.000 --> 00:00.200\nbefore\n\n"
            + "straddle\n00:00.300 --> 00:00.600\nstraddles in\n\n"
            + "00:00.700 --> 00:00.900\nearly\n\n"
            + "00:01.000 --> 00:01.600\nTom & Jerry\nsecond line\n\n"
            + "00:02.000 --> 00:02.400\ntail\n";

    /** Independent extraction of the first subtitle stream as SRT: [startMs, endMs, text] per cue. */
    private static List<Object[]> extractedCues(String ffmpeg, Path mp4, Path root) throws Exception {
        Path srt = root.resolve("extracted.srt");
        run(ffmpeg, "-v", "error", "-y", "-i", mp4.toString(), "-map", "0:s:0", "-f", "srt", srt.toString());
        List<Object[]> cues = new java.util.ArrayList<>();
        for (String block : Files.readString(srt).replace("\r\n", "\n").trim().split("\n\n")) {
            String[] lines = block.split("\n", 3);
            var m = java.util.regex.Pattern.compile(
                    "(\\d+):(\\d+):(\\d+),(\\d+) --> (\\d+):(\\d+):(\\d+),(\\d+)").matcher(lines[1]);
            assertThat(m.matches()).as(lines[1]).isTrue();
            long start = ((Long.parseLong(m.group(1)) * 60 + Long.parseLong(m.group(2))) * 60
                    + Long.parseLong(m.group(3))) * 1000 + Long.parseLong(m.group(4));
            long end = ((Long.parseLong(m.group(5)) * 60 + Long.parseLong(m.group(6))) * 60
                    + Long.parseLong(m.group(7))) * 1000 + Long.parseLong(m.group(8));
            cues.add(new Object[] {start, end, lines[2]});
        }
        return cues;
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void mp4RendersCaptionClipAsMovTextWithShiftedClippedCuesAndLineage() throws Exception {
        String ffmpeg = tool("GHATANA_MEDIA_FFMPEG");
        String ffprobe = tool("GHATANA_MEDIA_FFPROBE");
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null && ffprobe != null,
                "set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE to runnable absolute tool paths");
        Path root = Files.createTempDirectory("media-dev-render-captions-");
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        var renderer = MediaDevProjectRenderRuntime.mp4RendererFrom(Map.of(
                MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg, MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe));
        HttpServer server = server(runtime, projects, new MediaDevProjectRenderRuntime(runtime, projects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), renderer));
        try {
            String base = base(server);
            Fixture fixture = twoClipProject(base, runtime, "caption-project");
            MediaArtifact vtt = upload(runtime, "cues.vtt", "text/vtt", CUES.getBytes(StandardCharsets.UTF_8), "cap-vtt");
            // Source window [0.5s, 1.5s) of the file lands at story [1.0s, 2.0s) of a 2 s timeline.
            String head = captionHead(base, fixture, 1, List.of(captionClip("clip-cap", "caption-0", vtt, 12, 36, 24, 24)));
            String body = mp4Body("caption-1", head);
            HttpResponse<String> rendered = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    body, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(rendered.statusCode()).as(rendered.body()).isEqualTo(201);
            Map<String, Object> view = read(rendered.body());
            Map<String, Object> lineage = object(view.get("lineage"));
            List<?> sources = (List<?>) lineage.get("sources");
            assertThat(sources).hasSize(3);
            Map<String, Object> captionSource = object(sources.get(2));
            assertThat(captionSource).containsEntry("clipId", "clip-cap").containsEntry("trackKind", "CAPTION")
                    .containsEntry("artifactId", vtt.artifactId()).containsEntry("artifactVersionId", vtt.versionId())
                    .containsEntry("sourceSha256", vtt.sha256()).containsEntry("sourceCueCount", 5)
                    .containsEntry("cueCount", 3);

            Path mp4 = Files.createTempFile(root, "caption-", ".mp4");
            Files.write(mp4, artifactBytes(runtime, (String) view.get("renderId")));
            assertThat(run(ffprobe, "-v", "error", "-select_streams", "s", "-show_entries", "stream=codec_name",
                    "-of", "csv=p=0", mp4.toString()).trim()).isEqualTo("mov_text");
            List<Object[]> cues = extractedCues(ffmpeg, mp4, root);
            assertThat(cues).hasSize(3);
            assertThat(cues.get(0)).containsExactly(1_000L, 1_100L, "straddles in");
            assertThat(cues.get(1)).containsExactly(1_200L, 1_400L, "early");
            assertThat(cues.get(2)).containsExactly(1_500L, 2_000L, "Tom & Jerry\nsecond line");

            HttpResponse<String> replay = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    body, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("renderId", view.get("renderId"));

            // GIF has no caption support: typed, unchanged.
            HttpResponse<String> gif = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    renderRequest("caption-gif", head), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(gif.statusCode()).isEqualTo(422);
            assertThat(gif.body()).contains("TRACK_KIND_NOT_SUPPORTED");
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void mp4CaptionInputsThatDoNotFitAreTyped422WithoutApproximation() throws Exception {
        String ffmpeg = tool("GHATANA_MEDIA_FFMPEG");
        String ffprobe = tool("GHATANA_MEDIA_FFPROBE");
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null && ffprobe != null,
                "set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE to runnable absolute tool paths");
        Path root = Files.createTempDirectory("media-dev-render-captions-bad-");
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        var renderer = MediaDevProjectRenderRuntime.mp4RendererFrom(Map.of(
                MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg, MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe));
        HttpServer server = server(runtime, projects, new MediaDevProjectRenderRuntime(runtime, projects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), renderer));
        try {
            String base = base(server);
            MediaArtifact good = upload(runtime, "good.vtt", "text/vtt",
                    "WEBVTT\n\n00:00.000 --> 00:00.500\nhello\n".getBytes(StandardCharsets.UTF_8), "bad-good");
            MediaArtifact plain = upload(runtime, "notes.txt", "text/plain",
                    "WEBVTT\n\n00:00.000 --> 00:00.500\nhello\n".getBytes(StandardCharsets.UTF_8), "bad-plain");
            MediaArtifact inverted = upload(runtime, "inverted.vtt", "text/vtt",
                    "WEBVTT\n\n00:00.500 --> 00:00.500\nhello\n".getBytes(StandardCharsets.UTF_8), "bad-inverted");
            MediaArtifact badTiming = upload(runtime, "timing.vtt", "text/vtt",
                    "WEBVTT\n\n00:0.000 --> 00:00.500\nhello\n".getBytes(StandardCharsets.UTF_8), "bad-timing");
            MediaArtifact markup = upload(runtime, "markup.vtt", "text/vtt",
                    "WEBVTT\n\n00:00.000 --> 00:00.500\n<b>hello</b>\n".getBytes(StandardCharsets.UTF_8), "bad-markup");

            expectCaptionRefusal(base, runtime, "plain", List.of(captionClip("c", "caption-0", plain, 0, 12, 0, 12)),
                    1, "SOURCE_FORMAT_NOT_SUPPORTED");
            expectCaptionRefusal(base, runtime, "inverted", List.of(captionClip("c", "caption-0", inverted, 0, 12, 0, 12)),
                    1, "CAPTION_WEBVTT_MALFORMED");
            expectCaptionRefusal(base, runtime, "timing", List.of(captionClip("c", "caption-0", badTiming, 0, 12, 0, 12)),
                    1, "CAPTION_WEBVTT_MALFORMED");
            expectCaptionRefusal(base, runtime, "markup", List.of(captionClip("c", "caption-0", markup, 0, 12, 0, 12)),
                    1, "CAPTION_MARKUP_NOT_SUPPORTED");
            expectCaptionRefusal(base, runtime, "retime", List.of(captionClip("c", "caption-0", good, 0, 24, 0, 12)),
                    1, "CAPTION_RETIMING_NOT_SUPPORTED");
            expectCaptionRefusal(base, runtime, "overlap", List.of(
                    captionClip("c1", "caption-0", good, 0, 12, 0, 12),
                    captionClip("c2", "caption-1", good, 0, 12, 6, 12)), 2, "CAPTION_CLIPS_OVERLAP");
            // storyStart 1 tick (1/24 s) with sourceIn 0: every mapped cue time is 1/24 s + whole ms.
            expectCaptionRefusal(base, runtime, "msexact", List.of(captionClip("c", "caption-0", good, 0, 12, 1, 12)),
                    1, "CAPTION_TIME_NOT_MS_EXACT");
            // Adjacent (touching) caption clips are not overlapping.
            Fixture adjacentFixture = twoClipProject(base, runtime, "cap-adjacent");
            String adjacent = captionHead(base, adjacentFixture, 2, List.of(
                    captionClip("a1", "caption-0", good, 0, 12, 0, 12),
                    captionClip("a2", "caption-1", good, 0, 12, 12, 12)));
            HttpResponse<String> ok = send(base, "POST", "/dev/v1/projects/" + adjacentFixture.projectId() + "/renders",
                    mp4Body("adjacent", adjacent), PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    private static void expectCaptionRefusal(String base, MediaRuntime runtime, String name,
                                             List<Map<String, Object>> clips, int tracks, String code) throws Exception {
        Fixture fixture = twoClipProject(base, runtime, "cap-refuse-" + name);
        String head = captionHead(base, fixture, tracks, clips);
        HttpResponse<String> response = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                mp4Body("refuse-" + name, head), PRINCIPAL, RENDER_PERMISSIONS);
        assertThat(response.statusCode()).as(name + ": " + response.body()).isEqualTo(422);
        assertThat(response.body()).as(name).contains(code);
    }

    private String mp4Head(String base, Fixture fixture, List<Map<String, Object>> clipEdits, int audioTracks)
            throws Exception {
        List<Map<String, Object>> edits = new java.util.ArrayList<>();
        for (int i = 0; i < audioTracks; i++) {
            edits.add(Map.of("type", "addTrack", "trackId", "audio-" + i, "sceneId", "scene-main",
                    "trackKind", "AUDIO", "order", i + 1));
        }
        String head = edit(base, fixture.projectId(), "timeline-main", fixture.revisionId(), edits, false);
        return edit(base, fixture.projectId(), "timeline-main", head, clipEdits, false);
    }

    private static String mp4Body(String requestId, String head) throws Exception {
        return JSON.writeValueAsString(Map.of("requestId", requestId, "revisionId", head,
                "timelineId", "timeline-main", "width", 32, "height", 24, "framesPerSecond", 10, "format", "mp4"));
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void mp4MixesSeveralAudioClipsWithExactPlacementAndRecordsLineage() throws Exception {
        String ffmpeg = tool("GHATANA_MEDIA_FFMPEG");
        String ffprobe = tool("GHATANA_MEDIA_FFPROBE");
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null && ffprobe != null,
                "set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE to runnable absolute tool paths");
        Path root = Files.createTempDirectory("media-dev-render-mix-");
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        var renderer = MediaDevProjectRenderRuntime.mp4RendererFrom(Map.of(
                MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg, MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe));
        HttpServer server = server(runtime, projects, new MediaDevProjectRenderRuntime(runtime, projects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), renderer));
        try {
            String base = base(server);
            Fixture fixture = twoClipProject(base, runtime, "mix-project");
            MediaArtifact a = upload(runtime, "a.wav", "audio/wav", pcmWav(48_000, 2, 1.0, 440), "mix-a");
            MediaArtifact b = upload(runtime, "b.wav", "audio/wav", pcmWav(48_000, 2, 0.5, 1_000), "mix-b");
            MediaArtifact c = upload(runtime, "c.wav", "audio/wav", pcmWav(48_000, 2, 0.5, 2_000), "mix-c");
            // timeline 2 s: A 440 Hz [0,1.0); B 1 kHz [0.5,1.0) overlapping A on another track; C 2 kHz [1.5,2.0)
            String head = mp4Head(base, fixture, List.of(
                    audioClip("clip-a", "audio-0", a, 24, 0, 24),
                    audioClip("clip-b", "audio-1", b, 12, 12, 12),
                    audioClip("clip-c", "audio-1", c, 12, 36, 12)), 2);
            // clip-b starts at story tick 12 = 0.5 s; adjust expectation accordingly below
            String body = mp4Body("mix-1", head);
            HttpResponse<String> rendered = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    body, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(rendered.statusCode()).as(rendered.body()).isEqualTo(201);
            Map<String, Object> view = read(rendered.body());
            Map<String, Object> lineage = object(view.get("lineage"));
            assertThat((List<?>) lineage.get("sources")).hasSize(5);
            assertThat(object(lineage.get("encoding"))).containsEntry("audioCodec", "aac")
                    .containsEntry("videoPtsExact", true);
            Map<String, Object> mix = object(lineage.get("audioMix"));
            assertThat(mix).containsEntry("engine", "production.audio.PcmStemMixer")
                    .containsEntry("sampleRate", 48_000).containsEntry("channels", 2)
                    .containsEntry("frameCount", 96_000).containsEntry("timelineDurationSeconds", "2/1");
            assertThat((String) mix.get("mixedWavSha256")).matches("[0-9a-f]{64}");
            assertThat(object(mix.get("rightsDecision"))).containsEntry("productionGrant", false);
            List<Map<String, Object>> mixClips = new java.util.ArrayList<>();
            for (Object entry : (List<?>) mix.get("clips")) mixClips.add(object(entry));
            assertThat(mixClips).hasSize(3);
            assertThat(mixClips.get(0)).containsEntry("clipId", "clip-a").containsEntry("artifactId", a.artifactId())
                    .containsEntry("artifactVersionId", a.versionId()).containsEntry("storyOffsetSeconds", "0/1")
                    .containsEntry("storyOffsetFrames", 0).containsEntry("gain", 1.0);
            assertThat(mixClips.get(1)).containsEntry("artifactVersionId", b.versionId())
                    .containsEntry("storyOffsetSeconds", "1/2").containsEntry("storyOffsetFrames", 24_000);
            assertThat(mixClips.get(2)).containsEntry("artifactVersionId", c.versionId())
                    .containsEntry("storyOffsetSeconds", "3/2").containsEntry("storyOffsetFrames", 72_000);

            Path mp4 = Files.createTempFile(root, "mix-", ".mp4");
            Files.write(mp4, artifactBytes(runtime, (String) view.get("renderId")));
            short[] pcm = decodedAudio(ffmpeg, mp4);
            assertThat(pcm.length / 48_000.0).isBetween(1.9, 2.1);
            // window 0.1-0.4: only A; 0.6-0.9: A and B; 1.1-1.4: silence; 1.6-1.9: only C
            assertThat(toneAmplitude(pcm, 0.1, 0.4, 440)).isBetween(6_000.0, 10_000.0);
            assertThat(toneAmplitude(pcm, 0.1, 0.4, 1_000)).isLessThan(500.0);
            assertThat(toneAmplitude(pcm, 0.6, 0.9, 440)).isBetween(5_500.0, 10_500.0);
            assertThat(toneAmplitude(pcm, 0.6, 0.9, 1_000)).isBetween(5_500.0, 10_500.0);
            assertThat(toneAmplitude(pcm, 0.6, 0.9, 2_000)).isLessThan(500.0);
            assertThat(rms(pcm, 1.1, 1.4)).isLessThan(150.0);
            assertThat(toneAmplitude(pcm, 1.6, 1.9, 2_000)).isBetween(6_000.0, 10_000.0);
            assertThat(toneAmplitude(pcm, 1.6, 1.9, 440)).isLessThan(500.0);

            HttpResponse<String> replay = send(base, "POST", "/dev/v1/projects/" + fixture.projectId() + "/renders",
                    body, PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("renderId", view.get("renderId"));
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    @Test
    @Disabled("Requires a real workspace-scoped source-rights/policy authority; do not simulate admission")
    void mp4AudioMixUpmixesMonoExactlyAndTypes422ForInputsThatDoNotFit() throws Exception {
        String ffmpeg = tool("GHATANA_MEDIA_FFMPEG");
        String ffprobe = tool("GHATANA_MEDIA_FFPROBE");
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null && ffprobe != null,
                "set GHATANA_MEDIA_FFMPEG and GHATANA_MEDIA_FFPROBE to runnable absolute tool paths");
        Path root = Files.createTempDirectory("media-dev-render-mix-422-");
        MediaRuntime runtime = runtime(root);
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        var renderer = MediaDevProjectRenderRuntime.mp4RendererFrom(Map.of(
                MediaDevProjectRenderRuntime.FFMPEG_ENV, ffmpeg, MediaDevProjectRenderRuntime.FFPROBE_ENV, ffprobe));
        HttpServer server = server(runtime, projects, new MediaDevProjectRenderRuntime(runtime, projects,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), renderer));
        try {
            String base = base(server);
            Fixture mono = twoClipProject(base, runtime, "mix-mono");
            MediaArtifact m1 = upload(runtime, "m1.wav", "audio/wav", pcmWav(48_000, 1, 0.5, 440), "mix-m1");
            MediaArtifact m2 = upload(runtime, "m2.wav", "audio/wav", pcmWav(48_000, 1, 0.5, 880), "mix-m2");
            String monoHead = mp4Head(base, mono, List.of(
                    audioClip("m-1", "audio-0", m1, 12, 0, 12), audioClip("m-2", "audio-1", m2, 12, 24, 12)), 2);
            HttpResponse<String> monoResponse = send(base, "POST", "/dev/v1/projects/" + mono.projectId() + "/renders",
                    mp4Body("mono", monoHead), PRINCIPAL, RENDER_PERMISSIONS);
            // mono clips are mixed by exact sample duplication into stereo, recorded per clip in lineage
            assertThat(monoResponse.statusCode()).as(monoResponse.body()).isEqualTo(201);
            Map<String, Object> monoView = read(monoResponse.body());
            Map<String, Object> monoMix = object(object(monoView.get("lineage")).get("audioMix"));
            assertThat(monoMix).containsEntry("channels", 2);
            for (Object entry : (List<?>) monoMix.get("clips")) {
                assertThat(object(entry)).containsEntry("channelConversion", "MONO_DUPLICATED_TO_STEREO");
            }
            Path monoMp4 = Files.createTempFile(root, "mix-mono-", ".mp4");
            Files.write(monoMp4, artifactBytes(runtime, (String) monoView.get("renderId")));
            short[] monoPcm = decodedAudio(ffmpeg, monoMp4);
            assertThat(toneAmplitude(monoPcm, 0.1, 0.4, 440)).isBetween(6_000.0, 10_000.0);
            assertThat(toneAmplitude(monoPcm, 0.1, 0.4, 880)).isLessThan(500.0);
            assertThat(toneAmplitude(monoPcm, 1.1, 1.4, 880)).isBetween(6_000.0, 10_000.0);
            assertThat(toneAmplitude(monoPcm, 1.1, 1.4, 440)).isLessThan(500.0);

            Fixture surround = twoClipProject(base, runtime, "mix-3ch");
            MediaArtifact s1 = upload(runtime, "s1.wav", "audio/wav", pcmWav(48_000, 3, 0.5, 440), "mix-s1");
            MediaArtifact s2 = upload(runtime, "s2.wav", "audio/wav", pcmWav(48_000, 2, 0.5, 880), "mix-s2");
            String surroundHead = mp4Head(base, surround, List.of(
                    audioClip("s-1", "audio-0", s1, 12, 0, 12), audioClip("s-2", "audio-1", s2, 12, 24, 12)), 2);
            HttpResponse<String> surroundResponse = send(base, "POST",
                    "/dev/v1/projects/" + surround.projectId() + "/renders", mp4Body("surround", surroundHead),
                    PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(surroundResponse.statusCode()).as(surroundResponse.body()).isEqualTo(422);
            assertThat(surroundResponse.body()).contains("RENDER_UNSUPPORTED_AUDIO_LAYOUT");

            Fixture mixedRates = twoClipProject(base, runtime, "mix-rates");
            MediaArtifact r48 = upload(runtime, "r48.wav", "audio/wav", pcmWav(48_000, 2, 0.5, 440), "mix-r48");
            MediaArtifact r44 = upload(runtime, "r44.wav", "audio/wav", pcmWav(44_100, 2, 0.5, 440), "mix-r44");
            String ratesHead = mp4Head(base, mixedRates, List.of(
                    audioClip("r-1", "audio-0", r48, 12, 0, 12), audioClip("r-2", "audio-1", r44, 12, 24, 12)), 2);
            HttpResponse<String> ratesResponse = send(base, "POST",
                    "/dev/v1/projects/" + mixedRates.projectId() + "/renders", mp4Body("rates", ratesHead),
                    PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(ratesResponse.statusCode()).as(ratesResponse.body()).isEqualTo(422);
            assertThat(ratesResponse.body()).contains("RENDER_UNSUPPORTED_AUDIO_FORMAT");

            Fixture fractional = twoClipProject(base, runtime, "mix-frac");
            MediaArtifact f1 = upload(runtime, "f1.wav", "audio/wav", pcmWav(44_100, 2, 0.5, 440), "mix-f1");
            MediaArtifact f2 = upload(runtime, "f2.wav", "audio/wav", pcmWav(44_100, 2, 0.5, 880), "mix-f2");
            // 44.1 kHz at 24 ticks/s: story tick 1 is 1837.5 samples, not a whole sample
            String fracHead = mp4Head(base, fractional, List.of(
                    audioClip("f-1", "audio-0", f1, 12, 0, 12), audioClip("f-2", "audio-1", f2, 12, 25, 12)), 2);
            HttpResponse<String> fracResponse = send(base, "POST",
                    "/dev/v1/projects/" + fractional.projectId() + "/renders", mp4Body("frac", fracHead),
                    PRINCIPAL, RENDER_PERMISSIONS);
            assertThat(fracResponse.statusCode()).as(fracResponse.body()).isEqualTo(422);
            assertThat(fracResponse.body()).contains("RENDER_UNSUPPORTED_AUDIO_FORMAT");
        } finally {
            server.stop(0);
            runtime.close();
        }
    }

    private static String tool(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) value = System.getProperty(name.toLowerCase(java.util.Locale.ROOT)
                .replace('_', '.'));
        if (value == null || value.isBlank() || !Path.of(value).isAbsolute() || !Files.isExecutable(Path.of(value))) {
            return null;
        }
        try {
            new ProcessBuilder(value, "-version").redirectErrorStream(true).start().waitFor();
            Process check = new ProcessBuilder(value, "-version").redirectErrorStream(true).start();
            check.getInputStream().readAllBytes();
            return check.waitFor() == 0 ? value : null;
        } catch (Exception unavailable) {
            return null;
        }
    }

    private static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return output;
    }

    private static List<String> decodedFrameColors(String ffmpeg, Path mp4, Path root) throws Exception {
        Path frames = Files.createDirectories(root.resolve("frames"));
        run(ffmpeg, "-v", "error", "-y", "-i", mp4.toString(), "-fps_mode", "passthrough",
                frames.resolve("f-%03d.png").toString());
        try (var files = Files.list(frames)) {
            return files.sorted().map(path -> {
                try {
                    BufferedImage frame = ImageIO.read(path.toFile());
                    int rgb = frame.getRGB(frame.getWidth() / 2, frame.getHeight() / 2);
                    int r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
                    if (r > 180 && g < 80 && b < 80) return "red";
                    if (b > 180 && r < 80 && g < 80) return "blue";
                    return String.format("rgb(%d,%d,%d)", r, g, b);
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            }).toList();
        }
    }

    private static byte[] toneWav(int sampleRate, int seconds) {
        int samples = sampleRate * seconds;
        java.nio.ByteBuffer wav = java.nio.ByteBuffer.allocate(44 + samples * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + samples * 2)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(sampleRate).putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples * 2);
        for (int i = 0; i < samples; i++) {
            wav.putShort((short) Math.round(8_000 * Math.sin(2 * Math.PI * 440 * i / (double) sampleRate)));
        }
        return wav.array();
    }

    @Test
    void exactFrameMathVisibilityAndDecodeCeilings() throws Exception {
        assertThat(MediaDevProjectRenderRuntime.frameFloor(new RationalTime(24, 24, 1, Clock.STORY), 10)).isEqualTo(10);
        assertThat(MediaDevProjectRenderRuntime.frameCeil(new RationalTime(25, 24, 1, Clock.STORY), 10)).isEqualTo(11);
        // 30 ticks at 30000/1001 ticks per second is exactly 1.001 s.
        assertThat(MediaDevProjectRenderRuntime.frameFloor(new RationalTime(30, 30000, 1001, Clock.STORY), 10))
                .isEqualTo(10);
        assertThat(MediaDevProjectRenderRuntime.frameCeil(new RationalTime(30, 30000, 1001, Clock.STORY), 10))
                .isEqualTo(11);
        var keys = MediaDevProjectRenderRuntime.visibility(10, 20, 30);
        assertThat(keys).extracting(k -> k.frame()).containsExactly(9, 10, 19, 20);
        assertThat(keys).extracting(k -> k.opacity()).containsExactly(0.0, 1.0, 1.0, 0.0);
        assertThat(MediaDevProjectRenderRuntime.visibility(0, 1, 1)).hasSize(1);

        assertThatThrownBy(() -> MediaDevProjectRenderRuntime.boundedDecode(new byte[] {1, 2, 3}))
                .isInstanceOf(MediaDevProjectRenderRuntime.RenderNotSupportedException.class)
                .hasMessageContaining("not decodable");
        BufferedImage wide = new BufferedImage(4_096, 1, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        ImageIO.write(wide, "png", encoded);
        assertThatThrownBy(() -> MediaDevProjectRenderRuntime.boundedDecode(encoded.toByteArray()))
                .isInstanceOf(MediaDevProjectRenderRuntime.RenderNotSupportedException.class)
                .hasMessageContaining("decode ceiling");
    }

    record Fixture(String projectId, String initialRevisionId, String revisionId,
                           MediaArtifact redArtifact, MediaArtifact blueArtifact) { }

    static Fixture twoClipProject(String base, MediaRuntime runtime, String key) throws Exception {
        MediaArtifact red = upload(runtime, "red.png", "image/png", png(RED), key + "-red");
        MediaArtifact blue = upload(runtime, "blue.png", "image/png", png(BLUE), key + "-blue");
        String projectId = createProject(base, key);
        String initial = currentHead(base, projectId);
        String head = edit(base, projectId, null, initial, List.of(), true);
        head = edit(base, projectId, "timeline-main", head, List.of(
                Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                Map.of("type", "addTrack", "trackId", "video-main", "sceneId", "scene-main",
                        "trackKind", "VIDEO", "order", 0)), false);
        head = edit(base, projectId, "timeline-main", head, List.of(
                putClip("clip-red", "video-main", red, 0, 24),
                putClip("clip-blue", "video-main", blue, 24, 24)), false);
        return new Fixture(projectId, initial, head, red, blue);
    }

    private static Map<String, Object> putClip(String clipId, String trackId, MediaArtifact source,
                                               long storyStartTicks, long storyDurationTicks) {
        return Map.of("type", "putClip", "clip", Map.of(
                "clipId", clipId, "sceneId", "scene-main", "trackId", trackId,
                "source", Map.of("artifactId", source.artifactId(), "artifactVersionId", source.versionId()),
                "sourceIn", time(0, "SOURCE_PRESENTATION"), "sourceOut", time(1, "SOURCE_PRESENTATION"),
                "storyStart", time(storyStartTicks, "STORY"), "storyDuration", time(storyDurationTicks, "STORY")));
    }

    private static Map<String, Object> time(long ticks, String clock) {
        return Map.of("ticks", Long.toString(ticks), "rateNumerator", "24", "rateDenominator", "1", "clock", clock);
    }

    private static String createProject(String base, String requestId) throws Exception {
        String workspaceId = (String) read(send(base, "GET", "/dev/v1/context", null, PRINCIPAL,
                RENDER_PERMISSIONS).body()).get("selectedAuthorizedWorkspaceId");
        HttpResponse<String> created = send(base, "POST", "/dev/v1/projects", JSON.writeValueAsString(Map.of(
                "selectedAuthorizedWorkspaceId", workspaceId, "title", "Render " + requestId, "requestId", requestId)),
                PRINCIPAL, RENDER_PERMISSIONS);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return (String) object(read(created.body()).get("project")).get("projectId");
    }

    private static String currentHead(String base, String projectId) throws Exception {
        return (String) object(read(send(base, "GET", "/dev/v1/projects/" + projectId, null, PRINCIPAL,
                RENDER_PERMISSIONS).body()).get("currentRevision")).get("revisionId");
    }

    /** Creates timeline-main when createTimeline is true; otherwise applies edits. Returns the new head. */
    private static String edit(String base, String projectId, String timelineId, String head,
                               List<Map<String, Object>> edits, boolean createTimeline) throws Exception {
        HttpResponse<String> response = createTimeline
                ? send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines",
                        JSON.writeValueAsString(Map.of("expectedHeadRevisionId", head, "timelineId", "timeline-main",
                                "requestId", "timeline-create-" + projectId)),
                        PRINCIPAL, RENDER_PERMISSIONS)
                : send(base, "POST", "/dev/v1/projects/" + projectId + "/timelines/" + timelineId + "/edits",
                        JSON.writeValueAsString(Map.of("expectedHeadRevisionId", head, "requestId", "timeline-edit-" + head,
                                "edits", edits)),
                        PRINCIPAL, RENDER_PERMISSIONS);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return (String) object(read(response.body()).get("revision")).get("revisionId");
    }

    static String renderRequest(String requestId, String revisionId) throws Exception {
        return JSON.writeValueAsString(Map.of("requestId", requestId, "revisionId", revisionId,
                "timelineId", "timeline-main", "width", 32, "height", 24, "framesPerSecond", 10));
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes,
                                        String key) throws Exception {
        String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                TENANT, PRINCIPAL, CLOCK.instant(), AssuranceSource.SHARED_SECRET_JWT);
        var session = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, name, contentType, bytes.length,
                digest, "INTERNAL", Duration.ofMinutes(30), Map.of()), key, principal, "source-" + key, WORKSPACE);
        int chunk = runtime.config().maximumChunkBytes();
        for (int offset = 0, index = 0; offset < bytes.length; offset += chunk, index++) {
            runtime.appendUploadChunk(principal, session.uploadId(), index,
                    java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)));
        }
        MediaArtifact artifact = runtime.completeUpload(principal, session.uploadId());
        assertThat(runtime.artifactWorkspaceId(TENANT, PRINCIPAL, artifact.artifactId(), artifact.versionId()))
                .contains(WORKSPACE);
        return artifact;
    }

    private static byte[] png(int argb) throws Exception {
        BufferedImage image = new BufferedImage(8, 6, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 6; y++) for (int x = 0; x < 8; x++) image.setRGB(x, y, argb);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static byte[] artifactBytes(MediaRuntime runtime, String artifactId) throws Exception {
        MediaArtifact artifact = runtime.artifact(TENANT, PRINCIPAL, artifactId).orElseThrow();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        runtime.copyArtifactContent(TENANT, PRINCIPAL, artifactId, artifact.version(), out, 16 * 1024 * 1024)
                .orElseThrow();
        return out.toByteArray();
    }

    private static List<BufferedImage> decodeGif(byte[] bytes) throws Exception {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
            reader.setInput(input);
            int count = reader.getNumImages(true);
            java.util.ArrayList<BufferedImage> frames = new java.util.ArrayList<>();
            for (int i = 0; i < count; i++) frames.add(reader.read(i));
            reader.dispose();
            return frames;
        }
    }

    private static MediaRuntime runtime(Path root) {
        return runtime(root, MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT,
                MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT);
    }

    /** Explicitly TEST_ONLY policy evidence for exercising the positive project-render path; never production rights. */
    private static MediaRuntime runtimeWithTestOnlyProjectRenderAuthority(Path root,
            AtomicReference<MediaSourceAuthorizationContracts.Status> status) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                        Duration.ofSeconds(2), 2, "", "", true, false, root, 0,
                        MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT,
                        MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(),
                List.of(new NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                new TestOnlyProjectRenderSourceAuthority(status), null, CLOCK);
    }

    static MediaRuntime runtime(Path root, int renderGlobal, int renderPerTenant) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 1_048_576,
                        Duration.ofSeconds(2), 2, "", "", true, false, root, 0, renderGlobal, renderPerTenant),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    static MediaRuntime runtimeWithMetadataReferenceAuthority(Path root) {
        return runtimeWithMetadataReferenceAuthority(root,
                MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT,
                MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT);
    }

    static MediaRuntime runtimeWithMetadataReferenceAuthority(Path root, int renderGlobal, int renderPerTenant) {
        return runtimeWithMetadataReferenceAuthority(root, renderGlobal, renderPerTenant,
                MediaRuntimeConfig.DEFAULT_RENDER_MAX_STAGING_BYTES);
    }

    /** Test-only budget seam for exercising the renderer's server-side staging ceiling. */
    static MediaRuntime runtimeWithMetadataReferenceAuthority(
            Path root, int renderGlobal, int renderPerTenant, long renderMaxStagingBytes) {
        return runtimeWithMetadataReferenceAuthority(root, renderGlobal, renderPerTenant, renderMaxStagingBytes,
                1_048_576);
    }

    /** Test-only artifact-size seam; ordinary fixture calls retain the one MiB default. */
    static MediaRuntime runtimeWithMetadataReferenceAuthority(
            Path root, int renderGlobal, int renderPerTenant, long renderMaxStagingBytes,
            long maximumArtifactBytes) {
        MediaSourceAuthorizationContracts.Authority metadataReferencesOnly =
                new MediaSourceAuthorizationContracts.Authority() {
                    private final AtomicInteger decisions = new AtomicInteger();
                    private final String authorityId = "fixture-local-metadata-reference-only";

                    @Override public String authorityId() { return authorityId; }
                    @Override public boolean ready() { return true; }
                    @Override public boolean productionEligible() { return false; }

                    @Override
                    public MediaSourceAuthorizationContracts.Decision resolve(
                            MediaSourceAuthorizationContracts.Request request, AuthenticatedPrincipal authenticated) {
                        if (!authenticated.tenantId().equals(request.tenantId())
                                || !authenticated.principalId().equals(request.principalId())) {
                            return decision(MediaSourceAuthorizationContracts.Status.DENIED, null);
                        }
                        if (request.useMode() != MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE) {
                            return decision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
                        }
                        if (!MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION.equals(request.operation())
                                || request.projectReferenceBinding() == null) {
                            return decision(MediaSourceAuthorizationContracts.Status.DENIED, null);
                        }
                        return decision(MediaSourceAuthorizationContracts.Status.ALLOWED, evidence(request));
                    }

                    @Override
                    public MediaSourceAuthorizationContracts.Decision revalidate(
                            MediaSourceAuthorizationContracts.Request request,
                            MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                            AuthenticatedPrincipal authenticated) {
                        if (request.useMode() != MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE) {
                            return decision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
                        }
                        if (expectedEvidence == null || !expectedEvidence.matches(request)) {
                            return decision(MediaSourceAuthorizationContracts.Status.DENIED, null);
                        }
                        return decision(MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence);
                    }

                    private MediaSourceAuthorizationContracts.Decision decision(
                            MediaSourceAuthorizationContracts.Status status,
                            MediaSourceAuthorizationContracts.Evidence evidence) {
                        return new MediaSourceAuthorizationContracts.Decision(status, evidence);
                    }

                    private MediaSourceAuthorizationContracts.Evidence evidence(
                            MediaSourceAuthorizationContracts.Request request) {
                        String id = "fixture-metadata-decision-" + decisions.incrementAndGet();
                        Instant now = CLOCK.instant();
                        return new MediaSourceAuthorizationContracts.Evidence(
                                authorityId, id, request.tenantId(), request.principalId(), "fixture-source-owner",
                                request.artifactId(), request.sourceVersion(), request.sourceSha256(),
                                request.operation(), request.purpose(), "", "", request.processingBoundary(),
                                request.processingRegion(), request.providerRetention(), Set.of(request.operation()),
                                Set.of(request.processingRegion()), Set.of(request.providerRetention()), id,
                                "fixture-source-policy-" + id, "fixture-project-policy-" + id, "fixture-policy-v1",
                                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                                "", "fixture-source-clock", 0, now, now.plusSeconds(300),
                                request.sourceVersionId(), request.useMode(), request.projectReferenceBinding(), null);
                    }
                };
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, maximumArtifactBytes,
                        Duration.ofSeconds(2), 2, "", "", true, false, root, 0, renderGlobal, renderPerTenant,
                        false, false, MediaRuntimeConfig.DEFAULT_CREATIVE_OPERATION_LEASE_DURATION,
                        renderMaxStagingBytes),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(),
                List.of(new NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                metadataReferencesOnly, null, CLOCK);
    }

    static HttpServer server(MediaRuntime runtime, MediaDevProjectTimelineRuntime projects,
                                     MediaDevProjectRenderRuntime render) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        MediaHttpHandler handler = render == null
                ? new MediaHttpHandler(runtime, null, null, projects)
                : new MediaHttpHandler(runtime, null, null, projects, render);
        server.createContext("/", new MediaSecurityFilter(handler, "dev", devEnvironment(), CLOCK));
        // Concurrent handling is required by the admission-control tests; other tests are unaffected.
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        return server;
    }

    static HttpServer recorderHostServer(
            MediaRuntime runtime, MediaDevProjectTimelineRuntime projects, MediaDevCompositeRenderRuntime renderer)
            throws java.io.IOException {
        var handler = new MediaHttpHandler(runtime, null, null, projects)
                .withCanonicalProjectListAuthorities(MediaRecorderHostRightsFixture.feedMembership(CLOCK),
                        new MediaSharedProjectListPolicy(runtime.sharedPolicyRuntime(), CLOCK), CLOCK)
                .withDevComposite(renderer);
        assertThat(runtime.fullProductReady()).as("%s", runtime.readinessSnapshot()).isTrue();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new MediaSecurityFilter(handler, "dev", devEnvironment(), CLOCK));
        server.start();
        return server;
    }

    static String base(HttpServer server) { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    static HttpResponse<String> send(String base, String method, String path, String body,
                                             String principal, Set<String> permissions) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + token(principal, permissions))
                .header("X-Tenant-Id", TENANT);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    static String token(String principal, Set<String> permissions) throws Exception {
        return token(TENANT, principal, permissions);
    }

    static String token(String tenantId, String principal, Set<String> permissions) throws Exception {
        String header = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String permissionJson = permissions.stream().sorted().map(permission -> "\"" + permission + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String payload = "{\"sub\":\"" + principal + "\",\"tenant_id\":\"" + tenantId
                + "\",\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\",\"dev_only\":true,"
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

    static Map<String, Object> read(String json) throws Exception {
        return JSON.readValue(json, new TypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) { return (Map<String, Object>) value; }

    static final class InMemoryManagedStore implements ManagedProjectTimelineStore,
            StoryboardPlanner.ScenePlanReadAuthority {
        private final ProjectTimelineStore delegate = new InMemoryProjectTimelineStore();
        private volatile StoryboardPlanner.SavedPlan savedStoryboardPlan;

        void setSavedStoryboardPlan(StoryboardPlanner.SavedPlan savedPlan) {
            this.savedStoryboardPlan = savedPlan;
        }

        @Override public StoryboardPlanner.SavedPlan read(Actor actor, String projectId,
                String scenePlanId, String semanticVersion) {
            StoryboardPlanner.SavedPlan saved = savedStoryboardPlan;
            if (saved == null || !saved.plan().tenantId().equals(actor.tenantId())
                    || !saved.plan().ownerPrincipalId().equals(actor.principalId())
                    || !saved.plan().projectId().equals(projectId)
                    || !saved.plan().scenePlanId().equals(scenePlanId)
                    || !saved.plan().semanticVersion().equals(semanticVersion)) return null;
            return saved;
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

    /**
     * TEST_ONLY project-render evidence. It supplies deterministic in-process authorization for functional tests and
     * is explicitly not a real owner rights statement, policy admission, or production authority.
     */
    private static final class TestOnlyProjectRenderSourceAuthority
            implements MediaSourceAuthorizationContracts.Authority {
        private final AtomicReference<MediaSourceAuthorizationContracts.Status> status;
        private final AtomicInteger decisions = new AtomicInteger();

        private TestOnlyProjectRenderSourceAuthority(AtomicReference<MediaSourceAuthorizationContracts.Status> status) {
            this.status = status;
        }

        @Override public String authorityId() { return "TEST_ONLY-project-render-policy-fixture"; }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }

        @Override
        public MediaSourceAuthorizationContracts.Decision resolve(
                MediaSourceAuthorizationContracts.Request request, AuthenticatedPrincipal authenticated) {
            boolean metadataReference = request.useMode()
                    == MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE
                    && MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION.equals(request.operation())
                    && request.projectReferenceBinding() != null;
            boolean projectRender = request.useMode()
                    == MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING
                    && MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION.equals(request.operation())
                    && request.workspaceProcessingBinding() != null;
            if (!authenticated.tenantId().equals(request.tenantId())
                    || !authenticated.principalId().equals(request.principalId())
                    || (!metadataReference && !projectRender)) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
            if (status.get() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return new MediaSourceAuthorizationContracts.Decision(status.get(), null);
            }
            return new MediaSourceAuthorizationContracts.Decision(status.get(), evidence(request));
        }

        @Override
        public MediaSourceAuthorizationContracts.Decision revalidate(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                AuthenticatedPrincipal authenticated) {
            if (status.get() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return new MediaSourceAuthorizationContracts.Decision(status.get(), null);
            }
            if (expectedEvidence == null || !expectedEvidence.matches(request)) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
            return new MediaSourceAuthorizationContracts.Decision(status.get(), expectedEvidence);
        }

        private MediaSourceAuthorizationContracts.Evidence evidence(
                MediaSourceAuthorizationContracts.Request request) {
            String decisionId = "TEST_ONLY-render-decision-" + decisions.incrementAndGet();
            Instant now = CLOCK.instant();
            return new MediaSourceAuthorizationContracts.Evidence(
                    authorityId(), decisionId, request.tenantId(), request.principalId(), "TEST_ONLY-source-owner",
                    request.artifactId(), request.sourceVersion(), request.sourceSha256(), request.operation(),
                    request.purpose(), request.providerId(), request.providerVersion(), request.processingBoundary(),
                    request.processingRegion(), request.providerRetention(), Set.of(request.operation()),
                    Set.of(request.processingRegion()), Set.of(request.providerRetention()), decisionId,
                    "TEST_ONLY-source-policy-" + decisionId, "TEST_ONLY-project-policy-" + decisionId,
                    "TEST_ONLY-policy-v1", MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", "TEST_ONLY-source-clock", 0, now, now.plusSeconds(300), request.sourceVersionId(),
                    request.useMode(), request.projectReferenceBinding(), request.workspaceProcessingBinding());
        }
    }

    static final class NoEffectProvider implements MediaProcessingProvider {
        @Override public String providerId() { return "dev-render-http-no-effect"; }
        @Override public Set<JobType> capabilities() { return Set.of(JobType.TRANSCODE); }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return false; }
        @Override public int priority() { return 0; }
        @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
        @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
            return CompletableFuture.failedFuture(new AssertionError("render routes must not invoke processing"));
        }
    }
}
