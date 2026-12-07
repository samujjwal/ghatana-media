package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.InMemoryManagedStore;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.TENANT;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.base;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.object;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.read;
import static com.ghatana.media.launcher.MediaDevProjectRenderHttpTest.send;
import static com.ghatana.media.launcher.MediaDevRigSpecTest.arm;
import static com.ghatana.media.launcher.MediaDevRigSpecTest.key;
import static com.ghatana.media.launcher.MediaDevRigSpecTest.list;
import static com.ghatana.media.launcher.MediaDevRigSpecTest.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * J-13 DEV_ONLY deterministic 3D rig render over the real HTTP host, filter and artifact store with REAL FFmpeg/ffprobe.
 * The durable PostgreSQL/S3 path, the independent FK/GLB/pixel verification, restart and kill faults and the browser are
 * covered by {@code MediaDevRigRenderIT} and the Explorer live test.
 */
class MediaDevRigHttpTest {
    private static final String OWNER = "test-principal-owner";
    private static final String OTHER = "test-principal-other";
    private static final Set<String> PERMISSIONS = Set.of("media:project:dev:create", "media:project:dev:read",
            "media:project:dev:write", "media:artifact:read", "media:artifact:create");
    private static final Set<String> CANCEL_PERMISSIONS = Set.of("media:project:dev:create", "media:project:dev:read",
            "media:project:dev:write", "media:artifact:read", "media:artifact:create", "media:job:cancel");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String RENDERS = "/dev/v1/rigs/renders";

    private static Path ffmpeg;
    private static Path ffprobe;
    private static Path root;

    private record RightsBinding(String versionId, String sha256) { }

    private final Map<String, RightsBinding> admitted = new ConcurrentHashMap<>();
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final AtomicInteger rightsChecks = new AtomicInteger();
    private final AtomicInteger revokeOnRightsCheck = new AtomicInteger(Integer.MAX_VALUE);
    private final RightsConsentResolver resolver = new RightsConsentResolver() {
        @Override public String resolverId() { return "test-resolver"; }
        @Override public boolean ready() { return true; }
        @Override public Resolution resolve(ResolutionRequest request) {
            int check = rightsChecks.incrementAndGet();
            RightsBinding binding = admitted.get(request.artifactId());
            if (binding == null || !binding.versionId().equals(request.artifactVersion())
                    || !binding.sha256().equals(request.contentSha256())) {
                return new Resolution(Verdict.DENIED, Set.of(Reason.NO_ATTESTATION), List.of(), resolverId());
            }
            if (revoked.get() || check == revokeOnRightsCheck.get()) {
                return new Resolution(Verdict.REVOKED, Set.of(Reason.REVOKED), List.of(), resolverId());
            }
            return new Resolution(Verdict.ADMITTED, Set.of(), List.of("att-" + request.artifactId()), resolverId());
        }
    };

    private void admit(MediaArtifact artifact) {
        admitted.put(artifact.artifactId(), new RightsBinding(artifact.versionId(), artifact.sha256()));
    }

    @BeforeAll
    static void tools() throws Exception {
        String ff = System.getenv("MEDIA_DEV_RENDER_FFMPEG");
        String fp = System.getenv("MEDIA_DEV_RENDER_FFPROBE");
        assertThat(ff).as("MEDIA_DEV_RENDER_FFMPEG").isNotBlank();
        assertThat(fp).as("MEDIA_DEV_RENDER_FFPROBE").isNotBlank();
        ffmpeg = Path.of(ff);
        ffprobe = Path.of(fp);
        root = Files.createTempDirectory("media-dev-rig-http-");
    }

    @AfterAll
    static void cleanup() {
        if (root != null) deleteTree(root);
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidJointLimitAndCoordinateAndBudgetRefusalsAreTypedWithPathsAndRegisterNothing() throws Exception {
        MediaRuntime runtime = runtime();
        HttpServer server = server(runtime);
        try {
            String base = base(server);
            int before = artifactCount(runtime);
            Map<String, String[]> cases = new LinkedHashMap<>();
            cases.put("badKey", new String[] {"RIG_SPEC_INVALID", "$.shaders", spec(s -> s.put("shaders", 1))});
            cases.put("badRotation", new String[] {"RIG_SPEC_INVALID", "$.bones[0].keyframes[1].rotation.degrees",
                    spec(s -> bone(s, 0).put("keyframes", list(key(0, 0), map("frame", 5, "rotation",
                            map("axis", list(0, 0, 1), "degrees", "ninety")))))});
            cases.put("limit", new String[] {"JOINT_LIMIT_EXCEEDED", "$.bones[0].keyframes[1].rotation",
                    spec(s -> bone(s, 0).put("keyframes", list(key(0, 0), key(23, 121))))});
            cases.put("leftHanded", new String[] {"COORDINATE_PROFILE_UNSUPPORTED", "$.coordinateFrame.handedness",
                    spec(s -> ((Map<String, Object>) s.get("coordinateFrame")).put("handedness", "LEFT_HANDED"))});
            cases.put("zUp", new String[] {"COORDINATE_PROFILE_UNSUPPORTED", "$.coordinateFrame.upAxis",
                    spec(s -> ((Map<String, Object>) s.get("coordinateFrame")).put("upAxis", "Z"))});
            cases.put("frames", new String[] {"RIG_BUDGET_EXCEEDED", "$.frameCount", spec(s -> s.put("frameCount", 241))});
            cases.put("size", new String[] {"RIG_BUDGET_EXCEEDED", "$", spec(s -> {
                s.put("width", 960); s.put("height", 540); s.put("frameCount", 100); })});
            int n = 0;
            for (Map.Entry<String, String[]> entry : cases.entrySet()) {
                String[] expected = entry.getValue();
                HttpResponse<String> response = send(base, "POST", RENDERS, body("bad-" + n++, expected[2], 14), OWNER, PERMISSIONS);
                assertThat(response.statusCode()).as(entry.getKey() + " " + response.body()).isEqualTo(422);
                Map<String, Object> error = object(read(response.body()).get("error"));
                assertThat(error).as(entry.getKey()).containsEntry("code", expected[0]);
                assertThat(object(error.get("details"))).as(entry.getKey()).containsEntry("path", expected[1]);
            }
            assertThat(artifactCount(runtime)).as("no refusal registered anything").isEqualTo(before);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rendersVerifiedMp4GlbAndManifestReplaysIdempotentlyAndIsOwnerScoped() throws Exception {
        MediaRuntime runtime = runtime();
        HttpServer server = server(runtime);
        try {
            String base = base(server);
            HttpResponse<String> first = send(base, "POST", RENDERS, body("rig-1", spec(s -> { }), 14), OWNER, PERMISSIONS);
            assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
            Map<String, Object> view = read(first.body());
            Map<String, Object> manifest = object(view.get("manifest"));
            String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, OWNER);
            for (String key : List.of("video", "glb", "manifestArtifact")) {
                Map<String, Object> artifactView = object(view.get(key));
                MediaArtifact artifact = runtime.artifact(TENANT, OWNER,
                        (String) artifactView.get("artifactId")).orElseThrow();
                assertThat(runtime.artifactWorkspaceId(TENANT, OWNER, artifact.artifactId(), artifact.versionId()))
                        .as(key + " is attributed to the resolved owner workspace").contains(workspaceId);
            }
            Map<String, Object> mismatchedDocument = new LinkedHashMap<>(manifest);
            Map<String, Object> mismatchedRef = new LinkedHashMap<>(object(manifest.get("glb")));
            mismatchedRef.put("sha256", "0".repeat(64));
            mismatchedDocument.put("glb", mismatchedRef);
            MediaArtifact mismatchedManifest = upload(runtime, "mismatched-rig.json", "application/json",
                    JSON.writeValueAsBytes(mismatchedDocument), Map.of(
                            "rigSchema", MediaDevRigRuntime.SCHEMA,
                            "kind", MediaDevRigRuntime.KIND_MANIFEST,
                            "siblings", Map.of("video", manifest.get("video"), "glb", manifest.get("glb"))));
            HttpResponse<String> rejected = send(base, "GET", RENDERS + "/" + mismatchedManifest.artifactId(),
                    null, OWNER, PERMISSIONS);
            assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(422);
            assertThat(rejected.body()).contains("RIG_MANIFEST_INVALID");

            var exactManifest = runtime.artifact(TENANT, OWNER, (String) view.get("renderId")).orElseThrow();
            var mismatchedExport = new LinkedHashMap<>(manifest);
            var glbExport = new LinkedHashMap<>(object(manifest.get("glbExport")));
            glbExport.put("sourceProjectRevisionRef", "another-project-revision");
            mismatchedExport.put("glbExport", glbExport);
            MediaArtifact reboundGlbLineage = upload(runtime, "rebound-rig-glb-source.json", "application/json",
                    JSON.writeValueAsBytes(mismatchedExport), exactManifest.metadata());
            var rejectedGlbLineage = send(base, "GET", RENDERS + "/" + reboundGlbLineage.artifactId(),
                    null, OWNER, PERMISSIONS);
            assertThat(rejectedGlbLineage.statusCode()).as(rejectedGlbLineage.body()).isEqualTo(422);
            assertThat(rejectedGlbLineage.body()).contains("RIG_MANIFEST_INVALID");
            List<?> frames = (List<?>) manifest.get("frames");
            assertThat(frames).hasSize(24);
            assertThat(object(manifest.get("verification"))).containsEntry("ptsExact", true).containsEntry("frameCount", 24)
                    .containsEntry("codec", "h264");
            assertThat(((Number) object(manifest.get("quality")).get("minPsnrDb")).doubleValue()).isGreaterThan(28.0);
            Map<String, Object> frame23 = object(frames.get(23));
            assertThat(((Number) object(frame23.get("jointAnglesDegrees")).get("shoulder")).doubleValue())
                    .isEqualTo(90.0, org.assertj.core.data.Offset.offset(1e-6));
            assertThat(((Number) object(frame23.get("jointAnglesDegrees")).get("elbow")).doubleValue())
                    .isEqualTo(100.0, org.assertj.core.data.Offset.offset(1e-6));
            assertThat(object(view.get("video"))).containsEntry("contentType", "video/mp4");
            assertThat(object(view.get("glb"))).containsEntry("contentType", "model/gltf-binary");

            byte[] glb = content(runtime, (String) object(view.get("glb")).get("artifactId"));
            ByteBuffer header = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN);
            assertThat(header.getInt(0)).isEqualTo(0x46546c67);
            assertThat(header.getInt(8)).isEqualTo(glb.length);
            byte[] mp4 = content(runtime, (String) object(view.get("video")).get("artifactId"));
            Path file = root.resolve("rig1.mp4");
            Files.write(file, mp4);
            String probe = run(ffprobe.toString(), "-v", "error", "-select_streams", "v:0", "-count_frames", "-show_entries",
                    "stream=nb_read_frames,avg_frame_rate,width,height,codec_name", "-of", "default=nw=1", file.toString());
            assertThat(probe).contains("nb_read_frames=24").contains("avg_frame_rate=24/1").contains("width=320")
                    .contains("height=240").contains("codec_name=h264");

            // Same spec under a new requestId: identical pre-encode frame digests and per-frame kinematics.
            HttpResponse<String> second = send(base, "POST", RENDERS, body("rig-2", spec(s -> { }), 14), OWNER, PERMISSIONS);
            assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
            Map<String, Object> secondManifest = object(read(second.body()).get("manifest"));
            assertThat(secondManifest.get("frameSetSha256")).isEqualTo(manifest.get("frameSetSha256"));
            for (int i = 0; i < 24; i++) {
                assertThat(object(((List<?>) secondManifest.get("frames")).get(i)).get("pixelSha256"))
                        .isEqualTo(object(frames.get(i)).get("pixelSha256"));
                assertThat(object(((List<?>) secondManifest.get("frames")).get(i)).get("endEffector"))
                        .isEqualTo(object(frames.get(i)).get("endEffector"));
            }
            assertThat(object(read(second.body()).get("glb")).get("sha256")).as("GLB binds the request id")
                    .isNotEqualTo(object(view.get("glb")).get("sha256"));

            int count = artifactCount(runtime);
            HttpResponse<String> replay = send(base, "POST", RENDERS, body("rig-1", spec(s -> { }), 14), OWNER, PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("replayed", true).containsEntry("renderId", view.get("renderId"));
            assertThat(artifactCount(runtime)).isEqualTo(count);
            HttpResponse<String> reused = send(base, "POST", RENDERS, body("rig-1", spec(s -> s.put("background", "#000000")), 14),
                    OWNER, PERMISSIONS);
            assertThat(reused.statusCode()).as(reused.body()).isEqualTo(409);
            assertThat(reused.body()).contains("RIG_REQUEST_ID_REUSED");
            assertThat(send(base, "POST", RENDERS, body("rig-1", spec(s -> { }), 20), OWNER, PERMISSIONS).statusCode()).isEqualTo(409);
            assertThat(artifactCount(runtime)).isEqualTo(count);

            HttpResponse<String> reopened = send(base, "GET", RENDERS + "/" + view.get("renderId"), null, OWNER, PERMISSIONS);
            assertThat(reopened.statusCode()).isEqualTo(200);
            assertThat(object(read(reopened.body()).get("manifest")).get("frameSetSha256")).isEqualTo(manifest.get("frameSetSha256"));
            assertThat(send(base, "GET", RENDERS + "/" + view.get("renderId"), null, OTHER, PERMISSIONS).statusCode()).isEqualTo(404);
            assertThat(send(base, "GET", "/dev/v1/rigs/status", null, OWNER, PERMISSIONS).statusCode()).isEqualTo(200);
            assertThat(send(base, "POST", RENDERS, body("rig-3", spec(s -> { }), 14), OWNER, Set.of("media:project:dev:write"))
                    .statusCode()).as("artifact permissions are required").isEqualTo(403);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancellationIsWorkspaceAndPrincipalScopedStopsEncodingAndCanRetryBeforeRegistration() throws Exception {
        MediaRuntime runtime = runtime();
        Path started = root.resolve("rig-cancel-started");
        Path slowFfmpeg = slowFirstInvocationFfmpeg("rig-cancel-ffmpeg.sh", started);
        MediaDevRigRuntime rig = new MediaDevRigRuntime(runtime, slowFfmpeg, ffprobe, resolver,
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime), MediaDevRequestLedger.inMemory());
        HttpServer server = server(runtime, rig);
        try {
            String base = base(server);
            String requestBody = body("rig-cancel-1", spec(s -> { }), 14);
            int before = artifactCount(runtime);
            CompletableFuture<HttpResponse<String>> pending = CompletableFuture.supplyAsync(() -> {
                try { return send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            awaitFile(started);

            assertThat(send(base, "POST", RENDERS + "/rig-cancel-1/cancel", "{}", OTHER, CANCEL_PERMISSIONS)
                    .statusCode()).as("another principal cannot cancel the render").isEqualTo(404);
            HttpResponse<String> cancel = send(base, "POST", RENDERS + "/rig-cancel-1/cancel", "{}", OWNER,
                    CANCEL_PERMISSIONS);
            assertThat(cancel.statusCode()).as(cancel.body()).isEqualTo(200);
            HttpResponse<String> cancelled = pending.get(20, TimeUnit.SECONDS);
            assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(409);
            assertThat(cancelled.body()).contains("RIG_RENDER_CANCELLED", "CANCELLED");
            assertThat(artifactCount(runtime)).as("cancelled output registered nothing").isEqualTo(before);
            assertThat(send(base, "POST", RENDERS + "/rig-cancel-1/cancel", "{}", OWNER, CANCEL_PERMISSIONS)
                    .statusCode()).isEqualTo(404);

            HttpResponse<String> retry = send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(201);
            // The local store persists one content file and one manifest file per immutable artifact.
            assertThat(artifactCount(runtime)).isEqualTo(before + 6);
            assertThat(send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS).statusCode()).isEqualTo(200);
            assertThat(artifactCount(runtime)).isEqualTo(before + 6);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void floorTextureNeedsAdmittedProcessingRightsOnEveryCallAndIsOwnerScoped() throws Exception {
        MediaRuntime runtime = runtime();
        HttpServer server = server(runtime);
        try {
            String base = base(server);
            MediaArtifact texture = upload(runtime, "floor.png", "image/png", png());
            Map<String, Object> textured = textured(texture);
            int before = artifactCount(runtime);
            HttpResponse<String> missing = send(base, "POST", RENDERS, body("tex-1", textured, 14), OWNER, PERMISSIONS);
            assertThat(missing.statusCode()).as(missing.body()).isEqualTo(403);
            Map<String, Object> error = object(read(missing.body()).get("error"));
            assertThat(error).containsEntry("code", "RIGHTS_NOT_ADMITTED");
            assertThat(object(error.get("details"))).containsEntry("verdict", "DENIED").containsEntry("path", "$.assets[0]");
            assertThat(artifactCount(runtime)).isEqualTo(before);

            admit(texture);
            HttpResponse<String> ok = send(base, "POST", RENDERS, body("tex-1", textured, 14), OWNER, PERMISSIONS);
            assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
            Map<String, Object> view = read(ok.body());
            assertArtifactVersionView(runtime, object(view.get("video")));
            assertArtifactVersionView(runtime, object(view.get("glb")));
            assertArtifactVersionView(runtime, object(view.get("manifestArtifact")));
            assertThat(object(view.get("videoLineage")).get("sources")).asList().hasSize(1);
            assertThat(object(object(view.get("glbLineage")).get("glb")).get("sourceVersions")).asList()
                    .contains(Map.of("tenantId", TENANT, "artifactId", texture.artifactId(), "versionId", texture.versionId()));

            HttpResponse<String> foreign = send(base, "POST", RENDERS, body("tex-2", textured, 14), OTHER, PERMISSIONS);
            assertThat(foreign.statusCode()).as(foreign.body()).isEqualTo(404);
            assertThat(foreign.body()).contains("SOURCE_VERSION_NOT_FOUND");

            revoked.set(true);
            HttpResponse<String> afterRevoke = send(base, "POST", RENDERS, body("tex-1", textured, 14), OWNER, PERMISSIONS);
            assertThat(afterRevoke.statusCode()).as(afterRevoke.body()).isEqualTo(403);
            assertThat(afterRevoke.body()).contains("RIGHTS_NOT_ADMITTED").contains("REVOKED");
            revoked.set(false);

            MediaArtifact notImage = upload(runtime, "notes.txt", "text/plain", "not an image".getBytes());
            admit(notImage);
            HttpResponse<String> text = send(base, "POST", RENDERS, body("tex-3", textured(notImage), 14), OWNER, PERMISSIONS);
            assertThat(text.statusCode()).as(text.body()).isEqualTo(422);
            assertThat(text.body()).contains("ASSET_NOT_SUPPORTED");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void textureRightsRevokedDuringRenderPreventAnyOutputRegistration() throws Exception {
        MediaRuntime runtime = runtime();
        HttpServer server = server(runtime);
        try {
            String base = base(server);
            MediaArtifact texture = upload(runtime, "revoked-during-rig.png", "image/png", png());
            admit(texture);
            rightsChecks.set(0);
            revokeOnRightsCheck.set(2);
            int before = artifactCount(runtime);

            HttpResponse<String> response = send(base, "POST", RENDERS,
                    body("revoke-during-rig", textured(texture), 14), OWNER, PERMISSIONS);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
            assertThat(object(read(response.body()).get("error"))).containsEntry("code", "RIGHTS_NOT_ADMITTED");
            assertThat(rightsChecks).as("admission before source read and recheck before publication").hasValue(2);
            assertThat(artifactCount(runtime)).as("revoked render was not registered").isEqualTo(before);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sourceWorkspaceMustMatchResolvedOutputWorkspaceBeforeRightsOrRendering() throws Exception {
        MediaRuntime runtime = runtime();
        HttpServer server = server(runtime);
        try {
            String base = base(server);
            MediaArtifact texture = upload(runtime, "cross-workspace.png", "image/png", png(), Map.of(), "workspace-other");
            admit(texture);
            int rightsBefore = rightsChecks.get();
            int artifactsBefore = artifactCount(runtime);

            HttpResponse<String> response = send(base, "POST", RENDERS,
                    body("cross-workspace-rig", textured(texture), 14), OWNER, PERMISSIONS);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
            assertThat(response.body()).contains("SOURCE_VERSION_NOT_FOUND");
            assertThat(rightsChecks.get()).as("workspace mismatch precedes texture-rights resolution")
                    .isEqualTo(rightsBefore);
            assertThat(artifactCount(runtime)).as("no rig output is registered for a cross-workspace texture")
                    .isEqualTo(artifactsBefore);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rigProducerRequiresArtifactDeriveScopeBeforeRightsOrOutputRegistration() throws Exception {
        MediaRuntime runtime = runtime();
        try {
            AtomicReference<String> requestedScope = new AtomicReference<>();
            String workspaceId = MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, OWNER);
            var context = new MediaDevProjectRenderRuntime.RegistrationContext(
                    new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                            TENANT, OWNER, java.time.Instant.now(),
                            com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED),
                    workspaceId, "rig-scope-denied", operationScope -> {
                        requestedScope.set(operationScope);
                        throw new MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException(
                                "producer scope denied");
                    });
            int artifactsBefore = artifactCount(runtime);

            assertThatThrownBy(() -> rig(runtime).render(context,
                    new MediaDevRigRuntime.RenderRequest("rig-scope-denied", arm(), 14)))
                    .isInstanceOf(MediaDevProjectRenderRuntime.WorkspaceRegistrationAuthorityException.class);

            assertThat(requestedScope.get()).isEqualTo(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
            assertThat(rightsChecks).as("producer denial precedes source-rights checks").hasValue(0);
            assertThat(artifactCount(runtime)).as("producer denial registers no output").isEqualTo(artifactsBefore);
        } finally {
            runtime.close();
        }
    }

    @Test
    void unavailableSourceWorkspaceReadIsTypedAndFailsClosed() throws Exception {
        AtomicBoolean workspaceReadUnavailable = new AtomicBoolean();
        MediaRuntime runtime = runtime(workspaceReadUnavailable, null, null);
        HttpServer server = server(runtime);
        try {
            String base = base(server);
            MediaArtifact texture = upload(runtime, "workspace-read-outage.png", "image/png", png());
            admit(texture);
            int artifactsBefore = artifactCount(runtime);
            int rightsBefore = rightsChecks.get();
            workspaceReadUnavailable.set(true);

            HttpResponse<String> response = send(base, "POST", RENDERS,
                    body("workspace-read-outage-rig", textured(texture), 14), OWNER, PERMISSIONS);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(response.body()).contains("SOURCE_WORKSPACE_AUTHORITY_UNAVAILABLE");
            assertThat(rightsChecks.get()).as("workspace lookup outage precedes texture-rights resolution")
                    .isEqualTo(rightsBefore);
            assertThat(artifactCount(runtime)).as("no rig output is registered without source workspace confirmation")
                    .isEqualTo(artifactsBefore);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void replayRequiresExactOutputWorkspaceBeforeReopeningManifestAndTypesAttributionOutage() throws Exception {
        AtomicBoolean workspaceReadUnavailable = new AtomicBoolean();
        AtomicBoolean workspaceMismatch = new AtomicBoolean();
        AtomicInteger contentReads = new AtomicInteger();
        MediaRuntime runtime = runtime(workspaceReadUnavailable, workspaceMismatch, contentReads);
        HttpServer server = server(runtime);
        try {
            String base = base(server);
            String request = body("rig-workspace-replay", spec(s -> { }), 14);
            HttpResponse<String> created = send(base, "POST", RENDERS, request, OWNER, PERMISSIONS);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            int artifactsBefore = artifactCount(runtime);
            int contentReadsBefore = contentReads.get();

            workspaceMismatch.set(true);
            HttpResponse<String> reopenMismatch = send(base, "GET", RENDERS + "/" + read(created.body()).get("renderId"),
                    null, OWNER, PERMISSIONS);
            assertThat(reopenMismatch.statusCode()).as(reopenMismatch.body()).isEqualTo(404);
            assertThat(reopenMismatch.body()).contains("RIG_RENDER_NOT_FOUND");
            assertThat(contentReads.get()).as("mismatched GET workspace is rejected before manifest bytes are read")
                    .isEqualTo(contentReadsBefore);

            HttpResponse<String> mismatch = send(base, "POST", RENDERS, request, OWNER, PERMISSIONS);
            assertThat(mismatch.statusCode()).as(mismatch.body()).isEqualTo(404);
            assertThat(mismatch.body()).contains("RIG_RENDER_NOT_FOUND");
            assertThat(contentReads.get()).as("mismatched output workspaces are rejected before manifest bytes are read")
                    .isEqualTo(contentReadsBefore);

            workspaceMismatch.set(false);
            workspaceReadUnavailable.set(true);
            HttpResponse<String> reopenUnavailable = send(base, "GET", RENDERS + "/" + read(created.body()).get("renderId"),
                    null, OWNER, PERMISSIONS);
            assertThat(reopenUnavailable.statusCode()).as(reopenUnavailable.body()).isEqualTo(503);
            assertThat(reopenUnavailable.body()).contains("RIG_WORKSPACE_AUTHORITY_UNAVAILABLE");
            assertThat(contentReads.get()).isEqualTo(contentReadsBefore);

            HttpResponse<String> unavailable = send(base, "POST", RENDERS, request, OWNER, PERMISSIONS);
            assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
            assertThat(unavailable.body()).contains("RIG_WORKSPACE_AUTHORITY_UNAVAILABLE");
            assertThat(contentReads.get()).isEqualTo(contentReadsBefore);
            assertThat(artifactCount(runtime)).isEqualTo(artifactsBefore);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void registrationAuthorityDenialAndUnavailableRetainTheirHttpStatuses() throws Exception {
        MediaRuntime runtime = runtime();
        AtomicReference<RuntimeException> registrationFailure = new AtomicReference<>(
                new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException());
        MediaDevProjectRenderRuntime.OutputRegistrar registrar = new MediaDevProjectRenderRuntime.OutputRegistrar() {
            @Override public MediaDevProjectRenderRuntime.Registered register(
                    MediaDevProjectRenderRuntime.RegistrationContext context, UploadRequest request,
                    String idempotencyKey, byte[] bytes) {
                throw registrationFailure.get();
            }
        };
        HttpServer server = server(runtime, rig(runtime, registrar));
        try {
            String base = base(server);
            HttpResponse<String> denied = send(base, "POST", RENDERS,
                    body("rig-register-denied", spec(s -> { }), 14), OWNER, PERMISSIONS);
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(403);
            assertThat(denied.body()).contains("WORKSPACE_ACCESS_DENIED");

            registrationFailure.set(new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException());
            HttpResponse<String> unavailable = send(base, "POST", RENDERS,
                    body("rig-register-unavailable", spec(s -> { }), 14), OWNER, PERMISSIONS);
            assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
            assertThat(unavailable.body()).contains("WORKSPACE_AUTHORITY_UNAVAILABLE");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void partialRegistrationFailureIsUnknownAndSameRequestRetryReusesCommittedVideo() throws Exception {
        MediaRuntime runtime = runtime();
        AtomicBoolean failGlbRegistrationOnce = new AtomicBoolean(true);
        AtomicReference<MediaArtifact> firstVideo = new AtomicReference<>();
        List<byte[]> videoInputs = new ArrayList<>();
        List<String> registrationTypes = new ArrayList<>();
        MediaDevProjectRenderRuntime.OutputRegistrar canonical =
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime);
        MediaDevProjectRenderRuntime.OutputRegistrar registrar = (context, request, idempotencyKey, bytes) -> {
            registrationTypes.add(request.contentType());
            if ("video/mp4".equals(request.contentType())) videoInputs.add(bytes.clone());
            if ("model/gltf-binary".equals(request.contentType())
                    && failGlbRegistrationOnce.compareAndSet(true, false)) {
                throw new IllegalStateException("injected failure before GLB registration");
            }
            MediaDevProjectRenderRuntime.Registered registered =
                    canonical.register(context, request, idempotencyKey, bytes);
            if ("video/mp4".equals(request.contentType())) firstVideo.compareAndSet(null, registered.artifact());
            return registered;
        };
        HttpServer server = server(runtime, rig(runtime, registrar));
        try {
            String base = base(server);
            String requestBody = body("rig-partial-registration-1", spec(s -> { }), 14);
            int before = artifactCount(runtime);

            HttpResponse<String> failed = send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS);
            assertThat(failed.statusCode()).as(failed.body()).isEqualTo(502);
            Map<String, Object> failureEnvelope = read(failed.body());
            assertThat(failureEnvelope.keySet()).containsExactlyInAnyOrder("error", "meta");
            Map<String, Object> error = object(failureEnvelope.get("error"));
            assertThat(error.keySet()).containsExactlyInAnyOrder(
                    "code", "message", "retryable", "evidenceRefs", "actionRefs");
            assertThat(error).containsEntry("code", "RIG_OUTPUT_REGISTRATION_FAILED");
            assertThat(error.get("message").toString())
                    .contains("registration is unconfirmed", "outputs may already exist");
            assertThat(object(failureEnvelope.get("meta"))).containsKeys(
                    "requestId", "correlationId", "timestamp", "apiVersion");
            assertThat(registrationTypes).containsExactly("video/mp4", "model/gltf-binary");
            assertThat(firstVideo.get()).isNotNull();
            assertThat(runtime.artifact(TENANT, OWNER, firstVideo.get().artifactId()))
                    .contains(firstVideo.get());
            assertThat(content(runtime, firstVideo.get().artifactId())).containsExactly(videoInputs.getFirst());
            assertThat(artifactCount(runtime))
                    .as("only the committed video exists after the injected second-registration failure")
                    .isEqualTo(before + 2);

            HttpResponse<String> retry = send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(201);
            Map<String, Object> result = read(retry.body());
            Map<String, Object> video = object(result.get("video"));
            assertThat(video).containsEntry("artifactId", firstVideo.get().artifactId())
                    .containsEntry("artifactVersionId", firstVideo.get().versionId())
                    .containsEntry("sha256", firstVideo.get().sha256());
            assertThat(videoInputs).hasSize(2);
            assertThat(videoInputs.get(1)).containsExactly(videoInputs.getFirst());
            assertThat(registrationTypes).containsExactly(
                    "video/mp4", "model/gltf-binary", "video/mp4", "model/gltf-binary", "application/json");
            assertThat(artifactCount(runtime)).as("retry commits one GLB and one manifest and reuses the video")
                    .isEqualTo(before + 6);
            assertThat(List.of(video.get("artifactId"), object(result.get("glb")).get("artifactId"),
                    object(result.get("manifestArtifact")).get("artifactId"))).doesNotHaveDuplicates();

            HttpResponse<String> replay = send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            Map<String, Object> replayResult = read(replay.body());
            assertThat(replayResult).containsEntry("replayed", true)
                    .containsEntry("renderId", result.get("renderId"));
            for (String output : List.of("video", "glb", "manifestArtifact", "manifest")) {
                assertThat(replayResult.get(output)).as("replayed %s view", output)
                        .isEqualTo(result.get(output));
            }
            assertThat(artifactCount(runtime)).isEqualTo(before + 6);
            assertThat(registrationTypes).hasSize(5);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void committedGlbWithLostRegistrationResponseReusesVideoAndGlbOnRetryAndReplay() throws Exception {
        MediaRuntime runtime = runtime();
        AtomicBoolean loseGlbResponseOnce = new AtomicBoolean(true);
        AtomicReference<MediaArtifact> committedVideo = new AtomicReference<>();
        AtomicReference<MediaArtifact> committedGlb = new AtomicReference<>();
        List<byte[]> videoInputs = new ArrayList<>();
        List<byte[]> glbInputs = new ArrayList<>();
        List<String> videoIdempotencyKeys = new ArrayList<>();
        List<String> glbIdempotencyKeys = new ArrayList<>();
        List<String> registrationTypes = new ArrayList<>();
        Map<String, List<MediaArtifact>> registeredArtifacts = new LinkedHashMap<>();
        MediaDevProjectRenderRuntime.OutputRegistrar canonical =
                MediaDevProjectRenderRuntime.canonicalRegistrar(runtime);
        MediaDevProjectRenderRuntime.OutputRegistrar registrar = (context, request, idempotencyKey, bytes) -> {
            registrationTypes.add(request.contentType());
            if ("video/mp4".equals(request.contentType())) {
                videoInputs.add(bytes.clone());
                videoIdempotencyKeys.add(idempotencyKey);
            } else if ("model/gltf-binary".equals(request.contentType())) {
                glbInputs.add(bytes.clone());
                glbIdempotencyKeys.add(idempotencyKey);
            }
            MediaDevProjectRenderRuntime.Registered registered =
                    canonical.register(context, request, idempotencyKey, bytes);
            registeredArtifacts.computeIfAbsent(request.contentType(), ignored -> new ArrayList<>())
                    .add(registered.artifact());
            if ("video/mp4".equals(request.contentType())) {
                committedVideo.compareAndSet(null, registered.artifact());
            } else if ("model/gltf-binary".equals(request.contentType())) {
                committedGlb.compareAndSet(null, registered.artifact());
                if (loseGlbResponseOnce.compareAndSet(true, false)) {
                    throw new IllegalStateException("injected lost response after GLB commit");
                }
            }
            return registered;
        };
        HttpServer server = server(runtime, rig(runtime, registrar));
        try {
            String base = base(server);
            String requestBody = body("rig-ambiguous-glb-registration-1", spec(s -> { }), 14);
            int before = artifactCount(runtime);

            HttpResponse<String> ambiguous = send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS);
            assertThat(ambiguous.statusCode()).as(ambiguous.body()).isEqualTo(502);
            Map<String, Object> failureEnvelope = read(ambiguous.body());
            assertThat(failureEnvelope.keySet()).containsExactlyInAnyOrder("error", "meta");
            Map<String, Object> error = object(failureEnvelope.get("error"));
            assertThat(error).containsEntry("code", "RIG_OUTPUT_REGISTRATION_FAILED");
            assertThat(error.get("message").toString())
                    .contains("registration is unconfirmed", "outputs may already exist");
            assertThat(registrationTypes).containsExactly("video/mp4", "model/gltf-binary");
            MediaArtifact firstVideo = committedVideo.get();
            MediaArtifact firstGlb = committedGlb.get();
            assertThat(firstVideo).isNotNull();
            assertThat(firstGlb).isNotNull();
            assertThat(runtime.artifact(TENANT, OWNER, firstVideo.artifactId())).contains(firstVideo);
            assertThat(runtime.artifact(TENANT, OWNER, firstGlb.artifactId())).contains(firstGlb);
            byte[] firstVideoBytes = content(runtime, firstVideo.artifactId());
            byte[] firstGlbBytes = content(runtime, firstGlb.artifactId());
            assertThat(firstVideoBytes).containsExactly(videoInputs.getFirst());
            assertThat(firstGlbBytes).containsExactly(glbInputs.getFirst());
            assertThat(artifactCount(runtime))
                    .as("video and GLB are committed even though the GLB registrar response was lost")
                    .isEqualTo(before + 4);

            HttpResponse<String> retry = send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS);
            assertThat(retry.statusCode()).as(retry.body()).isEqualTo(201);
            Map<String, Object> result = read(retry.body());
            Map<String, Object> video = object(result.get("video"));
            Map<String, Object> glb = object(result.get("glb"));
            assertThat(video).containsEntry("artifactId", firstVideo.artifactId())
                    .containsEntry("artifactVersionId", firstVideo.versionId())
                    .containsEntry("sha256", firstVideo.sha256());
            assertThat(glb).containsEntry("artifactId", firstGlb.artifactId())
                    .containsEntry("artifactVersionId", firstGlb.versionId())
                    .containsEntry("sha256", firstGlb.sha256());
            assertThat(videoIdempotencyKeys).hasSize(2).containsOnly(videoIdempotencyKeys.getFirst());
            assertThat(glbIdempotencyKeys).hasSize(2).containsOnly(glbIdempotencyKeys.getFirst());
            assertThat(videoInputs).hasSize(2);
            assertThat(glbInputs).hasSize(2);
            assertThat(videoInputs.get(1)).containsExactly(videoInputs.getFirst());
            assertThat(glbInputs.get(1)).containsExactly(glbInputs.getFirst());
            assertThat(content(runtime, firstVideo.artifactId())).containsExactly(firstVideoBytes);
            assertThat(content(runtime, firstGlb.artifactId())).containsExactly(firstGlbBytes);
            assertThat(registeredArtifacts.get("video/mp4")).containsExactly(firstVideo, firstVideo);
            assertThat(registeredArtifacts.get("model/gltf-binary")).containsExactly(firstGlb, firstGlb);
            assertThat(registeredArtifacts.get("application/json")).hasSize(1);
            assertThat(registrationTypes).containsExactly(
                    "video/mp4", "model/gltf-binary", "video/mp4", "model/gltf-binary", "application/json");
            Map<String, Object> manifest = object(result.get("manifest"));
            assertThat(object(manifest.get("video"))).containsEntry("artifactId", firstVideo.artifactId())
                    .containsEntry("artifactVersionId", firstVideo.versionId());
            assertThat(object(manifest.get("glb"))).containsEntry("artifactId", firstGlb.artifactId())
                    .containsEntry("artifactVersionId", firstGlb.versionId());
            assertThat(artifactCount(runtime)).as("retry adds one manifest without duplicating video or GLB")
                    .isEqualTo(before + 6);
            assertThat(List.of(video.get("artifactId"), glb.get("artifactId"),
                    object(result.get("manifestArtifact")).get("artifactId"))).doesNotHaveDuplicates();

            HttpResponse<String> replay = send(base, "POST", RENDERS, requestBody, OWNER, PERMISSIONS);
            assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
            assertThat(read(replay.body())).containsEntry("replayed", true)
                    .containsEntry("renderId", result.get("renderId"));
            assertThat(artifactCount(runtime)).isEqualTo(before + 6);
            assertThat(registrationTypes).hasSize(5);
        } finally {
            server.stop(0);
        }
    }

    // ---- spec builders ----

    @SuppressWarnings("unchecked")
    private static Map<String, Object> bone(Map<String, Object> spec, int index) {
        return (Map<String, Object>) ((List<?>) spec.get("bones")).get(index);
    }

    private static String spec(java.util.function.Consumer<Map<String, Object>> change) throws Exception {
        Map<String, Object> spec = arm();
        change.accept(spec);
        return JSON.writeValueAsString(spec);
    }

    private static Map<String, Object> textured(MediaArtifact texture) {
        Map<String, Object> spec = arm();
        spec.put("floor", map("y", -0.4, "halfExtent", 2.0, "tiles", 4, "colorA", "#808080", "colorB", "#404040",
                "textureAssetId", "tex"));
        spec.put("assets", new ArrayList<>(List.of(map("id", "tex", "artifactId", texture.artifactId(),
                "artifactVersionId", texture.versionId()))));
        return spec;
    }

    private Path slowFirstInvocationFfmpeg(String fileName, Path started) throws Exception {
        Path first = root.resolve(fileName + ".first");
        Path script = root.resolve(fileName);
        String executable = shellQuote(ffmpeg);
        String scriptText = "#!/bin/sh\n"
                + "if [ \"${1-}\" = \"-version\" ]; then exec " + executable + " \"$@\"; fi\n"
                + "if [ ! -e " + shellQuote(first) + " ]; then\n"
                + "  : > " + shellQuote(first) + "\n"
                + "  : > " + shellQuote(started) + "\n"
                + "  sleep 30\n"
                + "fi\n"
                + "exec " + executable + " \"$@\"\n";
        Files.writeString(script, scriptText);
        Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private static String shellQuote(Path path) {
        return "'" + path.toString().replace("'", "'\"'\"'") + "'";
    }

    private static void awaitFile(Path marker) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(20);
        assertThat(Files.exists(marker)).as("the render encoder started").isTrue();
    }

    private static void assertArtifactVersionView(MediaRuntime runtime, Map<String, Object> artifactView) {
        MediaArtifact artifact = runtime.artifact(TENANT, OWNER, (String) artifactView.get("artifactId")).orElseThrow();
        assertThat(artifactView).containsEntry("artifactVersionId", artifact.versionId());
    }

    private static String body(String requestId, Object spec, int crf) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("spec", spec instanceof String text ? JSON.readValue(text, Map.class) : spec);
        body.put("encoder", Map.of("crf", crf));
        return JSON.writeValueAsString(body);
    }

    private static byte[] png() throws Exception {
        var image = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) image.setRGB(x, y, ((x / 4 + y / 4) % 2 == 0) ? 0xFFFFD000 : 0xFF2060FF);
        }
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    // ---- host builders ----

    private HttpServer server(MediaRuntime runtime) throws Exception {
        return server(runtime, rig(runtime));
    }

    private MediaDevRigRuntime rig(MediaRuntime runtime) {
        return rig(runtime, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime));
    }

    private MediaDevRigRuntime rig(MediaRuntime runtime, MediaDevProjectRenderRuntime.OutputRegistrar registrar) {
        return new MediaDevRigRuntime(runtime, ffmpeg, ffprobe, resolver, registrar, MediaDevRequestLedger.inMemory());
    }

    private HttpServer server(MediaRuntime runtime, MediaDevRigRuntime rig) throws Exception {
        MediaDevProjectTimelineRuntime projects = new MediaDevProjectTimelineRuntime(new InMemoryManagedStore());
        HttpServer server = MediaDevProjectRenderHttpTest.server(runtime, projects, null);
        server.removeContext("/");
        MediaHttpHandler handler = new MediaHttpHandler(runtime, null, null, projects).withDevRig(rig);
        server.createContext("/", new MediaSecurityFilter(handler, "dev", Map.of("MEDIA_DEV_IDENTITY_ENABLED", "true",
                "MEDIA_DEV_JWT_HMAC_SECRET", "test-only-dev-project-secret-at-least-32-bytes"),
                java.time.Clock.fixed(java.time.Instant.parse("2026-11-13T20:00:00Z"), java.time.ZoneOffset.UTC)));
        return server;
    }

    private static MediaRuntime runtime() throws Exception {
        return runtime(null, null, null);
    }

    private static MediaRuntime runtime(AtomicBoolean workspaceReadUnavailable,
                                        AtomicBoolean workspaceMismatch,
                                        AtomicInteger contentReads) throws Exception {
        Path store = Files.createTempDirectory(root, "store-");
        LocalMediaRuntimeSupport.FileArtifactStore localStore = new LocalMediaRuntimeSupport.FileArtifactStore(store);
        com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore artifactStore = localStore;
        if (workspaceReadUnavailable != null || workspaceMismatch != null || contentReads != null) {
            artifactStore = (com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore)
                    java.lang.reflect.Proxy.newProxyInstance(
                            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class.getClassLoader(),
                            new Class<?>[] {com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore.class},
                            (proxy, method, args) -> {
                                if ("lifecycleWorkspaceId".equals(method.getName()) && args != null && args.length == 4) {
                                    if (workspaceReadUnavailable != null && workspaceReadUnavailable.get()) {
                                        throw new IllegalStateException("simulated artifact workspace read outage");
                                    }
                                    if (workspaceMismatch != null && workspaceMismatch.get()) {
                                        return java.util.Optional.of("workspace-other");
                                    }
                                }
                                if ("copyContent".equals(method.getName()) && contentReads != null) {
                                    contentReads.incrementAndGet();
                                }
                                try {
                                    return method.invoke(localStore, args);
                                } catch (java.lang.reflect.InvocationTargetException wrapped) {
                                    throw wrapped.getCause();
                                }
                            });
        }
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "dev", 8093, 1_048_576, 131_072, 64L * 1024 * 1024, Duration.ofSeconds(2),
                        2, "", "", true, false, store, 0, MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT,
                        MediaRuntimeConfig.DEFAULT_DEV_RENDER_MAX_CONCURRENT_PER_TENANT),
                artifactStore, new LocalMediaRuntimeSupport.JobStore(false),
                new LocalMediaRuntimeSupport.StreamStore(), null,
                List.of(new MediaDevProjectRenderHttpTest.NoEffectProvider()),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()));
    }

    private static int artifactCount(MediaRuntime runtime) throws Exception {
        try (var files = Files.walk(Path.of(runtime.config().localStorageRoot().toString()))) {
            return (int) files.filter(Files::isRegularFile).count();
        }
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes) throws Exception {
        return upload(runtime, name, contentType, bytes, Map.of());
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes,
                                        Map<String, Object> metadata) throws Exception {
        return upload(runtime, name, contentType, bytes, metadata,
                MediaDevProjectTimelineRuntime.developmentWorkspaceId(TENANT, OWNER));
    }

    private static MediaArtifact upload(MediaRuntime runtime, String name, String contentType, byte[] bytes,
                                        Map<String, Object> metadata, String workspaceId) throws Exception {
        String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        var principal = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                TENANT, OWNER, java.time.Instant.now(),
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.DEV_ISSUED);
        var session = runtime.beginUpload(new UploadRequest(TENANT, OWNER, name, contentType, bytes.length, digest,
                "INTERNAL", Duration.ofMinutes(30), metadata), "fixture-" + digest, principal,
                "fixture-" + digest, workspaceId);
        int chunk = runtime.config().maximumChunkBytes();
        int index = 0;
        for (int offset = 0; offset < bytes.length; offset += chunk, index++) {
            runtime.appendUploadChunk(principal, session.uploadId(), index,
                    java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)));
        }
        return runtime.completeUpload(principal, session.uploadId());
    }

    private static byte[] content(MediaRuntime runtime, String artifactId) throws Exception {
        MediaArtifact artifact = runtime.artifact(TENANT, OWNER, artifactId).orElseThrow();
        var out = new java.io.ByteArrayOutputStream();
        runtime.copyArtifactContent(TENANT, OWNER, artifactId, artifact.version(), out, 64L << 20).orElseThrow();
        return out.toByteArray();
    }

    private static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        return output;
    }

    private static void deleteTree(Path path) {
        try (var walk = Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (java.io.IOException ignored) { }
    }
}
