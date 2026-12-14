package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.InMemoryMediaRightsAttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaVerifiedLicenseIngestionTest {
    private static final String TENANT = "tenant-license-ingestion";
    private static final String UPLOADER = "principal-license-ingestion";
    private static final String REGISTRAR_SUBJECT = "licensed-source-registrar-fixture";
    private static final Clock TEST_CLOCK = Clock.systemUTC();

    @TempDir Path tempDir;

    @Test
    void productIngestionIsAbsentWithoutCatalogAndFailsClosedWithoutCanonicalAuthority() {
        Clock clock = Clock.systemUTC();

        assertThat(MediaVerifiedLicenseIngestion.compose(Map.of(), null, null, clock)).isEmpty();
        assertThatThrownBy(() -> MediaVerifiedLicenseIngestion.compose(
                Map.of(MediaDevVerifiedLicenseCatalog.PRODUCT_FILE_ENV, "/mounted/license-catalog.json"),
                null, null, clock))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("selected durable Media rights authority");
    }

    @Test
    void sourceRightsExpiryUsesInjectedClockAtTheMillisecondStorageBoundary() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-14T12:00:00.001Z"), ZoneOffset.UTC);

        assertThat(MediaVerifiedLicenseIngestion.sourceRightsExpiry(
                Instant.parse("2026-12-14T12:00:00.002Z"), clock))
                .isEqualTo(Instant.parse("2026-12-14T12:00:00.002Z"));
        assertThatThrownBy(() -> MediaVerifiedLicenseIngestion.sourceRightsExpiry(
                Instant.parse("2026-12-14T12:00:00.001999999Z"), clock))
                .isInstanceOf(MediaVerifiedLicenseIngestion.RegistrationException.class)
                .satisfies(failure -> assertThat(((MediaVerifiedLicenseIngestion.RegistrationException) failure).code())
                        .isEqualTo(MediaVerifiedLicenseIngestion.Code.LICENSE_EXPIRED));
    }

    @Test
    void completedUploadRegistersOnlyTheExactDigestTenantAndWorkspaceAndReplaysIdempotently() throws Exception {
        byte[] bytes = "publisher-authorized-audio-source".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(bytes);
        try (Fixture fixture = new Fixture(tempDir.resolve("exact"), digest, TENANT, "workspace-a")) {
            MediaArtifact artifact = fixture.upload(bytes, "workspace-a");
            MediaVerifiedLicenseIngestion ingestion = fixture.ingestion();

            ingestion.registerCompletedUpload(artifact);
            ingestion.registerCompletedUpload(artifact);

            var records = fixture.authority.listForVersion(TENANT, artifact.artifactId(), artifact.versionId());
            assertThat(records).hasSize(1);
            var attestation = records.getFirst().attestation();
            assertThat(attestation.origin()).isEqualTo(AttestationOrigin.VERIFIED_LICENSE);
            assertThat(attestation.contentSha256()).isEqualTo(digest);
            assertThat(attestation.verifiedLicenseProvenance().artifactOwnerPrincipalId()).isEqualTo(UPLOADER);
            assertThat(attestation.verifiedLicenseProvenance().workspaceId()).isEqualTo("workspace-a");
            assertThat(attestation.verifiedLicenseProvenance().licenseId()).isEqualTo("CC0-1.0");
        }
    }

    @Test
    void completedUploadWithUnmatchedDigestTenantOrWorkspaceGetsNoLicenseRecord() throws Exception {
        byte[] registeredBytes = "publisher-authorized-audio-source".getBytes(StandardCharsets.UTF_8);
        byte[] unmatchedBytes = "different uploaded bytes".getBytes(StandardCharsets.UTF_8);
        try (Fixture fixture = new Fixture(tempDir.resolve("unmatched"), sha256(registeredBytes), TENANT,
                "workspace-a")) {
            MediaArtifact unmatched = fixture.upload(unmatchedBytes, "workspace-a");
            fixture.ingestion().registerCompletedUpload(unmatched);
            assertThat(fixture.authority.listForVersion(TENANT, unmatched.artifactId(), unmatched.versionId()))
                    .isEmpty();
        }
        try (Fixture fixture = new Fixture(tempDir.resolve("workspace-mismatch"), sha256(registeredBytes), TENANT,
                "workspace-b")) {
            MediaArtifact wrongWorkspace = fixture.upload(registeredBytes, "workspace-a");
            fixture.ingestion().registerCompletedUpload(wrongWorkspace);
            assertThat(fixture.authority.listForVersion(
                    TENANT, wrongWorkspace.artifactId(), wrongWorkspace.versionId())).isEmpty();
        }
        try (Fixture fixture = new Fixture(tempDir.resolve("tenant-mismatch"), sha256(registeredBytes),
                "tenant-other", "workspace-a")) {
            MediaArtifact wrongTenant = fixture.upload(registeredBytes, "workspace-a");
            fixture.ingestion().registerCompletedUpload(wrongTenant);
            assertThat(fixture.authority.listForVersion(
                    TENANT, wrongTenant.artifactId(), wrongTenant.versionId())).isEmpty();
        }
    }

    private final class Fixture implements AutoCloseable {
        private final MediaRuntime runtime;
        private final MediaRightsConsentAuthority authority;
        private final MediaDevVerifiedLicenseCatalog catalog;

        Fixture(Path root, String digest, String catalogTenant, String catalogWorkspace) throws Exception {
            Files.createDirectories(root);
            Path catalogPath = root.resolve("catalog.json");
            Files.writeString(catalogPath, catalogJson(digest, catalogTenant, catalogWorkspace));
            catalog = MediaDevVerifiedLicenseCatalog.load(
                    Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogPath.toString()));
            authority = new MediaRightsConsentAuthority(new InMemoryMediaRightsAttestationStore(), TEST_CLOCK);
            var config = new MediaRuntimeConfig(true, "local", 8093, 1_024, 256, 1_024,
                    Duration.ofSeconds(2), 1, "", "", true, false, root);
            runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root),
                    new LocalMediaRuntimeSupport.JobStore(), new LocalMediaRuntimeSupport.StreamStore(), null,
                    MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), MediaLifecyclePublisher.disabled(),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), null, null,
                    TEST_CLOCK, authority);
        }

        MediaArtifact upload(byte[] bytes, String workspaceId) {
            var authenticated = new AuthenticatedPrincipal(TENANT, UPLOADER, TEST_CLOCK.instant());
            UploadRequest request = new UploadRequest(TENANT, UPLOADER, "source.wav", "audio/wav", bytes.length,
                    sha256(bytes), "PUBLIC", Duration.ofDays(2), Map.of());
            var session = runtime.beginUpload(request, "catalog-ingestion-" + workspaceId,
                    authenticated, "test-correlation", workspaceId);
            runtime.appendUploadChunk(authenticated, session.uploadId(), 0, bytes);
            return runtime.completeUpload(authenticated, session.uploadId());
        }

        MediaVerifiedLicenseIngestion ingestion() {
            VerifiedIdentity registrar = new VerifiedIdentity("https://issuer.example.test", REGISTRAR_SUBJECT,
                    TENANT, TEST_CLOCK.instant(), AssuranceSource.OIDC_VERIFIED);
            return MediaVerifiedLicenseIngestion.forTest(
                    runtime, authority, TEST_CLOCK, catalog, REGISTRAR_SUBJECT, registrar);
        }

        @Override public void close() { runtime.close(); }
    }

    private static String catalogJson(String digest, String tenant, String workspace) {
        return """
                {"schemaVersion":1,"entries":[{"id":"fixture-asset","catalogVersion":"1.0",
                "tenantId":"%s","workspaceId":"%s","sourceOwner":"Publisher",
                "publisher":"Publisher","licenseId":"CC0-1.0","licenseVersion":"1.0",
                "sourceUrl":"https://assets.example.test/audio.wav","upstreamAssetSha256":"%s",
                "upstreamFileSha256s":["%s"],"preparedArtifactSha256":"%s",
                "verificationEvidenceRef":"fixture:license-evidence","verificationEvidenceSha256":"%s",
                "requiredAttribution":"","scope":"PROCESSING","allowedProcessingPurposes":["audio.restore"],
                "expiresAt":"2099-01-01T00:00:00Z"}]}
                """.formatted(tenant, workspace, "a".repeat(64), "a".repeat(64), digest, "e".repeat(64));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
