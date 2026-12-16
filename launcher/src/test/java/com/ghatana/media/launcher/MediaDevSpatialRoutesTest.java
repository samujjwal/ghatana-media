package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Resolution;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RightsConsentResolver;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class MediaDevSpatialRoutesTest {
    private static final String TENANT = "tenant-spatial-route-test";
    private static final String PRINCIPAL = "principal-spatial-route-test";

    @Test
    void sourceLookupUsesTheExactVersionWithinTheAuthenticatedOwnerScope() {
        MediaRuntime runtime = mock(MediaRuntime.class);
        var reference = new com.ghatana.media.runtime.MediaArtifactVersionReference("artifact", "older-version");
        MediaArtifact base = artifact("artifact", "a".repeat(64), Map.of());
        MediaArtifact older = new MediaArtifact(base.tenantId(), base.principalId(), base.artifactId(),
                reference.versionId(), base.fileName(), base.contentType(), base.sizeBytes(), base.sha256(),
                base.objectReference(), base.classification(), base.createdAt(), base.expiresAt(), base.metadata());
        when(runtime.artifact(TENANT, PRINCIPAL, reference)).thenReturn(Optional.of(older));
        MediaDevVideoRuntime video = new MediaDevVideoRuntime(runtime, Path.of("/unused/ffmpeg"), Path.of("/unused/ffprobe"),
                null, MediaDevProjectRenderRuntime.canonicalRegistrar(runtime),
                MediaDevRequestLedger.inMemory(), null, null);
        assertThat(video.source(TENANT, PRINCIPAL, "artifact", "older-version")).isEqualTo(older);
        verify(runtime).artifact(TENANT, PRINCIPAL, reference);
        verifyNoMoreInteractions(runtime);
    }

    @Test
    void spatialArtifactResponseAndSourceLookupUseOpaqueArtifactVersionId() throws Exception {
        Path root = Files.createTempDirectory("media-spatial-route-version-");
        try (MediaRuntime runtime = MediaDevProjectRenderHttpTest.runtime(root, 1, 1)) {
            byte[] bytes = new byte[] {0, 1, 2, 3};
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            var upload = runtime.beginUpload(new UploadRequest(TENANT, PRINCIPAL, "spatial.mp4", "video/mp4",
                    bytes.length, sha256, "INTERNAL", Duration.ofMinutes(30), Map.of()), "spatial-route-upload");
            runtime.appendChunk(TENANT, PRINCIPAL, upload.uploadId(), 0, bytes);
            MediaArtifact artifact = runtime.completeUpload(TENANT, PRINCIPAL, upload.uploadId());

            Map<String, Object> view = MediaDevSpatialRoutes.artifactView(artifact);
            assertThat(view).containsEntry("artifactId", artifact.artifactId())
                    .containsEntry("artifactVersionId", artifact.versionId())
                    .containsEntry("sha256", sha256);
            assertThat(view.get("artifactVersionId")).isNotEqualTo("sha256:" + sha256);

            AtomicReference<ResolutionRequest> resolved = new AtomicReference<>();
            RightsConsentResolver rights = new RightsConsentResolver() {
                @Override public String resolverId() { return "spatial-version-test"; }
                @Override public boolean ready() { return true; }
                @Override public Resolution resolve(ResolutionRequest request) {
                    resolved.set(request);
                    boolean exact = artifact.versionId().equals(request.artifactVersion())
                            && sha256.equals(request.contentSha256());
                    return exact
                            ? new Resolution(Verdict.ADMITTED, Set.of(), List.of("att-exact-version"), resolverId())
                            : new Resolution(Verdict.DENIED, Set.of(Reason.NO_ATTESTATION), List.of(), resolverId());
                }
            };
            MediaDevVideoRuntime video = new MediaDevVideoRuntime(runtime,
                    Path.of(System.getProperty("java.io.tmpdir"), "unused-ffmpeg"),
                    Path.of(System.getProperty("java.io.tmpdir"), "unused-ffprobe"), rights,
                    MediaDevProjectRenderRuntime.canonicalRegistrar(runtime),
                    MediaDevRequestLedger.inMemory(), null, null);
            assertThat(video.source(TENANT, PRINCIPAL, artifact.artifactId(), (String) view.get("artifactVersionId")))
                    .isEqualTo(artifact);
            assertThatThrownBy(() -> video.source(TENANT, PRINCIPAL, artifact.artifactId(), "sha256:" + sha256))
                    .isInstanceOf(MediaDevProjectRenderRuntime.SourceVersionUnavailableException.class);
            assertThat(MediaDevVideoRuntime.sourceRef(artifact)).containsEntry("artifactVersionId", artifact.versionId())
                    .containsEntry("sha256", sha256);
            assertThat(video.admit(TENANT, artifact).admitted()).isTrue();
            assertThat(resolved.get().artifactVersion()).isEqualTo(artifact.versionId());
            assertThat(resolved.get().contentSha256()).isEqualTo(sha256);
            MediaArtifact sameDigestDifferentVersion = new MediaArtifact(artifact.tenantId(), artifact.principalId(),
                    artifact.artifactId(), MediaArtifact.issueVersionId(), artifact.fileName(), artifact.contentType(),
                    artifact.sizeBytes(), artifact.sha256(), artifact.objectReference(), artifact.classification(),
                    artifact.createdAt(), artifact.expiresAt(), artifact.metadata());
            assertThat(sameDigestDifferentVersion.sha256()).isEqualTo(artifact.sha256());
            assertThat(sameDigestDifferentVersion.versionId()).isNotEqualTo(artifact.versionId());
            assertThatThrownBy(() -> video.admit(TENANT, sameDigestDifferentVersion))
                    .isInstanceOf(MediaDevVideoRuntime.VideoRightsNotAdmittedException.class);
            assertThat(resolved.get().artifactVersion()).isEqualTo(sameDigestDifferentVersion.versionId());
            assertThat(resolved.get().contentSha256()).isEqualTo(artifact.sha256());
        }
    }

    @Test
    void spatialReadbackRequiresExactSourceParentAndResultDigests() {
        MediaArtifact source = artifact("source", "a".repeat(64), Map.of());
        Map<String, Object> sourceRef = MediaDevVideoRuntime.sourceRef(source);
        String outputDigest = "b".repeat(64);
        MediaDevSpatialRuntime.requireExactLineage(artifact("export", outputDigest, Map.of(
                "source", sourceRef, "parent", sourceRef, "resultSha256", outputDigest)), source);

        var mismatchedSource = new java.util.LinkedHashMap<>(sourceRef);
        mismatchedSource.put("sha256", "c".repeat(64));
        var mismatchedParent = new java.util.LinkedHashMap<>(sourceRef);
        mismatchedParent.put("artifactVersionId", MediaArtifact.issueVersionId());
        for (Map<String, Object> lineage : List.<Map<String, Object>>of(
                Map.of("source", mismatchedSource, "parent", sourceRef, "resultSha256", outputDigest),
                Map.of("source", sourceRef, "parent", mismatchedParent, "resultSha256", outputDigest),
                Map.of("source", sourceRef, "parent", sourceRef, "resultSha256", "d".repeat(64)))) {
            assertThatThrownBy(() -> MediaDevSpatialRuntime.requireExactLineage(
                    artifact("export", outputDigest, lineage), source))
                    .isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class,
                            failure -> assertThat(failure.code()).isEqualTo("SPATIAL_LINEAGE_INVALID"));
        }
    }

    @Test
    void spatialReplayBindsTheDeclaredPoseToTheVerifiedFileAndTheRequestedOrientation() {
        var pose = new MediaDevMp4Spherical.Pose(2.5, 0, -1);
        var expected = new MediaDevSpatialRuntime.Declaration("EQUIRECTANGULAR", "MONO", pose);
        var declaration = Map.of("projection", "EQUIRECTANGULAR", "stereoMode", "MONO", "declaredBy", PRINCIPAL,
                "initialView", Map.of("yawDegrees", 2.5, "pitchDegrees", 0, "rollDegrees", -1));
        var side = new java.util.LinkedHashMap<String, Object>(Map.of("projection", "equirectangular",
                "stereoMode", "MONO", "projectionBounds", "FULL_SPHERE", "yawFixed1616", pose.yawFixed(),
                "pitchFixed1616", 0L, "rollFixed1616", pose.rollFixed()));
        var output = artifact("export", "b".repeat(64), Map.of("declaration", declaration,
                "verification", Map.of("sideData", Map.copyOf(side))));
        assertThat(MediaDevSpatialRuntime.verifiedDeclaration(output, expected)).isEqualTo(expected);
        var different = new MediaDevSpatialRuntime.Declaration("EQUIRECTANGULAR", "MONO",
                MediaDevMp4Spherical.Pose.identity());
        assertThatThrownBy(() -> MediaDevSpatialRuntime.verifiedDeclaration(output, different))
                .isInstanceOf(MediaDevVideoRuntime.VideoRefusedException.class);
        side.put("rollFixed1616", 0);
        var changed = artifact("export", "b".repeat(64), Map.of("declaration", declaration,
                "verification", Map.of("sideData", side)));
        assertThatThrownBy(() -> MediaDevSpatialRuntime.verifiedDeclaration(changed, null))
                .isInstanceOf(MediaDevVideoRuntime.VideoRefusedException.class);
    }

    @Test
    void spatialExportRequiresDeriveAuthorityBeforeSourceAccessOrRegistration() {
        for (RuntimeException failure : List.of(
                new MediaHttpHandler.WorkspaceProducerAuthorityDeniedException(),
                new MediaHttpHandler.WorkspaceProducerAuthorityUnavailableException())) {
            MediaRuntime runtime = mock(MediaRuntime.class);
            MediaDevVideoRuntime video = mock(MediaDevVideoRuntime.class);
            MediaDevSpatialRuntime spatial = new MediaDevSpatialRuntime(runtime, video);
            List<String> requestedScopes = new ArrayList<>();
            String requestId = "spatial-authority-" + failure.getClass().getSimpleName();
            var context = new MediaDevProjectRenderRuntime.RegistrationContext(
                    new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.EPOCH), "workspace-spatial", requestId,
                    operationScope -> {
                        requestedScopes.add(operationScope);
                        throw failure;
                    });
            var request = new MediaDevSpatialRuntime.ExportRequest(requestId, "source-artifact", "source-version",
                    new MediaDevSpatialRuntime.Declaration("EQUIRECTANGULAR", "MONO",
                            new MediaDevMp4Spherical.Pose(0, 0, 0)));

            assertThatThrownBy(() -> spatial.export(context, request)).isSameAs(failure);
            assertThat(requestedScopes).containsExactly(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
            // These are the runtime's source metadata/content and output registration seams. The pre-read authority
            // failure must stop before either can be observed.
            verifyNoInteractions(runtime, video);
        }
    }

    @Test
    void spatialExportRequiresPersistedWorkspaceForExactSourceVersion() {
        MediaRuntime runtime = mock(MediaRuntime.class);
        MediaDevVideoRuntime video = mock(MediaDevVideoRuntime.class);
        MediaDevSpatialRuntime spatial = new MediaDevSpatialRuntime(runtime, video);
        String requestId = "spatial-missing-source-workspace";
        List<String> requestedScopes = new ArrayList<>();
        var context = new MediaDevProjectRenderRuntime.RegistrationContext(
                new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.EPOCH), "workspace-spatial", requestId,
                operationScope -> {
                    requestedScopes.add(operationScope);
                    return new MediaDevProjectRenderRuntime.RegistrationAuthority(TENANT, PRINCIPAL,
                            "workspace-spatial", operationScope,
                            MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                            null, null, null, null);
                });
        var request = new MediaDevSpatialRuntime.ExportRequest(requestId, "source-artifact", "source-version",
                new MediaDevSpatialRuntime.Declaration("EQUIRECTANGULAR", "MONO",
                        new MediaDevMp4Spherical.Pose(0, 0, 0)));
        when(runtime.artifactWorkspaceId(TENANT, PRINCIPAL, "source-artifact", "source-version"))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> spatial.export(context, request))
                .isInstanceOfSatisfying(MediaDevVideoRuntime.VideoRefusedException.class, failure -> {
                    assertThat(failure.status()).isEqualTo(503);
                    assertThat(failure.code()).isEqualTo("SPATIAL_WORKSPACE_AUTHORITY_UNAVAILABLE");
                });

        assertThat(requestedScopes).containsExactly(MediaSharedWorkspaceMembership.ARTIFACT_DERIVE_SCOPE);
        verify(runtime).artifactWorkspaceId(TENANT, PRINCIPAL, "source-artifact", "source-version");
        verifyNoMoreInteractions(runtime);
        verifyNoInteractions(video);
    }

    private static MediaArtifact artifact(String id, String digest, Map<String, Object> metadata) {
        Instant at = Instant.parse("2026-12-01T00:00:00Z");
        return new MediaArtifact(TENANT, PRINCIPAL, id, MediaArtifact.issueVersionId(), id + ".mp4",
                "video/mp4", 4, digest, "fixture:" + id, "INTERNAL", at, at.plusSeconds(60), metadata);
    }

    @Test
    void publicationRechecksExactSourceWorkspaceAndCurrentRights() {
        MediaRuntime runtime = mock(MediaRuntime.class);
        MediaDevVideoRuntime video = mock(MediaDevVideoRuntime.class);
        var spatial = new MediaDevSpatialRuntime(runtime, video);
        var source = artifact("source", "a".repeat(64), Map.of());
        var context = new MediaDevProjectRenderRuntime.RegistrationContext(
                new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.EPOCH), "workspace-spatial", "request",
                ignored -> { throw new AssertionError("unexpected authorization"); });
        when(runtime.artifactWorkspaceId(TENANT, PRINCIPAL, source.artifactId(), source.versionId()))
                .thenReturn(Optional.of("workspace-spatial"));
        when(video.source(TENANT, PRINCIPAL, source.artifactId(), source.versionId())).thenReturn(source);
        var admitted = new Resolution(Verdict.ADMITTED, Set.of(), List.of("test-attestation"), "test-resolver");
        var revoked = new MediaDevVideoRuntime.VideoRightsNotAdmittedException(
                "RIGHTS_DENIED", new Resolution(Verdict.DENIED, Set.of(), List.of(), "test-resolver"), source.artifactId());
        when(video.admit(TENANT, source, MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE))
                .thenReturn(admitted).thenThrow(revoked);

        assertThat(spatial.currentSource(context, source)).isEqualTo(admitted);
        assertThatThrownBy(() -> spatial.currentSource(context, source)).isSameAs(revoked);
        org.mockito.Mockito.verify(video, org.mockito.Mockito.times(2))
                .admit(TENANT, source, MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE);

        var changed = new MediaArtifact(source.tenantId(), source.principalId(), source.artifactId(), source.versionId(),
                source.fileName(), source.contentType(), source.sizeBytes(), "b".repeat(64), source.objectReference(),
                source.classification(), source.createdAt(), source.expiresAt(), source.metadata());
        when(video.source(TENANT, PRINCIPAL, source.artifactId(), source.versionId())).thenReturn(changed);
        assertThatThrownBy(() -> spatial.currentSource(context, source))
                .isInstanceOf(MediaDevProjectRenderRuntime.SourceVersionUnavailableException.class);
        org.mockito.Mockito.verify(video, org.mockito.Mockito.times(2))
                .admit(TENANT, source, MediaSourceAuthorizationContracts.SPATIAL_EXPORT_PURPOSE);
    }

}
