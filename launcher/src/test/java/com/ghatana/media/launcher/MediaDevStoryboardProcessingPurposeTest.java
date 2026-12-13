package com.ghatana.media.launcher;

import com.ghatana.media.runtime.InMemoryMediaRightsAttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRightsConsentAuthority.AttestRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseRegistration;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** Purpose propagation for storyboard sources; all identities and attestations here are synthetic test fixtures. */
class MediaDevStoryboardProcessingPurposeTest {
    private static final String TENANT = "tenant-storyboard-purpose-test";
    private static final String OWNER = "test-principal-storyboard-owner";
    private static final String VERSION = "av1_storyboard_bbb_frame_02401";
    private static final String CATALOG_ENTRY = "blender-big-buck-bunny-frame-02401-storyboard-render";
    private static final String DIGEST = "54a41726fe34a405d95502505d0fa225f1024bb2671a7996bfc0d197c355a760";
    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void exactBunnyFrameCatalogGrantAdmitsOnlyProjectRenderPurposeThroughStoryboardRightsSupport() throws Exception {
        Path root = repositoryRoot();
        Path frame = root.resolve("test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/source/png/")
                .resolve("big_buck_bunny_02401.png");
        Path attribution = root.resolve("test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/ATTRIBUTION.txt");
        MediaDevVerifiedLicenseCatalog catalog = MediaDevVerifiedLicenseCatalog.load(Map.of(
                MediaDevVerifiedLicenseCatalog.FILE_ENV,
                root.resolve("config/development/verified-source-license-catalog.json").toString()));
        MediaDevVerifiedLicenseCatalog.Entry entry = catalog.entry(CATALOG_ENTRY);

        assertThat(entry).isNotNull();
        assertThat(sha256(Files.readAllBytes(frame))).isEqualTo(DIGEST);
        assertThat(entry.preparedArtifactSha256()).isEqualTo(DIGEST);
        assertThat(entry.upstreamAssetSha256()).isEqualTo(DIGEST);
        assertThat(entry.upstreamFileSha256s()).containsExactly(DIGEST);
        assertThat(entry.sourceOwner()).isEqualTo("Blender Foundation");
        assertThat(entry.publisher()).isEqualTo("Xiph.org");
        assertThat(entry.licenseId()).isEqualTo("CC-BY-3.0");
        assertThat(entry.licenseVersion()).isEqualTo("3.0 Unported");
        assertThat(entry.verificationEvidenceSha256()).isEqualTo(sha256(Files.readAllBytes(attribution)));
        assertThat(entry.requiredAttribution()).contains("Blender Foundation", "02401", "CC BY 3.0",
                "PNG bytes are preserved unmodified");
        assertThat(entry.allowedProcessingPurposes())
                .containsExactlyInAnyOrder(MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE,
                        MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);

        MediaArtifact artifact = artifact(frame);
        var store = new InMemoryMediaRightsAttestationStore();
        MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(store, CLOCK);
        var workload = new AuthenticatedPrincipal(TENANT, "oidc:123456789012:storyboard-license-test",
                NOW, AssuranceSource.OIDC_VERIFIED);
        var registration = new VerifiedLicenseRegistration(artifact.artifactId(), artifact.versionId(), DIGEST,
                entry.expiresAt(), entry.provenance(OWNER, "test-workspace-storyboard"));
        var registered = authority.registerVerifiedLicense(workload, registration);
        assertThat(registered.record().attestation().origin()).isEqualTo(AttestationOrigin.VERIFIED_LICENSE);

        var support = new MediaDevDubSupport(mock(MediaRuntime.class),
                mock(MediaDevProjectRenderRuntime.OutputRegistrar.class), authority);
        assertThat(support.requireProcessing(TENANT, OWNER, artifact,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE).evidenceRef())
                .contains(registered.record().attestation().attestationId());
        assertThat(support.requireProcessing(TENANT, OWNER, artifact,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE).evidenceRef())
                .contains(registered.record().attestation().attestationId());

        assertThat(authority.resolve(new com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest(
                TENANT, artifact.artifactId(), artifact.versionId(), artifact.sha256(), Scope.PROCESSING,
                "storyboard.render")).reasons()).containsExactly(Reason.LICENSE_PURPOSE_NOT_ALLOWED);
        assertThatThrownBy(() -> support.requireProcessing(TENANT, OWNER, artifact, "storyboard.render"))
                .isInstanceOfSatisfying(MediaDevSpeechRuntime.SpeechRefusedException.class,
                        refused -> assertThat(refused.code()).isEqualTo("RIGHTS_DECISION_DENIED"));
    }

    @Test
    void exactPurposeDoesNotChangeExistingHumanDeclarationBehavior() throws Exception {
        Path root = repositoryRoot();
        Path frame = root.resolve("test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/source/png/")
                .resolve("big_buck_bunny_02401.png");
        MediaArtifact artifact = artifact(frame);
        MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(
                new InMemoryMediaRightsAttestationStore(), CLOCK);
        authority.attest(new AuthenticatedPrincipal(TENANT, OWNER, NOW), new AttestRequest(
                artifact.artifactId(), artifact.versionId(), artifact.sha256(), StatementKind.MEDIA_RIGHTS,
                Set.of(Scope.PROCESSING), "TEST_ONLY: synthetic human-declaration behavior fixture",
                null, null, null));

        var support = new MediaDevDubSupport(mock(MediaRuntime.class),
                mock(MediaDevProjectRenderRuntime.OutputRegistrar.class), authority);
        assertThat(support.requireProcessing(TENANT, OWNER, artifact,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE).subjects()).hasSize(1);
    }

    private static MediaArtifact artifact(Path frame) throws Exception {
        byte[] bytes = Files.readAllBytes(frame);
        return new MediaArtifact(TENANT, OWNER, "bbb-frame-02401", VERSION, "big_buck_bunny_02401.png",
                "image/png", bytes.length, DIGEST, "test-only:bbb-frame-02401", "TEST_ONLY", NOW,
                NOW.plusSeconds(600), Map.of());
    }

    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null) {
            if (Files.isRegularFile(candidate.resolve("config/development/verified-source-license-catalog.json"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("repository root not found from test working directory");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
