package com.ghatana.media.integration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.ghatana.media.integration.MediaDevCompositeSupport.*;
import static com.ghatana.media.integration.MediaDevLiveFixtures.*;
import static com.ghatana.media.integration.MediaDevLiveFixtures.JSON;
import static com.ghatana.media.integration.MediaDevLiveFixtures.sha256;
import static com.ghatana.media.integration.MediaDevLiveFixtures.storedArtifact;
import static com.ghatana.media.integration.MediaDevStoryboardSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * J-09 fault suite against a REAL launcher: typed 422 refusals with JSON paths, a stale edit and a concurrent edit race, ledger
 * 409s, rights missing and revoked (403), assets that are the wrong type, too short, missing or another principal's, narration
 * that does not fit its scene, a render budget, no renderer configured (never a fake ready), wrong tenant and principal (404),
 * and a launcher restart. A storyboard of stored assets only renders without any authored-content statement.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("integration")
class MediaDevStoryboardFaultIT {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    private static final String BASE = "/dev/v1/storyboards";
    private static final String LICENSE_REGISTRAR_SUBJECT = "storyboard-test-license-registrar";
    private static final String BBB_LICENSE_CATALOG_ID = "blender-big-buck-bunny-storyboard-frame-02402";

    private static Map<String, Object> assets(StoryboardOidcHost host, String a, String b, long ms) throws Exception {
        return board(List.of(scene("one", "One", null, shot("x1", ms, asset(host, a, 0)),
                shot("x2", ms, asset(host, b, 0)))), null);
    }

    private static String version(StoryboardOidcHost host, String principal, String artifactId) throws Exception {
        return storedArtifact(host.postgres, host.tenant, principal, artifactId).versionId();
    }

    private static Map<String, Object> asset(StoryboardOidcHost host, String artifactId, long sourceInMs)
            throws Exception {
        return asset(host, artifactId, version(host, host.principal, artifactId), sourceInMs);
    }

    private static Map<String, Object> asset(StoryboardOidcHost host, String artifactId, String versionId,
            long sourceInMs) {
        return MediaDevStoryboardSupport.asset(artifactId, versionId, sourceInMs);
    }

    private static Map<String, Object> ref(StoryboardOidcHost host, String artifactId) throws Exception {
        return Map.of("artifactId", artifactId, "artifactVersionId", version(host, host.principal, artifactId));
    }

    @Test
    void refusesNarrationTimelineSubstitutionWithoutSourceUseGrantAndPreservesOriginalReceipt() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK,
                MediaDevStoryboardJourneyIT.withEnv(Map.of()))) {
            Media media = generate(host.work.resolve("gen"));
            String video = host.upload("storyboard.mp4", "video/mp4", media.videoA());
            byte[] narrationBytes = narration(host.work.resolve("gen"), 0.75);
            String original = host.upload("original.wav", "audio/wav", narrationBytes);
            byte[] alternateBytes = narration(host.work.resolve("gen"), 0.8);
            String alternate = host.upload("alternate.wav", "audio/wav", alternateBytes);
            host.attest(video, media.videoA());
            host.attest(original, narrationBytes);
            host.attest(alternate, alternateBytes);
            Map<String, Object> spec = board(List.of(scene("scene-main", "Scene", ref(host, original),
                    shot("scene-video", 1000, asset(host, video, 0)))), null);
            host.ownerPost(BASE, create("narration-binding", spec), 201);
            String path = BASE + "/narration-binding/renders";
            JsonNode rendered = host.ownerPost(path, render("original-render", 1), 201);
            JsonNode lineage = rendered.path("lineage");
            assertThat(lineage.path("annotations").path("narration").get(0).path("artifactId").asString())
                    .isEqualTo(original);

            String projectId = lineage.path("projectId").asString();
            String revisionId = lineage.path("revisionId").asString();
            HttpResponse<String> refusedTimelineEdit = host.owner("POST", "/dev/v1/projects/" + projectId
                    + "/timelines/timeline-main/edits", Map.of("expectedHeadRevisionId", revisionId,
                    "requestId", "narration-substitution-" + host.run, "edits", List.of(
                    Map.of("type", "putClip", "clip", Map.of(
                            "clipId", "nar-scene-main", "sceneId", "scene-main", "trackId", "n-scene-main",
                            "source", ref(host, alternate),
                            "sourceIn", Map.of("ticks", "0", "rateNumerator", "48000",
                                    "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                            "sourceOut", Map.of("ticks", "36000", "rateNumerator", "48000",
                                    "rateDenominator", "1", "clock", "SOURCE_PRESENTATION"),
                            "storyStart", time(0, "STORY"),
                            "storyDuration", Map.of("ticks", "36000", "rateNumerator", "48000",
                                    "rateDenominator", "1", "clock", "STORY"))))));
            assertThat(refusedTimelineEdit.statusCode()).as(refusedTimelineEdit.body()).isEqualTo(503);
            assertThat(code(refusedTimelineEdit)).isEqualTo("SOURCE_USE_AUTHORITY_UNAVAILABLE");
            assertThat(host.ownerGet("/dev/v1/projects/" + projectId, 200)
                    .path("currentRevision").path("revisionId").asString()).isEqualTo(revisionId);
            JsonNode replay = host.ownerPost(path, render("original-render", 1), 200);
            assertThat(replay.path("renderId").asString()).isEqualTo(rendered.path("renderId").asString());
            assertThat(storyboardRenderRows(host, "narration-binding", 1)).isEqualTo(1);
            host.markPassed();
        }
    }

    @Test
    void refusesInvalidStaleRacingAndRightsFaultsWithTypedOutcomes() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK,
                MediaDevStoryboardJourneyIT.withEnv(Map.of()))) {
            Media media = generate(host.work.resolve("gen"));
            String a = host.upload("a.mp4", "video/mp4", media.videoA());
            String b = host.upload("b.mp4", "video/mp4", media.videoB());
            String a1 = host.attest(a, media.videoA());
            host.attest(b, media.videoB());
            String png = host.upload("g.png", "image/png", media.graphic());
            host.attest(png, media.graphic());
            String unattested = host.upload("raw.mp4", "video/mp4", mutated(media.videoB()));
            // another principal's stored video in the same tenant
            String foreign = host.uploadAsOther(host.run + "-foreign",
                    "foreign.mp4", "video/mp4", mutated(media.videoA(), 2));

            // ---- invalid storyboards: typed 422 with the JSON path ----
            Map<String, Object> good = assets(host, a, b, 1000);
            HttpResponse<String> created = host.owner("POST", BASE, create("f1", good));
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            String[][] invalids = {
                    {"empty scenes", "$.scenes"}, {"duplicate shot id", "$.scenes[0].shots[1].shotId"},
                    {"unknown source kind", "$.scenes[0].shots[0].source.kind"}, {"unknown field", "$.scenes[0].extra"},
                    {"short brief title", "$.brief.title"}, {"not frame aligned", "$.scenes[0].shots[0].durationMs"},
                    {"bad version", "$.scenes[0].shots[0].source.artifactVersionId"}, {"bad animation colour", null}};
            for (String[] invalid : invalids) {
                Map<String, Object> board = assets(host, a, b, 1000);
                @SuppressWarnings("unchecked") List<Map<String, Object>> scenes = (List<Map<String, Object>>) board.get("scenes");
                @SuppressWarnings("unchecked") List<Map<String, Object>> shots = (List<Map<String, Object>>) scenes.get(0).get("shots");
                switch (invalid[0]) {
                    case "empty scenes" -> scenes.clear();
                    case "duplicate shot id" -> shots.get(1).put("shotId", "x1");
                    case "unknown source kind" -> ((Map<String, Object>) shots.get(0).get("source")).put("kind", "STOCK");
                    case "unknown field" -> scenes.get(0).put("extra", true);
                    case "short brief title" -> board.put("brief", Map.of("title", "", "text", "x"));
                    case "not frame aligned" -> shots.get(0).put("durationMs", 1001);
                    case "bad version" -> ((Map<String, Object>) shots.get(0).get("source")).put("artifactVersionId", "sha256:" + "a".repeat(64));
                    default -> shots.set(0, shot("bad", 1000, animation("red", false)));
                }
                HttpResponse<String> refused = host.owner("POST", BASE + "/f1/versions", edit("bad-" + invalid[0].replace(' ', '-'), 1, board));
                assertThat(refused.statusCode()).as(invalid[0] + " " + refused.body()).isEqualTo(422);
                if (invalid[1] != null) assertThat(details(refused).path("path").asString()).as(invalid[0]).isEqualTo(invalid[1]);
                else assertThat(details(refused).path("path").asString()).startsWith("$.scenes[0].shots[0].source.spec");
            }
            HttpResponse<String> malformed = host.owner("POST", BASE + "/f1/versions", null);
            assertThat(malformed.statusCode()).isGreaterThanOrEqualTo(400).isLessThan(500);
            assertThat(host.ownerGet(BASE + "/f1/versions", 200).path("versions")).as("no refusal wrote a version").hasSize(1);

            // ---- ledger: same requestId different body is 409, same id under a new request is 409 STORYBOARD_EXISTS ----
            HttpResponse<String> reuse = host.owner("POST", BASE, create("f1", assets(host, a, b, 1040)));
            assertThat(reuse.statusCode()).as(reuse.body()).isEqualTo(409);
            assertThat(code(reuse)).isEqualTo("REQUEST_ID_REUSED");
            Map<String, Object> again = create("f1-other-request", good);
            again.put("storyboardId", "f1");
            HttpResponse<String> exists = host.owner("POST", BASE, again);
            assertThat(exists.statusCode()).as(exists.body()).isEqualTo(409);
            assertThat(code(exists)).isEqualTo("STORYBOARD_EXISTS");
            assertThat(host.owner("POST", BASE, create("f1", good)).statusCode()).as("create replay").isEqualTo(200);

            // ---- a concurrent pair of edits against one version: exactly one wins, the other is a stale 409 ----
            List<CompletableFuture<HttpResponse<String>>> race = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                int n = i;
                race.add(CompletableFuture.supplyAsync(() -> {
                    try { return host.owner("POST", BASE + "/f1/versions", edit("race-" + n, 1, assets(host, a, b, n == 0 ? 1000 : 1040))); }
                    catch (Exception failure) { throw new IllegalStateException(failure); }
                }));
            }
            List<Integer> statuses = new ArrayList<>();
            for (var future : race) statuses.add(future.get(60, TimeUnit.SECONDS).statusCode());
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
            assertThat(host.ownerGet(BASE + "/f1/versions", 200).path("versions")).hasSize(2);
            assertThat(host.ownerGet(BASE + "/f1", 200).path("versionNumber").asInt()).isEqualTo(2);

            // ---- readiness is typed per shot ----
            Map<String, Object> mixed = board(List.of(
                    scene("one", "One", null, shot("png", 1000, asset(host, png, 0)),
                            shot("short", 1000, asset(host, a, 3480)), shot("none", 1000, asset(host, unattested, 0)),
                            shot("gone", 1000, asset(host, "no-such-artifact", "av1_missing_fixture", 0)),
                            shot("theirs", 1000, asset(host, foreign, version(host, host.other, foreign), 0)), shot("ph", 1000, placeholder("later"))),
                    scene("two", "Two", ref(host, a), shot("fine", 1000, asset(host, b, 0)))), ref(host, a));
            JsonNode v3 = host.ownerPost(BASE + "/f1/versions", edit("mixed", 2, mixed), 201);
            assertThat(v3.path("versionNumber").asInt()).isEqualTo(3);
            JsonNode readiness = host.ownerGet(BASE + "/f1/readiness", 200);
            assertThat(readiness.path("renderable").asBoolean()).isFalse();
            Map<String, String> reasons = new LinkedHashMap<>();
            readiness.path("shots").forEach(shot -> reasons.put(shot.path("shotId").asString(),
                    shot.path("state").asString() + ":" + (shot.path("reasons").isEmpty() ? "" : shot.path("reasons").get(0).path("code").asString())));
            assertThat(reasons).containsEntry("png", "BLOCKED:ASSET_NOT_VIDEO").containsEntry("short", "BLOCKED:ASSET_TOO_SHORT")
                    .containsEntry("none", "BLOCKED:RIGHTS_DENIED").containsEntry("gone", "BLOCKED:ASSET_UNAVAILABLE")
                    .containsEntry("theirs", "BLOCKED:ASSET_UNAVAILABLE").containsEntry("ph", "BLOCKED:PLACEHOLDER_NOT_RENDERABLE")
                    .containsEntry("fine", "RENDERABLE:");
            List<String> blockers = blockerCodes(readiness.path("blockers"));
            assertThat(blockers).contains("NARRATION_NOT_AUDIO@two", "CAPTIONS_NOT_VTT@");
            HttpResponse<String> refusedRender = host.owner("POST", BASE + "/f1/renders", render("rr-1", 3));
            assertThat(refusedRender.statusCode()).as(refusedRender.body()).isEqualTo(403);
            assertThat(code(refusedRender)).isEqualTo("STORYBOARD_RIGHTS_DENIED");
            assertThat(details(refusedRender).path("blockers")).isNotEmpty();
            assertThat(storyboardRenderRows(host, "f1", 3)).isZero();

            // ---- a stored-asset storyboard needs no authored-content statement and renders exactly ----
            JsonNode v4 = host.ownerPost(BASE + "/f1/versions", edit("assets-only", 3, assets(host, a, b, 1000)), 201);
            assertThat(host.ownerGet(BASE + "/f1/readiness", 200).path("renderable").asBoolean()).isTrue();
            HttpResponse<String> rendered = host.owner("POST", BASE + "/f1/renders", render("rr-4", 4));
            assertThat(rendered.statusCode()).as(rendered.body()).isEqualTo(201);
            JsonNode render = JSON.readTree(rendered.body());
            Path mp4 = host.work.resolve("assets-only.mp4");
            Files.write(mp4, host.artifactBytes(render.path("renderId").asString()));
            assertThat(probe(mp4).path("streams").get(0).path("nb_read_frames").asString()).isEqualTo("50");
            assertThat(nearly(frame(mp4, 0), 160, 200, 255, 0, 0)).as("first shot is A's red second").isTrue();
            assertThat(nearly(frame(mp4, 25), 250, 60, 255, 255, 255)).as("second shot is B's white second").isTrue();
            assertThat(v4.path("versionNumber").asInt()).isEqualTo(4);

            // ---- revoked asset rights block the render, a replay included ----
            host.ownerPost("/dev/v1/rights/attestations/" + a1 + "/revoke", Map.of("reason", "TEST: revoked"), 200);
            for (String requestId : List.of("rr-4", "rr-5")) {
                HttpResponse<String> revoked = host.owner("POST", BASE + "/f1/renders", render(requestId, 4));
                assertThat(revoked.statusCode()).as(requestId + " " + revoked.body()).isEqualTo(403);
                assertThat(code(revoked)).isEqualTo("STORYBOARD_RIGHTS_DENIED");
            }
            assertThat(blockerCodes(host.ownerGet(BASE + "/f1/readiness", 200).path("blockers"))).contains("RIGHTS_REVOKED@x1one");
            assertThat(storyboardRenderRows(host, "f1", 4)).as("the earlier render is untouched history").isEqualTo(1);

            // ---- wrong tenant and other principal: 404 on every route ----
            for (String path : List.of(BASE + "/f1", BASE + "/f1/versions", BASE + "/f1/versions/1", BASE + "/f1/readiness",
                    BASE + "/f1/versions/4/render", BASE + "/f1/versions/4/review")) {
                assertThat(host.foreignTenant("GET", path, null).statusCode()).as("foreign " + path).isEqualTo(404);
                assertThat(host.other("GET", path, null).statusCode()).as("other " + path).isEqualTo(404);
            }
            assertThat(host.other("POST", BASE + "/f1/renders", render("o-1", 4)).statusCode()).isEqualTo(404);
            assertThat(host.foreignTenant("POST", BASE + "/f1/versions", edit("o-2", 4, good)).statusCode()).isEqualTo(404);
            assertThat(host.other("POST", BASE, create("f1", good)).statusCode()).as("another principal cannot replay my create")
                    .isIn(200, 201, 409).isNotEqualTo(500);
            assertThat(host.ownerGet(BASE + "/capabilities", 200).path("renderer").path("compositeAvailable").asBoolean()).isTrue();

            // ---- restart: versions, head, render and the replay refusal all read back ----
            host.restart();
            assertThat(host.ownerGet(BASE + "/f1/versions", 200).path("versions")).hasSize(4);
            assertThat(host.ownerGet(BASE + "/f1/versions/4/render", 200).path("renderId").asString()).isEqualTo(render.path("renderId").asString());
            assertThat(host.owner("POST", BASE, create("f1", good)).statusCode()).as("create replay after restart").isEqualTo(200);
            assertThat(host.owner("POST", BASE + "/f1/renders", render("rr-4", 4)).statusCode()).as("revoked still refused").isEqualTo(403);
            host.markPassed();
        }
    }

    @Test
    void neverClaimsReadinessWithoutARendererOrWithinABudgetItCannotMeet() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK, MediaDevStoryboardJourneyIT.withEnv(
                Map.of("MEDIA_DEV_RENDER_FFMPEG", "", "MEDIA_DEV_RENDER_FFPROBE", "")))) {
            Media media = generate(host.work.resolve("gen"));
            String a = host.upload("a.mp4", "video/mp4", media.videoA());
            String b = host.upload("b.mp4", "video/mp4", media.videoB());
            host.attest(a, media.videoA());
            host.attest(b, media.videoB());
            assertThat(host.owner("POST", BASE, create("n1", assets(host, a, b, 1000))).statusCode()).isEqualTo(201);
            JsonNode capabilities = host.ownerGet(BASE + "/capabilities", 200);
            assertThat(capabilities.path("renderer").path("compositeAvailable").asBoolean()).isFalse();
            assertThat(capabilities.path("renderer").path("animationAvailable").asBoolean()).isFalse();
            JsonNode readiness = host.ownerGet(BASE + "/n1/readiness", 200);
            assertThat(readiness.path("renderable").asBoolean()).as("fully attested stored assets but no renderer").isFalse();
            assertThat(blockerCodes(readiness.path("blockers"))).contains("RENDERER_UNAVAILABLE@x1one", "RENDERER_UNAVAILABLE@x2one",
                    "RENDERER_UNAVAILABLE@");
            readiness.path("shots").forEach(shot -> assertThat(shot.path("state").asString()).isEqualTo("BLOCKED"));
            HttpResponse<String> render = host.owner("POST", BASE + "/n1/renders", render("n-r", 1));
            assertThat(render.statusCode()).as(render.body()).isEqualTo(422);
            assertThat(code(render)).isEqualTo("STORYBOARD_NOT_RENDERABLE");
            host.markPassed();
        }
    }

    @Test
    void narrationMustFitItsSceneAndTheRenderBudgetIsEnforced() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK,
                MediaDevStoryboardJourneyIT.withEnv(Map.of()))) {
            Media media = generate(host.work.resolve("gen"));
            String a = host.upload("a.mp4", "video/mp4", media.videoA());
            host.attest(a, media.videoA());
            byte[] overlong = narration(host.work.resolve("gen"), 2.0005);
            String longNarration = host.upload("long.wav", "audio/wav", overlong);
            host.attest(longNarration, overlong);
            Map<String, Object> board = board(List.of(scene("one", "One", ref(host, longNarration),
                    shot("x1", 2000, asset(host, a, 0)))), null);
            assertThat(host.owner("POST", BASE, create("m1", board)).statusCode()).isEqualTo(201);
            JsonNode readiness = host.ownerGet(BASE + "/m1/readiness", 200);
            assertThat(blockerCodes(readiness.path("blockers"))).containsExactly("NARRATION_LONGER_THAN_SCENE@one");
            assertThat(readiness.path("blockers").get(0).path("details").path("narrationMs").asDouble()).isEqualTo(2000.5);
            assertThat(readiness.path("blockers").get(0).path("details").path("sceneMs").asLong()).isEqualTo(2000);

            byte[] withinScene = narration(host.work.resolve("gen"), 1.9995);
            String exactNarration = host.upload("sample-aligned.wav", "audio/wav", withinScene);
            host.attest(exactNarration, withinScene);
            Map<String, Object> exact = board(List.of(scene("one", "One", ref(host, exactNarration),
                    shot("x1", 2000, asset(host, a, 0)))), null);
            assertThat(host.owner("POST", BASE, create("m2", exact)).statusCode()).isEqualTo(201);
            assertThat(host.ownerGet(BASE + "/m2/readiness", 200).path("renderable").asBoolean()).isTrue();
            JsonNode rendered = host.ownerPost(BASE + "/m2/renders", render("m2-r", 1), 201);
            assertThat(rendered.path("lineage").path("annotations").path("narration").path(0).path("durationSamples").asLong())
                    .isEqualTo(95_976);

            host.environment.put("MEDIA_DEV_COMPOSITE_MAX_SECONDS", "1");
            host.restart();
            JsonNode budget = host.ownerGet(BASE + "/m1/readiness", 200);
            assertThat(blockerCodes(budget.path("blockers"))).contains("RENDER_DURATION_BUDGET@");
            HttpResponse<String> refused = host.owner("POST", BASE + "/m1/renders", render("m-r", 1));
            assertThat(refused.statusCode()).isEqualTo(422);
            assertThat(code(refused)).isEqualTo("STORYBOARD_NOT_RENDERABLE");
            host.markPassed();
        }
    }

    @Test
    void readinessRefusesWorkspaceLessSourceBeforeContentInspectionOrRender() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK,
                MediaDevStoryboardJourneyIT.withEnv(Map.of()))) {
            Media media = generate(host.work.resolve("gen"));
            var unscoped = MediaDevUnscopedArtifactFixture.create(host.classpath, host.environment, host.services,
                    host.tenant, host.principal, "unscoped-storyboard-source.mp4", "video/mp4", media.videoA());
            host.attest(unscoped.artifactId(), media.videoA());
            var stored = storedArtifact(host.postgres, host.tenant, host.principal, unscoped.artifactId());
            String objectKey = stored.objectReference().substring(("s3://" + host.bucket + "/").length());
            try (var s3 = MediaDevLiveFixtures.s3(host.localstack)) {
                s3.deleteObject(request -> request.bucket(host.bucket).key(objectKey));
            }

            Map<String, Object> storyboard = board(List.of(scene("one", "One", null,
                    shot("unscoped", 1000, asset(host, unscoped.artifactId(), unscoped.artifactVersionId(), 0)))), null);
            host.ownerPost(BASE, create("unscoped-source", storyboard), 201);

            JsonNode readiness = host.ownerGet(BASE + "/unscoped-source/readiness", 200);
            assertThat(readiness.path("renderable").asBoolean()).isFalse();
            assertThat(blockerCodes(readiness.path("blockers")))
                    .contains("SOURCE_WORKSPACE_AUTHORITY_UNAVAILABLE@unscopedone");
            assertThat(readiness.path("shots").get(0).path("state").asString()).isEqualTo("BLOCKED");

            HttpResponse<String> render = host.owner("POST", BASE + "/unscoped-source/renders",
                    render("unscoped-render", 1));
            assertThat(render.statusCode()).as(render.body()).isEqualTo(503);
            assertThat(code(render)).isEqualTo("WORKSPACE_AUTHORITY_UNAVAILABLE");
            assertThat(storyboardRenderRows(host, "unscoped-source", 1)).isZero();
            host.markPassed();
        }
    }

    @Test
    void rendersAndReviewsExactStoryboardFromLicensedNonhumanVideoWithoutOwnerStatement() throws Exception {
        try (StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK,
                licensedStoryboardEnvironment())) {
            Path sourceFile = mediaRepositoryRoot().resolve("examples/media-reference-pack/j16-generated-stock-v2/source.mp4");
            byte[] sourceBytes = Files.readAllBytes(sourceFile);
            String sourceDigest = "139e3052ed399f692c16ce539cf42ddd01f5cc44c3c34d81eae8fbcbf914f96e";
            assertThat(sha256(sourceBytes)).isEqualTo(sourceDigest);
            String sourceId = host.upload("licensed-title-card.mp4", "video/mp4", sourceBytes);
            String sourceVersion = version(host, host.principal, sourceId);
            Map<String, Object> plan = board(List.of(scene("scene-main", "Title card", null,
                    shot("first", 1000, asset(host, sourceId, sourceVersion, 0)),
                    shot("second", 1000, asset(host, sourceId, sourceVersion, 1000)))), null);
            String id = "licensed-storyboard";
            host.ownerPost(BASE, create(id, plan), 201);
            HttpResponse<String> denied = host.owner("POST", BASE + "/" + id + "/renders", render("render-denied", 1));
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            assertThat(storyboardRenderRows(host, id, 1)).isZero();

            JsonNode registration = host.licenseRegistrarPost("/dev/v1/rights/license-registrations", Map.of(
                    "catalogEntryId", "media-verified-generated-j16-stock-video-project-v2",
                    "artifactId", sourceId, "artifactVersionId", sourceVersion), 201);
            assertThat(registration.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            assertThat(registration.path("contentSha256").asString()).isEqualTo(sourceDigest);
            assertThat(registration.path("licenseProvenance").path("licenseId").asString()).isEqualTo("CC0-1.0");
            assertThat(host.ownerGet(BASE + "/" + id + "/readiness", 200).path("renderable").asBoolean()).isTrue();

            JsonNode rendered = host.ownerPost(BASE + "/" + id + "/renders", render("render-licensed", 1), 201);
            String renderId = rendered.path("renderId").asString();
            byte[] bytes = host.artifactBytes(renderId);
            assertThat(sha256(bytes)).isEqualTo(rendered.path("artifact").path("sha256").asString());
            Path output = host.work.resolve("licensed-storyboard.mp4");
            Files.write(output, bytes);
            assertThat(probe(output).path("streams").get(0).path("nb_read_frames").asString()).isEqualTo("50");
            assertThat(rendered.path("lineage").path("sources")).hasSize(2);
            for (JsonNode source : rendered.path("lineage").path("sources")) {
                assertThat(source.path("artifactId").asString()).isEqualTo(sourceId);
                assertThat(source.path("artifactVersionId").asString()).isEqualTo(sourceVersion);
            }
            JsonNode handoff = host.ownerPost(BASE + "/" + id + "/versions/1/review", Map.of(), 201);
            String caseId = handoff.path("review").path("reviewCaseId").asString();
            assertThat(handoff.path("renderId").asString()).isEqualTo(renderId);
            long revision = MediaDevStoryboardSupport.caseRevision(host.storage, caseId, true);
            host.ownerPost("/dev/v1/reviews/" + caseId + "/assignments",
                    assignment("assign-licensed", revision, host.other), 201);
            long assignedRevision = MediaDevStoryboardSupport.caseRevision(host.storage, caseId, false);
            HttpResponse<String> decision = host.other("POST", "/dev/v1/reviews/" + caseId + "/decisions",
                    decision("review-licensed", assignedRevision, "ACCEPT", "QUALITY"));
            assertThat(decision.statusCode()).as(decision.body()).isEqualTo(201);
            assertThat(JSON.readTree(decision.body()).path("establishesApproval").asBoolean()).isFalse();
            host.restart();
            JsonNode readback = host.ownerGet(BASE + "/" + id + "/versions/1/review", 200);
            assertThat(readback.path("renderId").asString()).isEqualTo(renderId);
            assertThat(readback.path("review").path("reviewCaseId").asString()).isEqualTo(caseId);
            assertThat(readback.path("review").path("acceptedByAssignedReviewer").asBoolean()).isTrue();
            assertThat(host.artifactBytes(renderId)).isEqualTo(bytes);
            host.markPassed();
        }
    }

    @Test
    void persistedScenePlanRendersFromPostgresAfterLauncherRestart() throws Exception {
        try (var receiver = new LocalAckReceiver("j09-test-receiver", "j09-upload-credential-0123456789",
                "j09-ack-signing-key-0123456789");
             StoryboardOidcHost host = StoryboardOidcHost.start(POSTGRES, LOCALSTACK,
                studioDeliveryEnvironment(receiver), (tenant, environment) ->
                        environment.put("MEDIA_DELIVERY_DEV_RECEIVER_TENANTS", tenant))) {
            receiver.dropAckAfterStore(1);
            Path sourceFrame = mediaRepositoryRoot().resolve(
                    "test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/source/png/big_buck_bunny_02402.png");
            byte[] sourceBytes = Files.readAllBytes(sourceFrame);
            String sourceSha256 = sha256(sourceBytes);
            assertThat(sourceSha256).isEqualTo("d4c93c588a1328fbfd15ebb2fa1e4e132a5893e018b1f56e423f1ebf22c6a4f0");
            String sourceArtifactId = host.upload("big_buck_bunny_02402.png", "image/png", sourceBytes);
            var storedSource = storedArtifact(host.postgres, host.tenant, host.principal, sourceArtifactId);
            String sourceVersionId = storedSource.versionId();
            assertThat(storedSource.sha256()).isEqualTo(sourceSha256);
            JsonNode license = host.registerLicensedFrame(sourceArtifactId, sourceVersionId);
            String licenseAttestationId = license.path("attestationId").asString();
            String sourceProvenanceRef = "verified-license:" + licenseAttestationId;
            assertThat(license.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
            assertThat(license.path("contentSha256").asString()).isEqualTo(sourceSha256);
            assertThat(license.path("licenseProvenance").path("sourceOwner").asString())
                    .isEqualTo("Blender Foundation");
            assertThat(license.path("licenseProvenance").path("publisher").asString()).isEqualTo("Xiph.org");
            assertThat(license.path("licenseProvenance").path("licenseId").asString()).isEqualTo("CC-BY-3.0");
            assertThat(license.path("licenseProvenance").path("requiredAttribution").asString())
                    .contains("Blender Foundation", "CC BY 3.0", "frame 02402");
            assertLicenseReadback(host, sourceArtifactId, sourceVersionId, licenseAttestationId, sourceSha256);
            assertLicensedSourceRecord(host, sourceArtifactId, sourceVersionId, sourceSha256,
                    licenseAttestationId, sourceProvenanceRef);

            String workspaceId = host.ownerGet("/dev/v1/context", 200)
                    .path("selectedAuthorizedWorkspaceId").asString();
            String projectId = host.ownerPost("/dev/v1/projects", Map.of(
                    "selectedAuthorizedWorkspaceId", workspaceId,
                    "title", "Persisted storyboard " + host.run,
                    "requestId", "persisted-storyboard-project-" + host.run), 201)
                    .path("project").path("projectId").asString();
            String initialHead = host.ownerGet("/dev/v1/projects/" + projectId, 200)
                    .path("currentRevision").path("revisionId").asString();
            JsonNode timelineCreated = host.ownerPost("/dev/v1/projects/" + projectId + "/timelines", Map.of(
                    "expectedHeadRevisionId", initialHead, "timelineId", "timeline-main",
                    "requestId", "persisted-storyboard-timeline-" + host.run), 201);
            String headWithTimeline = timelineCreated.path("revision").path("revisionId").asString();
            JsonNode timelineAuthored = host.ownerPost("/dev/v1/projects/" + projectId
                    + "/timelines/timeline-main/edits", Map.of("expectedHeadRevisionId", headWithTimeline,
                    "requestId", "persisted-storyboard-structure-" + host.run,
                    "edits", List.of(Map.of("type", "addScene", "sceneId", "scene-main", "order", 0),
                            track("video-main", "VIDEO", 0))), 201);
            String headWithTrack = timelineAuthored.path("revision").path("revisionId").asString();
            String timelineVersionBeforePlacement = timelineAuthored.path("revision").path("timelines")
                    .get(0).path("semanticVersionId").asString();
            writeStoryboardSourceUseSnapshot(host.environment,
                    host.work.resolve("storyboard-attach-policy-" + host.run + ".json"), host.run, "attach",
                    storyboardSourceUseRules(host, sourceArtifactId, sourceVersionId, sourceSha256,
                            sourceProvenanceRef, projectId, "timeline-main", headWithTrack, headWithTrack,
                            timelineVersionBeforePlacement, true));
            host.restart();
            assertLicenseReadback(host, sourceArtifactId, sourceVersionId, licenseAttestationId, sourceSha256);
            assertLicensedSourceRecord(host, sourceArtifactId, sourceVersionId, sourceSha256,
                    licenseAttestationId, sourceProvenanceRef);
            JsonNode timelinePlaced = host.ownerPost("/dev/v1/projects/" + projectId
                    + "/timelines/timeline-main/edits", Map.of("expectedHeadRevisionId", headWithTrack,
                    "requestId", "persisted-storyboard-source-" + host.run,
                    "edits", List.of(
                            clip("clip-red", "video-main", sourceArtifactId, sourceVersionId, 0, 2000, 0, 2000),
                            clip("clip-blue", "video-main", sourceArtifactId, sourceVersionId, 0, 2000, 1000, 2000),
                            clip("clip-blue-extra", "video-main", sourceArtifactId, sourceVersionId, 0, 1000, 4000, 1000))), 201);
            JsonNode revision = timelinePlaced.path("revision");
            String projectRevisionId = revision.path("revisionId").asString();
            JsonNode timeline = revision.path("timelines").get(0);
            String timelineVersionId = timeline.path("semanticVersionId").asString();
            seedExactSceneGraph(host.storage, projectId, projectRevisionId, List.of(
                    Map.entry(sourceArtifactId, sourceVersionId)));
            // Saving a plan with exact source references is authorized against the post-attachment project/timeline
            // revision. Refresh the policy binding for those exact identities before the plan save is evaluated.
            List<Map<String, Object>> planSaveAndRenderRules = new ArrayList<>();
            storyboardSourceUseRules(host, sourceArtifactId, sourceVersionId, sourceSha256, sourceProvenanceRef,
                    projectId, "timeline-main", projectRevisionId, projectRevisionId, timelineVersionId, true)
                    .forEach(rule -> planSaveAndRenderRules.add(policyRuleWithSuffix(rule, "plan-save")));
            storyboardSourceUseRules(host, sourceArtifactId, sourceVersionId, sourceSha256, sourceProvenanceRef,
                    projectId, "timeline-main", projectRevisionId, projectRevisionId, timelineVersionId, false)
                    .forEach(rule -> planSaveAndRenderRules.add(policyRuleWithSuffix(rule, "render")));
            writeStoryboardSourceUseSnapshot(host.environment,
                    host.work.resolve("storyboard-plan-save-render-policy-" + host.run + ".json"), host.run,
                    "plan-save-and-render", planSaveAndRenderRules);
            host.restart();

            Map<String, Object> planRef = canonicalRef("media.domain.scene-plan", Map.of(
                    "tenantId", host.tenant, "projectId", projectId,
                    "scenePlanId", "persisted-plan", "semanticVersion", "v1"));
            Map<String, Object> revisionRef = canonicalRef("media.domain.project-revision", Map.of(
                    "tenantId", host.tenant, "projectId", projectId, "revisionId", projectRevisionId));
            Map<String, Object> graphRef = canonicalRef("media.domain.scene-graph", Map.of(
                    "tenantId", host.tenant, "projectId", projectId,
                    "sceneGraphId", "persisted-graph", "semanticVersion", "graph-v1"));
            Map<String, Object> timelineRef = canonicalRef("media.domain.timeline", Map.of(
                    "tenantId", host.tenant, "projectId", projectId,
                    "timelineId", "timeline-main", "semanticVersionId", timelineVersionId));
            Map<String, Object> sourceRef = canonicalRef("media.domain.artifact-version", Map.of(
                    "tenantId", host.tenant, "artifactId", sourceArtifactId, "versionId", sourceVersionId));
            Map<String, Object> storyTimebase = Map.of("clockKind", "story", "clockId", "story-clock",
                    "streamId", "story-stream", "originRef", "story-origin",
                    "secondsPerTick", Map.of("numerator", "1", "denominator", "100"),
                    "originTicks", "0", "unit", "tick");
            Map<String, Object> redShot = Map.of("shotId", "planned-red", "order", 0, "intent", "BBB frame base shot",
                    "sourceVersionRefs", List.of(sourceRef), "interval", storyInterval(0, 200));
            Map<String, Object> blueShot = Map.of("shotId", "planned-blue", "order", 1, "intent", "BBB frame overlap shot",
                    "sourceVersionRefs", List.of(sourceRef), "interval", storyInterval(100, 300));
            Map<String, Object> gapShot = Map.of("shotId", "planned-after-gap", "order", 2,
                    "intent", "BBB frame after authored gap", "sourceVersionRefs", List.of(sourceRef),
                    "interval", storyInterval(400, 500));
            Map<String, Object> scene = Map.of("sceneId", "planned-scene", "order", 0,
                    "intent", "Single authored scene", "sourceVersionRefs", List.of(sourceRef),
                    "interval", storyInterval(0, 500), "continuity", "needs-review",
                    "shots", List.of(redShot, blueShot, gapShot));
            Map<String, Object> brief = Map.of("briefId", "persisted-brief", "semanticVersion", "brief-v1",
                    "purpose", "storyboard-preview", "narrative", "A single exact authorized test frame.",
                    "exactReferences", List.of(sourceRef));
            Map<String, Object> authoredFields = Map.of("storyTimebase", storyTimebase, "brief", brief,
                    "scenes", List.of(scene), "transitionSpecs", List.of());
            List<Map<String, Object>> expectedShotBindings = List.of(
                    Map.of("sceneId", "planned-scene", "shotId", "planned-red", "clipId", "clip-red", "layerOrder", 0),
                    Map.of("sceneId", "planned-scene", "shotId", "planned-blue", "clipId", "clip-blue", "layerOrder", 1),
                    Map.of("sceneId", "planned-scene", "shotId", "planned-after-gap", "clipId", "clip-blue-extra", "layerOrder", 2));
            JsonNode browserJourney = runMediaStudioStoryboardBrowser(host, projectId, projectRevisionId,
                    "persisted-plan", "v1", "clip-blue-extra", expectedShotBindings, List.of(graphRef), authoredFields);
            String deliveryRequest = browserJourney.path("deliveryRequestId").asString();
            assertThat(deliveryRequest).isNotBlank();
            String renderedId = browserJourney.path("renderResponseBody").path("renderId").asString();
            String deliveryKey = sha256((host.tenant + "\u0000" + host.principal + "\u0000" + deliveryRequest)
                    .getBytes(StandardCharsets.UTF_8));
            assertThat(receiver.storedBytes(deliveryKey)).isEqualTo(host.artifactBytes(renderedId));
            assertThat(receiver.putRequests()).as("lost ACK is reconciled without another upload").isEqualTo(1);
            assertThat(host.ownerGet("/dev/v1/exports/" + deliveryRequest, 200).path("ackState").asString())
                    .isEqualTo("DELIVERED");
            assertThat(browserJourney.path("event").asString()).isEqualTo("studio-storyboard-rendered");
            assertThat(browserJourney.path("projectId").asString()).isEqualTo(projectId);
            assertThat(browserJourney.path("revisionId").asString()).isEqualTo(projectRevisionId);
            Map<String, Object> saveCommand = readJsonObject(browserJourney.path("saveRequestBody").asString());
            String saveRequestId = saveCommand.get("requestId").toString();
            JsonNode saved = browserJourney.path("saveResponseBody");
            assertThat(saved.path("outcome").asString()).isEqualTo("ACKNOWLEDGED");
            assertThat(saved.path("persistedEdition").path("state").asString()).isEqualTo("PERSISTED_DRAFT");
            assertThat(saved.path("boundRefs").path("orderedSceneRefs").get(0).path("identity")
                    .path("semanticVersion").asString()).isEqualTo("graph-v1");
            assertThat(saved.path("persistedEdition").path("scenePlanRef").path("identity").path("projectId")
                    .asString()).isEqualTo(projectId);
            assertThat(saved.path("persistedEdition").path("scenePlanRef").path("identity").path("semanticVersion")
                    .asString()).isEqualTo("v1");
            assertThat(saved.path("persistedEdition").path("projectRevisionRef").path("identity").path("revisionId")
                    .asString()).isEqualTo(projectRevisionId);
            assertThat(saved.path("boundRefs").path("timelineRef").path("identity").path("semanticVersionId")
                    .asString()).isEqualTo(timelineVersionId);
            JsonNode ownerReceipt = saved.path("ownerReceipt");
            String targetDigest = "sha256:" + sha256(com.ghatana.media.runtime.MediaJobRequestFingerprint
                    .canonicalJson(planRef).getBytes(StandardCharsets.UTF_8));
            String storeReceiptRef = ownerReceipt.path("storeReceiptRef").asString();
            String acceptedAt = ownerReceipt.path("acceptedAt").asString();
            assertThat(ownerReceipt.path("requestId").asString()).isEqualTo(saveRequestId);
            assertThat(ownerReceipt.path("targetDigest").asString()).isEqualTo(targetDigest);
            assertThat(storeReceiptRef).isNotBlank();
            assertThat(acceptedAt).isNotBlank();
            assertThat(ownerReceipt.path("receiptDigest").asString()).isEqualTo("sha256:" + sha256((saveRequestId
                    + "\u0000" + targetDigest + "\u0000" + storeReceiptRef + "\u0000" + acceptedAt)
                    .getBytes(StandardCharsets.UTF_8)));

            Map<String, Object> renderRequest = readJsonObject(browserJourney.path("renderRequestBody").asString());
            String renderPath = "/dev/v1/projects/" + projectId + "/renders";
            JsonNode rendered = browserJourney.path("renderResponseBody");
            String renderId = rendered.path("renderId").asString();
            assertThat(renderId).isNotBlank();
            assertThat(renderRequest.get("storyboardRenderBinding")).isNotNull();
            assertThat(browserJourney.path("readbackResponseBody").path("renderId").asString()).isEqualTo(renderId);

            // The browser saved the plan and rendered it through the same real launcher. Restart now and prove both
            // the immutable save receipt and the registered output still read back from PostgreSQL/S3.
            host.restart();
            assertLicenseReadback(host, sourceArtifactId, sourceVersionId, licenseAttestationId, sourceSha256);
            assertLicensedSourceRecord(host, sourceArtifactId, sourceVersionId, sourceSha256,
                    licenseAttestationId, sourceProvenanceRef);
            JsonNode saveReplay = host.ownerPost("/dev/v1/projects/" + projectId + "/storyboard-plans", saveCommand, 200);
            assertThat(saveReplay.path("ownerReceipt")).as("exact durable save receipt survives restart")
                    .isEqualTo(ownerReceipt);
            assertThat(saveReplay.path("persistedEdition")).isEqualTo(saved.path("persistedEdition"));
            assertThat(saveReplay.path("boundRefs")).isEqualTo(saved.path("boundRefs"));
            JsonNode durableRenderReadback = host.ownerGet(renderPath + "/" + renderId, 200);
            assertThat(durableRenderReadback.path("lineage")).isEqualTo(rendered.path("lineage"));
            String reviewCaseId = browserJourney.path("reviewCaseId").asString();
            assertThat(reviewCaseId).isNotBlank();
            JsonNode durableReview = host.ownerGet("/dev/v1/reviews/" + reviewCaseId, 200);
            assertThat(durableReview.path("subject").path("reference").asString()).isEqualTo(
                    "artifact_version:" + rendered.path("artifact").path("artifactId").asString()
                            + "@" + rendered.path("artifact").path("artifactVersionId").asString());
            assertThat(durableReview.path("subject")).isEqualTo(browserJourney.path("reviewBody").path("subject"));
            assertThat(durableReview.path("reviewState").path("establishesApproval").asBoolean()).isFalse();
            assertThat(durableReview.path("reviewState").path("humanReviewApproval").asBoolean()).isFalse();
            assertThat(durableReview.path("records")).hasSize(1);
            assertThat(durableReview.path("records").get(0).path("principalId").asString()).isEqualTo(host.other);
            assertThat(durableReview.path("records").get(0).path("decision").asString()).isEqualTo("ACCEPT");
            assertThat(host.other("GET", "/dev/v1/reviews/" + reviewCaseId, null).statusCode()).isEqualTo(200);
            assertThat(host.foreignTenant("GET", "/dev/v1/reviews/" + reviewCaseId, null).statusCode()).isEqualTo(404);
            assertProjectSourceDecision(host, sourceArtifactId, sourceVersionId,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE,
                    "LOCAL_METADATA_REFERENCE", "", "", host.auth.workspace(), host.auth.workspace(), projectId,
                    headWithTrack, headWithTrack, "timeline-main", timelineVersionBeforePlacement);
            assertThat(browserJourney.path("renderResponseStatus").asInt()).isEqualTo(201);
            assertThat(rendered.path("lineage").path("projectId").asString()).isEqualTo(projectId);
            assertThat(rendered.path("lineage").path("revisionId").asString()).isEqualTo(projectRevisionId);
            assertThat(rendered.path("lineage").path("timelineId").asString()).isEqualTo("timeline-main");
            assertProjectSourceDecision(host, sourceArtifactId, sourceVersionId,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE,
                    "WORKSPACE_BOUND_PROCESSING",
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER_VERSION,
                    host.auth.workspace(), host.auth.workspace(), projectId,
                    projectRevisionId, projectRevisionId, "timeline-main", timelineVersionId);
            JsonNode lineage = rendered.path("lineage");
            assertThat(lineage.path("storyboardPlanId").asString()).isEqualTo("persisted-plan");
            assertThat(lineage.path("storyboardPlanSemanticVersion").asString()).isEqualTo("v1");
            assertThat(lineage.path("storyboardRenderDisposition").asString()).isEqualTo("DEV_ONLY_PREVIEW");
            assertThat(lineage.path("timelineSemanticVersionId").asString()).isEqualTo(timelineVersionId);
            assertThat(lineage.path("storyboardSceneGraphs").get(0).path("sceneGraphId").asString())
                    .isEqualTo("persisted-graph");
            assertThat(lineage.path("storyboardSceneGraphs").get(0).path("semanticVersion").asString())
                    .isEqualTo("graph-v1");
            assertThat(lineage.path("storyboardSceneGraphs").get(0).path("tenantId").asString()).isEqualTo(host.tenant);
            assertThat(lineage.path("storyboardSceneGraphs").get(0).path("projectId").asString()).isEqualTo(projectId);
            assertThat(lineage.path("storyboardTimebase").path("clockId").asString()).isEqualTo("story-clock");
            assertThat(lineage.path("storyboardTimebase").path("streamId").asString()).isEqualTo("story-stream");
            assertThat(lineage.path("storyboardTimebase").path("originRef").asString()).isEqualTo("story-origin");
            assertThat(lineage.path("storyboardTimebase").path("ticksPerSecondNumerator").asString()).isEqualTo("100");
            assertThat(lineage.path("storyboardTimebase").path("ticksPerSecondDenominator").asString()).isEqualTo("1");
            assertThat(lineage.path("storyboardShots").get(0).path("shotId").asString()).isEqualTo("planned-red");
            assertThat(lineage.path("storyboardShots").get(0).path("sceneId").asString()).isEqualTo("planned-scene");
            assertThat(lineage.path("storyboardShots").get(0).path("clipId").asString()).isEqualTo("clip-red");
            assertThat(lineage.path("storyboardShots").get(0).path("layerOrder").asInt()).isZero();
            assertThat(lineage.path("storyboardShots").get(0).path("authoredSceneOrder").asInt()).isZero();
            assertThat(lineage.path("storyboardShots").get(0).path("authoredShotOrder").asInt()).isZero();
            assertThat(lineage.path("storyboardShots").get(0).path("authoredStoryStart").path("ticks").asString())
                    .isEqualTo("0");
            assertThat(lineage.path("storyboardShots").get(0).path("authoredStoryStart").path("clock").asString())
                    .isEqualTo("STORY");
            assertThat(lineage.path("storyboardShots").get(0).path("authoredStoryDuration").path("ticks").asString())
                    .isEqualTo("200");
            assertThat(lineage.path("storyboardShots").get(1).path("authoredStoryStart").path("ticks").asString())
                    .isEqualTo("100");
            assertThat(lineage.path("storyboardShots").get(1).path("authoredStoryDuration").path("ticks").asString())
                    .isEqualTo("200");
            assertThat(lineage.path("storyboardShots").get(1).path("shotId").asString()).isEqualTo("planned-blue");
            assertThat(lineage.path("storyboardShots").get(1).path("sceneId").asString()).isEqualTo("planned-scene");
            assertThat(lineage.path("storyboardShots").get(1).path("clipId").asString()).isEqualTo("clip-blue");
            assertThat(lineage.path("storyboardShots").get(1).path("layerOrder").asInt()).isEqualTo(1);
            assertThat(lineage.path("storyboardShots").get(1).path("authoredShotOrder").asInt()).isEqualTo(1);
            assertThat(lineage.path("storyboardShots").get(2).path("authoredStoryStart").path("ticks").asString())
                    .isEqualTo("400");
            assertThat(lineage.path("storyboardShots").get(2).path("shotId").asString()).isEqualTo("planned-after-gap");
            assertThat(lineage.path("storyboardShots").get(2).path("sceneId").asString()).isEqualTo("planned-scene");
            assertThat(lineage.path("storyboardShots").get(2).path("clipId").asString()).isEqualTo("clip-blue-extra");
            assertThat(lineage.path("storyboardShots").get(2).path("layerOrder").asInt()).isEqualTo(2);
            assertThat(lineage.path("storyboardShots").get(2).path("authoredShotOrder").asInt()).isEqualTo(2);
            assertThat(lineage.path("storyboardShots").get(2).path("authoredStoryDuration").path("ticks").asString())
                    .isEqualTo("100");
            assertThat(lineage.path("storyboardShots").get(2).path("outputStoryStart").path("ticks").asString())
                    .isEqualTo("400");
            assertThat(lineage.path("storyboardShots").get(2).path("outputStoryStart").path("clock").asString())
                    .isEqualTo("STORY");
            assertThat(lineage.path("frameCount").asInt()).isEqualTo(125);
            assertThat(lineage.path("sources").get(0).path("shotId").asString()).isEqualTo("planned-red");
            assertThat(lineage.path("sources").get(0).path("artifactId").asString()).isEqualTo(sourceArtifactId);
            assertThat(lineage.path("sources").get(0).path("artifactVersionId").asString()).isEqualTo(sourceVersionId);
            assertThat(lineage.path("sources").get(1).path("shotId").asString()).isEqualTo("planned-blue");
            assertThat(lineage.path("sources").get(1).path("artifactId").asString()).isEqualTo(sourceArtifactId);
            assertThat(lineage.path("sources").get(1).path("artifactVersionId").asString()).isEqualTo(sourceVersionId);
            assertThat(lineage.path("sources").get(2).path("shotId").asString()).isEqualTo("planned-after-gap");
            assertThat(lineage.path("sources").get(2).path("artifactId").asString()).isEqualTo(sourceArtifactId);
            assertThat(lineage.path("sources").get(2).path("artifactVersionId").asString()).isEqualTo(sourceVersionId);
            byte[] renderedBytes = host.artifactBytes(renderId);
            assertThat(sha256(renderedBytes)).isEqualTo(rendered.path("artifact").path("sha256").asString());
            try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(renderedBytes))) {
                var reader = ImageIO.getImageReadersByFormatName("gif").next();
                try {
                    reader.setInput(input, false, false);
                    assertThat(reader.getNumImages(true)).isEqualTo(125);
                    BufferedImage baseFrame = reader.read(0);
                    int activePixel = baseFrame.getRGB(16, 16);
                    assertThat(activePixel).as("the licensed BBB frame is visible in the rendered image")
                            .isNotEqualTo(0xff000000);
                    for (int frame = 0; frame < 125; frame++) {
                        BufferedImage decoded = reader.read(frame);
                        int expected = frame >= 75 && frame < 100 ? 0xff000000 : activePixel;
                        assertThat(decoded.getRGB(16, 16)).as("authored interval at frame %d", frame)
                                .isEqualTo(expected);
                    }
                } finally {
                    reader.dispose();
                }
            }

            JsonNode replay = host.ownerPost(renderPath, renderRequest, 200);
            assertThat(replay.path("renderId").asString()).isEqualTo(renderId);
            assertThat(replay.path("artifact").path("sha256").asString())
                    .as("exact request replay returns the same immutable rendered bytes")
                    .isEqualTo(rendered.path("artifact").path("sha256").asString());
            JsonNode readbackLineage = host.ownerGet(renderPath + "/" + renderId, 200).path("lineage");
            assertThat(readbackLineage.path("storyboardPlanId").asString()).isEqualTo("persisted-plan");
            assertThat(readbackLineage).as("durable output lineage is unchanged on exact replay")
                    .isEqualTo(lineage);
            assertThat(readbackLineage.path("storyboardSceneGraphs").get(0))
                    .isEqualTo(lineage.path("storyboardSceneGraphs").get(0));
            assertThat(projectRenderRows(host, renderRequest.get("requestId").toString())).isEqualTo(1);

            // A current rights revocation blocks a new use of the same persisted plan and cannot create a second output.
            host.licenseRegistrarPost("/dev/v1/rights/license-registrations/" + licenseAttestationId + "/revoke",
                    Map.of("reason", "TEST: revoke exact BBB licensed source"), 200);
            Map<String, Object> deniedRequest = new LinkedHashMap<>(renderRequest);
            deniedRequest.put("requestId", "persisted-storyboard-denied-render-" + host.run);
            HttpResponse<String> denied = host.owner("POST", renderPath, deniedRequest);
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            assertThat(code(denied)).isEqualTo("SOURCE_USE_REVOKED");
            assertThat(projectRenderRows(host, deniedRequest.get("requestId").toString())).isZero();
            assertThat(projectRenderRows(host, renderRequest.get("requestId").toString())).isEqualTo(1);

            host.ownerPost("/dev/v1/projects/" + projectId + "/timelines/timeline-main/edits", Map.of(
                    "expectedHeadRevisionId", projectRevisionId,
                    "requestId", "persisted-storyboard-stale-head-" + host.run,
                    "edits", List.of(track("later-track", "OVERLAY", 1))), 201);
            Map<String, Object> staleRequest = new LinkedHashMap<>(renderRequest);
            staleRequest.put("requestId", "persisted-storyboard-stale-render-" + host.run);
            HttpResponse<String> stale = host.owner("POST", renderPath, staleRequest);
            assertThat(stale.statusCode()).as(stale.body()).isEqualTo(422);
            assertThat(code(stale)).isEqualTo("STORYBOARD_BINDING_STALE");
            assertThat(projectRenderRows(host, staleRequest.get("requestId").toString())).isZero();
            host.markPassed();
        }
    }

    private static JsonNode runMediaStudioStoryboardBrowser(StoryboardOidcHost host, String projectId,
            String revisionId, String planId, String semanticVersion, String finalShotClipId,
            List<Map<String, Object>> expectedShotBindings,
            List<Map<String, Object>> sceneRefs, Map<String, Object> authoredFields) throws Exception {
        Path repoRoot = mediaRepositoryRoot();
        Path script = repoRoot.resolve("apps/media-studio/test/media-studio-live-browser.mjs");
        Path viteBinary = repoRoot.resolve("apps/media-studio/node_modules/vite/bin/vite.js");
        if (!Files.isRegularFile(viteBinary)) viteBinary = repoRoot.resolve("apps/media-experience-explorer/node_modules/vite/bin/vite.js");
        Path playwrightModule = repoRoot.resolve("node_modules/playwright/index.mjs");
        if (!Files.isRegularFile(playwrightModule)) playwrightModule = repoRoot.resolve("apps/media-experience-explorer/node_modules/playwright/index.mjs");
        assertThat(script).exists();
        assertThat(viteBinary).as("the pinned workspace Vite executable").exists();
        assertThat(playwrightModule).as("the pinned Playwright ESM entrypoint").exists();
        Path vitePackage = viteBinary.toRealPath().getParent().getParent().resolve("package.json");
        String viteVersion = JSON.readTree(Files.readString(vitePackage)).path("version").asString();
        int studioPort = MediaDevProjectTimelineRestartIT.freePort();
        ProcessBuilder builder = new ProcessBuilder("node", script.toString());
        builder.directory(repoRoot.toFile());
        builder.redirectError(ProcessBuilder.Redirect.appendTo(host.log.toFile()));
        Map<String, String> env = builder.environment();
        env.put("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT", Integer.toString(host.port));
        env.put("MEDIA_J01_STUDIO_PORT", Integer.toString(studioPort));
        env.put("MEDIA_J01_OWNER_USER", "storyboard-test-owner");
        env.put("MEDIA_J01_TEST_PASSWORD", "test-fixture-does-not-prompt");
        env.put("MEDIA_J01_OWNER_TENANT", host.tenant);
        env.put("VITE_MEDIA_OIDC_ISSUER", host.auth.issuer());
        env.put("VITE_MEDIA_OIDC_CLIENT_ID", "ghatana-media-explorer");
        env.put("MEDIA_DEV_VITE_BINARY", viteBinary.toString());
        env.put("MEDIA_DEV_VITE_VERSION", viteVersion);
        env.put("MEDIA_DEV_PLAYWRIGHT_MODULE", playwrightModule.toString());
        env.put("MEDIA_STUDIO_VISUAL_MODE", "off");
        env.put("MEDIA_J09_STUDIO_STORYBOARD_ONLY", "true");
        env.put("MEDIA_J09_STUDIO_TEST_ACCESS_TOKEN", host.token);
        env.put("MEDIA_J09_STUDIO_PROJECT_ID", projectId);
        env.put("MEDIA_J09_STUDIO_REVISION_ID", revisionId);
        env.put("MEDIA_J09_STUDIO_PLAN_ID", planId);
        env.put("MEDIA_J09_STUDIO_PLAN_VERSION", semanticVersion);
        env.put("MEDIA_J09_STUDIO_CLIP_ID", finalShotClipId);
        env.put("MEDIA_J09_STUDIO_SCENE_REFS", JSON.writeValueAsString(sceneRefs));
        env.put("MEDIA_J09_STUDIO_AUTHORED_FIELDS", JSON.writeValueAsString(authoredFields));
        Process browser = builder.start();
        try (BufferedReader output = new BufferedReader(new InputStreamReader(browser.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter input = new BufferedWriter(new OutputStreamWriter(browser.getOutputStream(), StandardCharsets.UTF_8))) {
            JsonNode savedInBrowser = readStudioBrowserEvent(browser, output, "studio-storyboard-plan-saved", host.log);
            assertThat(savedInBrowser.path("projectId").asString()).isEqualTo(projectId);
            assertThat(savedInBrowser.path("revisionId").asString()).isEqualTo(revisionId);
            Map<String, Object> saveCommand = readJsonObject(savedInBrowser.path("saveRequestBody").asString());
            JsonNode browserSaveResponse = savedInBrowser.path("saveResponseBody");
            // Restart after the authenticated browser save but before allowing its renderer request. The exact
            // idempotent save replay reopens the immutable edition and receipt from PostgreSQL; the following
            // browser render must resolve that edition through the freshly composed project-render runtime.
            host.restart();
            JsonNode durableSaveReadback = host.ownerPost("/dev/v1/projects/" + projectId + "/storyboard-plans",
                    saveCommand, 200);
            assertThat(durableSaveReadback.path("ownerReceipt")).isEqualTo(browserSaveResponse.path("ownerReceipt"));
            assertThat(durableSaveReadback.path("persistedEdition")).isEqualTo(browserSaveResponse.path("persistedEdition"));
            assertThat(durableSaveReadback.path("boundRefs")).isEqualTo(browserSaveResponse.path("boundRefs"));
            input.write("studio-storyboard-render-armed\n");
            input.flush();

            JsonNode renderAttempt = readStudioBrowserEvent(browser, output, "studio-storyboard-render-attempt", host.log);
            Map<String, Object> renderRequest = readJsonObject(renderAttempt.path("renderRequestBody").asString());
            @SuppressWarnings("unchecked")
            Map<String, Object> storyboardBinding = (Map<String, Object>) renderRequest.get("storyboardRenderBinding");
            assertThat(storyboardBinding).as("Studio's intercepted render request binds the saved edition; request=%s",
                            renderAttempt.path("renderRequestBody").asString())
                    .isNotNull()
                    .containsEntry("scenePlanId", planId)
                    .containsEntry("semanticVersion", semanticVersion)
                    .containsEntry("gapPolicy", "BLACK");
            assertThat(storyboardBinding.get("shotBindings"))
                    .as("the request maps every authored shot to its exact selected timeline clip")
                    .isEqualTo(expectedShotBindings);
            String renderPath = "/dev/v1/projects/" + projectId + "/renders";
            HttpResponse<String> nonOwnerRender = host.other("POST", renderPath, renderRequest);
            assertThat(nonOwnerRender.statusCode()).as(nonOwnerRender.body()).isEqualTo(404);
            HttpResponse<String> foreignTenantRender = host.foreignTenant("POST", renderPath, renderRequest);
            assertThat(foreignTenantRender.statusCode()).as(foreignTenantRender.body()).isEqualTo(404);
            assertThat(projectRenderRows(host, renderRequest.get("requestId").toString()))
                    .as("the exact browser request has no unauthorized output side effects")
                    .isZero();
            input.write("studio-storyboard-render-authorized\n");
            input.flush();

            JsonNode renderResponse = readStudioBrowserEvent(browser, output,
                    "studio-storyboard-render-response", host.log);
            assertThat(renderResponse.path("renderResponseStatus").asInt()).isEqualTo(201);
            JsonNode renderResponseBody = renderResponse.path("renderResponseBody");
            assertThat(renderResponseBody.path("lineage").path("storyboardPlanId").asString())
                    .as("the actual HTTP render response must carry the exact ScenePlan lineage: %s",
                            renderResponseBody.path("lineage").toString())
                    .isEqualTo(planId);
            assertThat(renderResponseBody.path("lineage").path("storyboardPlanSemanticVersion").asString())
                    .isEqualTo(semanticVersion);
            JsonNode responseShots = renderResponseBody.path("lineage").path("storyboardShots");
            assertThat(responseShots.isArray()).as("renderer response shot lineage is an array").isTrue();
            assertThat(responseShots.size()).as("renderer returns every authored shot").isEqualTo(expectedShotBindings.size());

            JsonNode review = readStudioBrowserEvent(browser, output, "studio-storyboard-review-opened", host.log);
            String caseId = review.path("reviewCaseId").asString();
            String artifactId = renderResponseBody.path("artifact").path("artifactId").asString();
            String versionId = renderResponseBody.path("artifact").path("artifactVersionId").asString();
            String reviewPath = "/dev/v1/reviews/" + caseId;
            JsonNode opened = host.ownerGet(reviewPath, 200);
            assertThat(opened.path("subject").path("reference").asString())
                    .isEqualTo("artifact_version:" + artifactId + "@" + versionId);
            host.ownerPost(reviewPath + "/assignments", Map.of("requestId", "studio-assign-" + host.run,
                    "expectedCaseRevision", opened.path("caseRevision").asLong(), "reviewerPrincipalId", host.other,
                    "scopes", List.of("APPROVAL"), "expiresAt", java.time.Instant.now().plusSeconds(1200).toString()), 201);
            long assignedRevision = host.ownerGet(reviewPath, 200).path("caseRevision").asLong();
            var accepted = host.other("POST", reviewPath + "/decisions", Map.of("requestId", "studio-review-" + host.run,
                    "expectedCaseRevision", assignedRevision, "decision", "ACCEPT", "scope", "APPROVAL",
                    "reason", "TEST_ONLY: synthetic reviewer checks the exact rendered version", "confirmed", true));
            assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
            assertThat(JSON.readTree(accepted.body()).path("establishesApproval").asBoolean()).isFalse();
            JsonNode declaration = host.ownerPost("/dev/v1/rights/attestations", Map.of("artifactId", artifactId,
                    "artifactVersionId", versionId, "statementKind", "MEDIA_RIGHTS", "scopes", List.of("EXTERNAL_DELIVERY"),
                    "basis", "TEST_ONLY: generated render in the isolated Studio integration test"), 201);
            var confirmed = host.other("POST", "/dev/v1/rights/attestations/" + declaration.path("attestationId").asString()
                    + "/confirm", Map.of());
            assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
            input.write("studio-storyboard-delivery-authorized\n");
            input.flush();

            JsonNode completed = readStudioBrowserEvent(browser, output, "studio-storyboard-rendered", host.log);
            assertThat(completed.path("projectId").asString()).isEqualTo(projectId);
            assertThat(completed.path("revisionId").asString()).isEqualTo(revisionId);
            assertThat(completed.path("saveRequestBody").asString()).isEqualTo(savedInBrowser.path("saveRequestBody").asString());
            assertThat(completed.path("renderRequestBody").asString()).isEqualTo(renderAttempt.path("renderRequestBody").asString());
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).as("Studio browser process completion").isTrue();
            assertThat(browser.exitValue()).as("pinned Studio browser journey; see " + host.log).isZero();
            return completed;
        } finally {
            if (browser.isAlive()) {
                browser.descendants().forEach(ProcessHandle::destroyForcibly);
                browser.destroyForcibly();
            }
        }
    }

    private static JsonNode readStudioBrowserEvent(Process browser, BufferedReader output, String expectedEvent,
            Path log) throws Exception {
        FutureTask<String> lineTask = new FutureTask<>(output::readLine);
        Thread reader = new Thread(lineTask, "media-studio-j09-storyboard-browser-output");
        reader.setDaemon(true);
        reader.start();
        String line;
        try {
            line = lineTask.get(600, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            browser.descendants().forEach(ProcessHandle::destroyForcibly);
            browser.destroyForcibly();
            throw new AssertionError("Timed out waiting for Studio browser event " + expectedEvent
                    + "; host log: " + log, timeout);
        }
        assertThat(line).as("browser event " + expectedEvent + "; host log: " + log).isNotNull();
        JsonNode event = JSON.readTree(line);
        assertThat(event.path("event").asString()).as(line).isEqualTo(expectedEvent);
        return event;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readJsonObject(String raw) throws Exception {
        JsonNode value = JSON.readTree(raw);
        assertThat(value.isObject()).isTrue();
        return (Map<String, Object>) JSON.convertValue(value, Map.class);
    }

    /** OIDC-only local test identities for generated media; claims and declarations are TEST_ONLY fixtures. */
    static final class StoryboardOidcHost implements AutoCloseable {
        private static final String TEST_ONLY_BASIS = "TEST_ONLY: source bytes generated by this integration test; "
                + "synthetic test-principal statement, not external, owner, or legal rights evidence.";
        private static final List<String> PERMISSIONS = List.of("media:project:dev:read", "media:project:dev:write",
                "media:project:dev:create", "media:artifact:create", "media:artifact:read", "media:artifact:write",
                "media:delivery:dev:export", "media:delivery:dev:read");
        private static final Set<String> MEMBERSHIP_SCOPES = Set.of(
                "media.operation-slice.create-project.v1",
                "media.operation.artifact.derive.v1",
                "media.operation.project-timeline.read.v1",
                "media.operation.project-timeline.write.v1",
                "media.operation.action.submit-render.v1");

        final Host storage;
        final MediaDevIssuerHeadlessAuthFixture auth;
        final String principal;
        final String other;
        final String token;
        final String otherToken;
        final String foreignTenant;
        final String foreignToken;
        final MediaDevIssuerHeadlessAuthFixture.TestMember otherMember;
        final MediaDevIssuerHeadlessAuthFixture.TestMember foreignMember;
        final String tenant;
        final String run;
        final String bucket;
        final String schema;
        final PostgreSQLContainer<?> postgres;
        final LocalStackContainer localstack;
        final int port;
        final Path work;
        final Path services;
        final Path log;
        final String classpath;
        final Map<String, String> environment;

        private StoryboardOidcHost(Host storage, MediaDevIssuerHeadlessAuthFixture auth, String token,
                MediaDevIssuerHeadlessAuthFixture.TestMember otherMember, String otherToken,
                MediaDevIssuerHeadlessAuthFixture.TestMember foreignMember, String foreignToken) {
            this.storage = storage;
            this.auth = auth;
            this.principal = auth.principal();
            this.otherMember = otherMember;
            this.other = otherMember.principal();
            this.token = token;
            this.otherToken = otherToken;
            this.foreignMember = foreignMember;
            this.foreignTenant = foreignMember.tenant();
            this.foreignToken = foreignToken;
            this.tenant = storage.tenant;
            this.run = storage.run;
            this.bucket = storage.bucket;
            this.schema = storage.schema;
            this.postgres = storage.postgres;
            this.localstack = storage.localstack;
            this.port = storage.port;
            this.work = storage.work;
            this.services = storage.services;
            this.log = storage.log;
            this.classpath = storage.classpath;
            this.environment = storage.environment;
        }

        static StoryboardOidcHost start(PostgreSQLContainer<?> postgres, LocalStackContainer localstack,
                Map<String, String> extraEnvironment) throws Exception {
            return start(postgres, localstack, extraEnvironment, (tenant, environment) -> { });
        }

        static StoryboardOidcHost start(PostgreSQLContainer<?> postgres, LocalStackContainer localstack,
                Map<String, String> extraEnvironment,
                java.util.function.BiConsumer<String, Map<String, String>> configureTenant) throws Exception {
            Host storage = new Host(postgres, localstack, extraEnvironment);
            MediaDevIssuerHeadlessAuthFixture auth = null;
            try {
                configureTenant.accept(storage.tenant, storage.environment);
                String authRun = UUID.randomUUID().toString().replace("-", "");
                auth = new MediaDevIssuerHeadlessAuthFixture(postgres, storage.services.resolve("shared-auth"),
                        authRun, storage.tenant, "storyboard-test-owner-" + storage.run, MEMBERSHIP_SCOPES);
                MediaDevIssuerHeadlessAuthFixture.TestMember otherMember = auth.addMember(storage.tenant,
                        "storyboard-test-other-" + storage.run, MEMBERSHIP_SCOPES);
                String otherToken = auth.syntheticHumanExplorerToken(otherMember.tenant(), otherMember.subject(),
                        PERMISSIONS, 840);
                MediaDevIssuerHeadlessAuthFixture.TestMember foreignMember = auth.addMember(
                        "tenant-storyboard-foreign-" + storage.run, "storyboard-test-foreign-" + storage.run,
                        MEMBERSHIP_SCOPES);
                String foreignToken = auth.syntheticHumanExplorerToken(foreignMember.tenant(),
                        foreignMember.subject(), PERMISSIONS, 840);
                auth.configure(storage.environment);
                if (storage.environment.containsKey("MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE")) {
                    auth.configureLicenseRegistrar(storage.environment, LICENSE_REGISTRAR_SUBJECT,
                            storage.work.resolve("storyboard-license-registrar-secret"));
                }
                String token = auth.syntheticHumanExplorerToken(PERMISSIONS, 840);
                storage.launcher = startLauncher(storage.classpath, storage.environment, storage.log);
                awaitReady(storage.launcher, storage.port);
                auth.selectWorkspaceContext(storage.port, token);
                auth.selectWorkspaceContext(storage.port, otherToken, otherMember.tenant(), otherMember.workspace());
                auth.selectWorkspaceContext(storage.port, foreignToken, foreignMember.tenant(), foreignMember.workspace());
                auth.selectWorkspaceContext(storage.port, token);
                return new StoryboardOidcHost(storage, auth, token, otherMember, otherToken, foreignMember, foreignToken);
            } catch (Exception failure) {
                if (storage.launcher != null && storage.launcher.isAlive()) {
                    try { stopLauncher(storage.launcher); }
                    catch (Exception closeFailure) { failure.addSuppressed(closeFailure); }
                }
                if (auth != null) {
                    try { auth.close(); }
                    catch (Exception closeFailure) { failure.addSuppressed(closeFailure); }
                }
                try { storage.close(); }
                catch (Exception closeFailure) { failure.addSuppressed(closeFailure); }
                throw failure;
            }
        }

        JsonNode ownerPost(String path, Object body, int status) throws Exception {
            return MediaDevLiveFixtures.post(port, tenant, token, path, body, status);
        }

        JsonNode ownerGet(String path, int status) throws Exception {
            return MediaDevLiveFixtures.get(port, tenant, token, path, status);
        }

        JsonNode registerLicensedFrame(String artifactId, String versionId) throws Exception {
            return licenseRegistrarPost("/dev/v1/rights/license-registrations", Map.of(
                    "catalogEntryId", BBB_LICENSE_CATALOG_ID,
                    "artifactId", artifactId,
                    "artifactVersionId", versionId), 201);
        }

        JsonNode licenseRegistrarPost(String path, Object body, int status) throws Exception {
            String registrarToken = auth.syntheticLicenseRegistrarToken(
                    tenant, LICENSE_REGISTRAR_SUBJECT, 840);
            return MediaDevLiveFixtures.post(port, tenant, registrarToken, path, body, status);
        }

        HttpResponse<String> owner(String method, String path, Object body) throws Exception {
            return MediaDevLiveFixtures.send(port, tenant, token, method, path,
                    body == null ? null : JSON.writeValueAsString(body));
        }

        HttpResponse<String> other(String method, String path, Object body) throws Exception {
            auth.selectWorkspaceContext(port, otherToken, otherMember.tenant(), otherMember.workspace());
            return MediaDevLiveFixtures.send(port, tenant, otherToken, method, path,
                    body == null ? null : JSON.writeValueAsString(body));
        }

        HttpResponse<String> foreignTenant(String method, String path, Object body) throws Exception {
            auth.selectWorkspaceContext(port, foreignToken, foreignMember.tenant(), foreignMember.workspace());
            return MediaDevLiveFixtures.send(port, foreignMember.tenant(), foreignToken, method, path,
                    body == null ? null : JSON.writeValueAsString(body));
        }

        String upload(String fileName, String contentType, byte[] bytes) throws Exception {
            return MediaDevLiveFixtures.upload(port, tenant, principal, token, run + "-" + fileName,
                    fileName, contentType, bytes);
        }

        String uploadAsOther(String key, String fileName, String contentType, byte[] bytes) throws Exception {
            auth.selectWorkspaceContext(port, otherToken, otherMember.tenant(), otherMember.workspace());
            return MediaDevLiveFixtures.upload(port, tenant, other, otherToken, key, fileName, contentType, bytes);
        }

        String attest(String artifactId, byte[] bytes) throws Exception {
            var stored = storedArtifact(postgres, tenant, principal, artifactId);
            assertThat(stored.sha256()).as("the TEST_ONLY declaration names the exact generated media bytes")
                    .isEqualTo(sha256(bytes));
            JsonNode declaration = ownerPost("/dev/v1/rights/attestations", Map.of("artifactId", artifactId,
                    "artifactVersionId", stored.versionId(), "statementKind", "MEDIA_RIGHTS",
                    "scopes", List.of("PROCESSING"), "basis", TEST_ONLY_BASIS), 201);
            assertThat(declaration.path("artifactVersionId").asString()).isEqualTo(stored.versionId());
            assertThat(declaration.path("contentSha256").asString()).isEqualTo(stored.sha256());
            assertThat(declaration.path("basis").asString()).isEqualTo(TEST_ONLY_BASIS);
            assertThat(declaration.path("attestingPrincipalId").asString()).isEqualTo(principal);
            return declaration.path("attestationId").asString();
        }

        byte[] artifactBytes(String artifactId) throws Exception {
            return s3Bytes(localstack, bucket, storedArtifact(postgres, tenant, principal, artifactId));
        }

        void restart() throws Exception {
            storage.restart();
            auth.selectWorkspaceContext(port, token);
            auth.selectWorkspaceContext(port, otherToken, otherMember.tenant(), otherMember.workspace());
            auth.selectWorkspaceContext(port, foreignToken, foreignMember.tenant(), foreignMember.workspace());
            auth.selectWorkspaceContext(port, token);
        }

        void markPassed() { storage.passed = true; }

        @Override public void close() throws Exception {
            Exception failure = null;
            if (storage.launcher != null && storage.launcher.isAlive()) {
                try { stopLauncher(storage.launcher); }
                catch (Exception closeFailure) { failure = closeFailure; }
            }
            try { auth.close(); }
            catch (Exception closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
            }
            try { storage.close(); }
            catch (Exception closeFailure) {
                if (failure == null) failure = closeFailure;
                else failure.addSuppressed(closeFailure);
            }
            if (failure != null) throw failure;
        }
    }

    private static Map<String, Object> canonicalRef(String objectType, Map<String, Object> identity) {
        return Map.of("objectType", objectType, "identity", identity);
    }

    private static Map<String, Object> storyInterval(long start, long end) {
        return Map.of("start", storyTime(start), "end", storyTime(end));
    }

    private static Map<String, Object> storyTime(long ticks) {
        return Map.of("clockKind", "story", "clockId", "story-clock", "streamId", "story-stream",
                "originRef", "story-origin", "ticks", Long.toString(ticks),
                "secondsPerTick", Map.of("numerator", "1", "denominator", "100"));
    }

    private static void seedExactSceneGraph(Host host, String projectId, String revisionId,
            List<Map.Entry<String, String>> artifactVersions) throws Exception {
        byte[] graphBytes = "{\"source\":\"exact-version-test-fixture\"}".getBytes(StandardCharsets.UTF_8);
        String graphDigest = sha256(graphBytes);
        try (var connection = DriverManager.getConnection(host.postgres.getJdbcUrl(),
                host.postgres.getUsername(), host.postgres.getPassword())) {
            connection.setSchema(host.schema);
            try (var membership = connection.prepareStatement("""
                    INSERT INTO media_project_revision_asset_memberships
                      (tenant_id,project_id,revision_id,evidence_state) VALUES (?,?,?,'EXACT')
                    """);
                 var revisionRef = connection.prepareStatement("""
                    INSERT INTO media_project_revision_asset_version_refs
                      (tenant_id,project_id,revision_id,ref_order,media_asset_id,artifact_id,artifact_version_id)
                    VALUES (?,?,?,?,?,?,?)
                    """);
                 var graph = connection.prepareStatement("""
                    INSERT INTO media_scene_graph_versions
                      (tenant_id,project_id,scene_graph_id,semantic_version,content_bytes,content_sha256)
                    VALUES (?,?,?,'graph-v1',?,?)
                    """);
                 var graphRef = connection.prepareStatement("""
                    INSERT INTO media_scene_graph_asset_version_refs
                      (tenant_id,project_id,scene_graph_id,semantic_version,ref_order,media_asset_id,artifact_id,artifact_version_id)
                    VALUES (?,?,?,'graph-v1',?,?,?,?)
                    """)) {
                membership.setString(1, host.tenant); membership.setString(2, projectId); membership.setString(3, revisionId);
                membership.executeUpdate();
                graph.setString(1, host.tenant); graph.setString(2, projectId); graph.setString(3, "persisted-graph");
                graph.setBytes(4, graphBytes); graph.setString(5, graphDigest); graph.executeUpdate();
                for (int index = 0; index < artifactVersions.size(); index++) {
                    Map.Entry<String, String> artifactVersion = artifactVersions.get(index);
                    String mediaAssetId = "media-asset-" + artifactVersion.getKey();
                    revisionRef.setString(1, host.tenant); revisionRef.setString(2, projectId);
                    revisionRef.setString(3, revisionId); revisionRef.setInt(4, index);
                    revisionRef.setString(5, mediaAssetId); revisionRef.setString(6, artifactVersion.getKey());
                    revisionRef.setString(7, artifactVersion.getValue()); revisionRef.executeUpdate();
                    graphRef.setString(1, host.tenant); graphRef.setString(2, projectId);
                    graphRef.setString(3, "persisted-graph"); graphRef.setInt(4, index);
                    graphRef.setString(5, mediaAssetId); graphRef.setString(6, artifactVersion.getKey());
                    graphRef.setString(7, artifactVersion.getValue()); graphRef.executeUpdate();
                }
            }
        }
    }

    private static Map<String, String> licensedStoryboardEnvironment() {
        Path catalog = mediaRepositoryRoot().resolve("config/development/verified-source-license-catalog.json");
        Path evidenceRoot = mediaRepositoryRoot();
        return MediaDevStoryboardJourneyIT.withEnv(Map.of(
                "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE", catalog.toAbsolutePath().toString(),
                "MEDIA_DEV_LICENSE_EVIDENCE_ROOT", evidenceRoot.toAbsolutePath().normalize().toString()));
    }

    private static Map<String, String> studioDeliveryEnvironment(LocalAckReceiver receiver) {
        Map<String, String> environment = new LinkedHashMap<>(licensedStoryboardEnvironment());
        environment.put("MEDIA_DELIVERY_DEV_ENABLED", "true");
        environment.put("MEDIA_DELIVERY_DEV_RECEIVER_URL", receiver.url());
        environment.put("MEDIA_DELIVERY_DEV_RECEIVER_IDENTITY", "j09-test-receiver");
        environment.put("MEDIA_DELIVERY_DEV_RECEIVER_CREDENTIAL_REFERENCE", "secret:env:MEDIA_J09_RECEIVER_CREDENTIAL");
        environment.put("MEDIA_J09_RECEIVER_CREDENTIAL", receiver.credential());
        environment.put("MEDIA_DELIVERY_DEV_RECEIVER_ACK_KEY_REFERENCE", "secret:env:MEDIA_J09_RECEIVER_ACK_KEY");
        environment.put("MEDIA_J09_RECEIVER_ACK_KEY", receiver.ackKey());
        environment.put("MEDIA_DELIVERY_DEV_RECEIVER_TIMEOUT_MS", "15000");
        return environment;
    }

    private static Path mediaRepositoryRoot() {
        Path candidate = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (candidate != null && !Files.isRegularFile(
                candidate.resolve("config/development/verified-source-license-catalog.json"))) {
            candidate = candidate.getParent();
        }
        if (candidate == null) throw new AssertionError("Could not locate Media catalog and fixture root");
        return candidate;
    }

    private static void assertLicensedSourceRecord(StoryboardOidcHost host, String artifactId, String versionId,
            String sha256, String licenseAttestationId, String provenanceRef) throws Exception {
        try (var connection = DriverManager.getConnection(
                     host.postgres.getJdbcUrl(), host.postgres.getUsername(), host.postgres.getPassword())) {
            // License-backed source-use records live in the Flyway-managed runtime schema; host.schema
            // isolates the project/timeline rows for this journey and does not own the canonical rights table.
            connection.setSchema("public");
            try (var query = connection.prepareStatement("""
                    SELECT source_kind,source_owner_id,principal_id,source_version,source_sha256,
                           license_attestation_id,allowed_operation_purpose_pairs_csv,provenance_ref,
                           source_workspace_id,revocation_epoch,revoked_at
                      FROM media_source_records
                     WHERE tenant_id=? AND artifact_id=? AND source_version=?
                    """)) {
                query.setString(1, host.tenant);
                query.setString(2, artifactId);
                query.setString(3, versionId);
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).as("durable licensed source-use registration exists").isTrue();
                    assertThat(row.getString("source_kind")).isEqualTo("LICENSED_NONHUMAN");
                    assertThat(row.getString("source_owner_id")).isEqualTo("Blender Foundation");
                    assertThat(row.getString("principal_id")).isEqualTo(host.principal);
                    assertThat(row.getString("source_version")).isEqualTo(versionId);
                    assertThat(row.getString("source_sha256")).isEqualTo(sha256);
                    assertThat(row.getString("license_attestation_id")).isEqualTo(licenseAttestationId);
                    assertThat(row.getString("allowed_operation_purpose_pairs_csv"))
                            .isEqualTo("PAIR_V1:media.operation-slice.attach-source-asset=media.project.source-asset.attach,"
                                    + "media.operation.action.submit-render=media.project.render");
                    assertThat(row.getString("provenance_ref")).isEqualTo(provenanceRef);
                    assertThat(row.getString("source_workspace_id")).isEqualTo(host.auth.workspace());
                    assertThat(row.getLong("revocation_epoch")).isZero();
                    assertThat(row.getObject("revoked_at")).isNull();
                    assertThat(row.next()).as("exact version has one durable source-use binding").isFalse();
                }
            }
        }
    }

    private static void assertProjectSourceDecision(StoryboardOidcHost host, String artifactId, String versionId,
            String operation, String purpose, String useMode, String providerId, String providerVersion,
            String workspaceId, String sourceWorkspaceId, String projectId, String expectedHeadRevisionId,
            String projectRevisionId, String timelineId, String timelineSemanticVersionId) throws Exception {
        try (var connection = DriverManager.getConnection(
                     host.postgres.getJdbcUrl(), host.postgres.getUsername(), host.postgres.getPassword())) {
            // Source authorization decisions share the canonical rights schema with source-use registrations.
            connection.setSchema("public");
            try (var query = connection.prepareStatement("""
                    SELECT use_mode,workspace_id,source_workspace_id,project_id,expected_head_revision_id,
                           project_revision_id,timeline_id,timeline_semantic_version_id,provider_id,provider_version,
                           policy_decision_id,project_policy_decision_id
                      FROM media_source_rights_decisions
                     WHERE tenant_id=? AND artifact_id=? AND source_version=? AND operation=? AND purpose=?
                       AND use_mode=? AND workspace_id=? AND source_workspace_id=? AND project_id=?
                       AND expected_head_revision_id=? AND project_revision_id=? AND timeline_id=?
                       AND timeline_semantic_version_id=? AND provider_id=? AND provider_version=?
                     ORDER BY decided_at DESC
                     LIMIT 1
                    """)) {
                query.setString(1, host.tenant);
                query.setString(2, artifactId);
                query.setString(3, versionId);
                query.setString(4, operation);
                query.setString(5, purpose);
                query.setString(6, useMode);
                query.setString(7, workspaceId);
                query.setString(8, sourceWorkspaceId);
                query.setString(9, projectId);
                query.setString(10, expectedHeadRevisionId);
                query.setString(11, projectRevisionId);
                query.setString(12, timelineId);
                query.setString(13, timelineSemanticVersionId);
                query.setString(14, providerId);
                query.setString(15, providerVersion);
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).as("durable %s source decision exists after restart", useMode).isTrue();
                    assertThat(row.getString("use_mode")).isEqualTo(useMode);
                    assertThat(row.getString("workspace_id")).isEqualTo(workspaceId);
                    assertThat(row.getString("source_workspace_id")).isEqualTo(sourceWorkspaceId);
                    assertThat(row.getString("project_id")).isEqualTo(projectId);
                    assertThat(row.getString("expected_head_revision_id")).isEqualTo(expectedHeadRevisionId);
                    assertThat(row.getString("project_revision_id")).isEqualTo(projectRevisionId);
                    assertThat(row.getString("timeline_id")).isEqualTo(timelineId);
                    assertThat(row.getString("timeline_semantic_version_id")).isEqualTo(timelineSemanticVersionId);
                    assertThat(row.getString("provider_id")).isEqualTo(providerId);
                    assertThat(row.getString("provider_version")).isEqualTo(providerVersion);
                    String sourcePolicyId = row.getString("policy_decision_id");
                    String projectPolicyId = row.getString("project_policy_decision_id");
                    assertThat(sourcePolicyId).isNotBlank();
                    assertThat(projectPolicyId).isNotBlank().isNotEqualTo(sourcePolicyId);
                    assertThat(row.next()).isFalse();
                }
            }
        }
    }

    private static void assertLicenseReadback(StoryboardOidcHost host, String artifactId, String versionId,
            String licenseAttestationId, String sha256) throws Exception {
        JsonNode readback = host.ownerGet("/dev/v1/rights/artifacts/" + artifactId + "/versions/"
                + versionId + "/attestations", 200);
        assertThat(readback.path("attestations")).hasSize(1);
        JsonNode attestation = readback.path("attestations").get(0);
        assertThat(attestation.path("attestationId").asString()).isEqualTo(licenseAttestationId);
        assertThat(attestation.path("origin").asString()).isEqualTo("VERIFIED_LICENSE");
        assertThat(attestation.path("contentSha256").asString()).isEqualTo(sha256);
        assertThat(attestation.path("licenseProvenance").path("sourceOwner").asString())
                .isEqualTo("Blender Foundation");
        assertThat(attestation.path("licenseProvenance").path("publisher").asString()).isEqualTo("Xiph.org");
        assertThat(attestation.path("licenseProvenance").path("requiredAttribution").asString())
                .contains("Blender Foundation", "02402", "CC BY 3.0");
    }

    private static List<Map<String, Object>> storyboardSourceUseRules(
            StoryboardOidcHost host, String artifactId, String sourceVersion, String sourceSha256,
            String provenanceRef, String projectId, String timelineId, String expectedHeadRevisionId,
            String projectRevisionId, String timelineSemanticVersionId, boolean attach) {
        String operation = attach
                ? com.ghatana.media.runtime.MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION
                : com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION;
        String purpose = attach
                ? com.ghatana.media.runtime.MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE
                : com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE;
        String effectMode = attach ? "LOCAL_METADATA_REFERENCE" : "WORKSPACE_BOUND_PROCESSING";
        String sourceAction = "READ";
        String projectAction = attach ? "WRITE_REVERSIBLE" : "WRITE_IRREVERSIBLE";
        Map<String, Object> sourceConditions = storyboardSourceUseConditions(host, artifactId, sourceVersion,
                sourceSha256, provenanceRef, projectId, timelineId, expectedHeadRevisionId, projectRevisionId,
                timelineSemanticVersionId, operation, purpose, effectMode, "MEDIA_SOURCE_ARTIFACT", artifactId);
        Map<String, Object> projectConditions = storyboardSourceUseConditions(host, artifactId, sourceVersion,
                sourceSha256, provenanceRef, projectId, timelineId, expectedHeadRevisionId, projectRevisionId,
                timelineSemanticVersionId, operation, purpose, effectMode, "MEDIA_PROJECT", projectId);
        return List.of(storyboardSourceUseRule("storyboard-source-" + host.run, host.tenant,
                        sourceAction, sourceConditions),
                storyboardSourceUseRule("storyboard-project-" + host.run, host.tenant,
                        projectAction, projectConditions));
    }

    private static Map<String, Object> storyboardSourceUseConditions(
            StoryboardOidcHost host, String artifactId, String sourceVersion, String sourceSha256,
            String provenanceRef, String projectId, String timelineId, String expectedHeadRevisionId,
            String projectRevisionId, String timelineSemanticVersionId, String operation, String purpose,
            String effectMode, String targetType, String targetId) {
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("actorPrincipalId", host.principal);
        conditions.put("workspaceId", host.auth.workspace());
        conditions.put("operation", operation);
        conditions.put("policyTargetType", targetType);
        conditions.put("policyTargetId", targetId);
        conditions.put("effectMode", effectMode);
        conditions.put("sourceWorkspaceId", host.auth.workspace());
        conditions.put("projectWorkspaceId", host.auth.workspace());
        conditions.put("projectId", projectId);
        conditions.put("expectedHeadRevisionId", expectedHeadRevisionId);
        conditions.put("projectRevisionId", projectRevisionId);
        conditions.put("timelineId", timelineId);
        conditions.put("timelineSemanticVersionId", timelineSemanticVersionId);
        conditions.put("sourceVersion", sourceVersion);
        conditions.put("sourceSha256", sourceSha256);
        conditions.put("processingBoundary", "LOCAL");
        conditions.put("purpose", purpose);
        conditions.put("processingRegion", "local");
        conditions.put("providerRetention", "NONE");
        conditions.put("provenanceRef", provenanceRef);
        conditions.put("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT");
        conditions.put("revocationEpoch", "0");
        if (!"LOCAL_METADATA_REFERENCE".equals(effectMode)) {
            conditions.put("providerId",
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER);
            conditions.put("providerVersion",
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER_VERSION);
        }
        return Map.copyOf(conditions);
    }

    private static Map<String, Object> storyboardSourceUseRule(
            String id, String tenant, String actionClass, Map<String, Object> conditions) {
        return Map.of("id", id, "name", "TEST exact verified-license storyboard source use",
                "priority", 1, "applicableActionClasses", List.of(actionClass),
                "applicableCriticalities", List.of("HIGH"), "tenantScopes", List.of(tenant),
                "decision", "ALLOW", "conditions", conditions, "enabled", true);
    }

    private static Map<String, Object> policyRuleWithSuffix(Map<String, Object> rule, String suffix) {
        Map<String, Object> scoped = new LinkedHashMap<>(rule);
        scoped.put("id", rule.get("id") + "-" + suffix);
        return Map.copyOf(scoped);
    }

    private static void writeStoryboardSourceUseSnapshot(
            Map<String, String> environment, Path path, String run, String phase,
            List<Map<String, Object>> rules) throws Exception {
        byte[] bytes = JSON.writeValueAsBytes(Map.of("schemaVersion", "media.policy-snapshot.v1",
                "source", "test-fixture:exact-verified-license-storyboard-source-use",
                "version", "storyboard-" + run + "-" + phase,
                "rules", List.copyOf(rules)));
        Files.write(path, bytes);
        environment.put("MEDIA_POLICY_SNAPSHOT_PATH", path.toAbsolutePath().toString());
        environment.put("MEDIA_POLICY_SNAPSHOT_SHA256", sha256(bytes));
    }

    private static int projectRenderRows(StoryboardOidcHost host, String requestId) throws Exception {
        try (var connection = DriverManager.getConnection(host.postgres.getJdbcUrl(),
                host.postgres.getUsername(), host.postgres.getPassword())) {
            connection.setSchema("public");
            try (var query = connection.prepareStatement("""
                    SELECT count(*) FROM media_artifacts
                    WHERE metadata_json::jsonb ->> 'renderSchema' = 'media.dev.project-render.v1'
                      AND metadata_json::jsonb ->> 'requestId' = ?
                    """)) {
                query.setString(1, requestId);
                try (var row = query.executeQuery()) {
                    row.next();
                    return row.getInt(1);
                }
            }
        }
    }

    private static int storyboardRenderRows(StoryboardOidcHost host, String storyboardId, int version)
            throws Exception {
        try (var connection = DriverManager.getConnection(host.postgres.getJdbcUrl(), host.postgres.getUsername(),
                host.postgres.getPassword());
             var statement = connection.prepareStatement("SELECT count(*) FROM media_artifacts WHERE tenant_id=? AND principal_id=? "
                     + "AND metadata_json LIKE ? "
                     + "AND metadata_json::jsonb -> 'annotations' ->> 'storyboardId' = ? "
                     + "AND metadata_json::jsonb -> 'annotations' ->> 'storyboardVersion' = ?")) {
            statement.setString(1, host.tenant);
            statement.setString(2, host.principal);
            statement.setString(3, "%media.dev.composite-render.v1%");
            statement.setString(4, storyboardId);
            statement.setString(5, Integer.toString(version));
            try (var row = statement.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }

    /** A different, still valid file: the store refuses a second artifact with identical bytes, so tests vary the tail. */
    private static byte[] mutated(byte[] bytes) {
        return mutated(bytes, 1);
    }

    private static byte[] mutated(byte[] bytes, int salt) {
        byte[] copy = java.util.Arrays.copyOf(bytes, bytes.length + salt);
        for (int i = 0; i < salt; i++) copy[bytes.length + i] = (byte) (0x40 + i);
        return copy;
    }
}
