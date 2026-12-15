package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.InMemoryMediaRightsAttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ConfirmResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Confirmation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RevokeResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationStore;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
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

    @Test
    void productRegistrarCanRevokeOnlyTheExactVersionAndReplayWithDurableReadback() throws Exception {
        byte[] bytes = "publisher-authorized-audio-source".getBytes(StandardCharsets.UTF_8);
        try (Fixture fixture = new Fixture(tempDir.resolve("product-revoke"), sha256(bytes), TENANT,
                "workspace-a")) {
            MediaArtifact artifact = fixture.upload(bytes, "workspace-a");
            MediaVerifiedLicenseIngestion ingestion = fixture.ingestion();
            ingestion.registerCompletedUpload(artifact);
            String attestationId = fixture.authority.listForVersion(
                    TENANT, artifact.artifactId(), artifact.versionId()).getFirst()
                    .attestation().attestationId();
            ResolutionRequest exactRequest = new ResolutionRequest(TENANT, artifact.artifactId(), artifact.versionId(),
                    artifact.sha256(), Scope.PROCESSING, "audio.restore");
            assertThat(fixture.authority.resolve(exactRequest).verdict()).isEqualTo(Verdict.ADMITTED);

            var revoked = ingestion.revokeProductLicense(fixture.registrar(), attestationId, "fixture-asset",
                    artifact.artifactId(), artifact.versionId(), "Publisher withdrawal");
            var replay = ingestion.revokeProductLicense(fixture.registrar(), attestationId, "fixture-asset",
                    artifact.artifactId(), artifact.versionId(), "Publisher withdrawal");

            assertThat(revoked.replayed()).isFalse();
            assertThat(revoked.record().revocation()).isNotNull();
            assertThat(replay.replayed()).isTrue();
            assertThat(replay.record()).isEqualTo(revoked.record());
            assertThat(fixture.authority.find(TENANT, attestationId).orElseThrow())
                    .isEqualTo(revoked.record());
            var afterRevocation = fixture.authority.resolve(exactRequest);
            assertThat(afterRevocation.verdict()).isEqualTo(Verdict.REVOKED);
            assertThat(afterRevocation.reasons()).contains(
                    com.ghatana.media.runtime.MediaRightsConsentContracts.Reason.REVOKED);
        }
    }

    @Test
    void productRegistrarRevocationRejectsWrongVersionAndUnavailableRightsAuthority() throws Exception {
        byte[] bytes = "publisher-authorized-audio-source".getBytes(StandardCharsets.UTF_8);
        try (Fixture fixture = new Fixture(tempDir.resolve("product-revoke-scope"), sha256(bytes), TENANT,
                "workspace-a")) {
            MediaArtifact artifact = fixture.upload(bytes, "workspace-a");
            var ingestion = fixture.ingestion();
            ingestion.registerCompletedUpload(artifact);
            String attestationId = fixture.authority.listForVersion(
                    TENANT, artifact.artifactId(), artifact.versionId()).getFirst()
                    .attestation().attestationId();

            assertThatThrownBy(() -> ingestion.revokeProductLicense(fixture.registrar(), attestationId,
                    "fixture-asset", artifact.artifactId(), "r1_" + "0".repeat(64), "Publisher withdrawal"))
                    .isInstanceOf(MediaVerifiedLicenseIngestion.RevocationException.class)
                    .satisfies(failure -> assertThat(((MediaVerifiedLicenseIngestion.RevocationException) failure).code())
                            .isEqualTo(MediaVerifiedLicenseIngestion.RevocationCode.LICENSE_SCOPE_MISMATCH));
            assertThat(fixture.authority.find(TENANT, attestationId).orElseThrow().revocation()).isNull();

            fixture.store.available = false;
            assertThatThrownBy(() -> ingestion.revokeProductLicense(fixture.registrar(), attestationId,
                    "fixture-asset", artifact.artifactId(), artifact.versionId(), "Publisher withdrawal"))
                    .isInstanceOf(MediaVerifiedLicenseIngestion.RevocationException.class)
                    .satisfies(failure -> assertThat(((MediaVerifiedLicenseIngestion.RevocationException) failure).code())
                            .isEqualTo(MediaVerifiedLicenseIngestion.RevocationCode.RIGHTS_AUTHORITY_UNAVAILABLE));
            fixture.store.available = true;
        }
    }

    @Test
    void productRegistrarRevocationRejectsAnAttestationOutsideTheVerifiedCatalogScope() throws Exception {
        byte[] bytes = "publisher-authorized-audio-source".getBytes(StandardCharsets.UTF_8);
        try (Fixture fixture = new Fixture(tempDir.resolve("product-revoke-catalog-scope"), sha256(bytes), TENANT,
                "workspace-a")) {
            MediaArtifact artifact = fixture.upload(bytes, "workspace-a");
            var ingestion = fixture.ingestion();
            ingestion.registerCompletedUpload(artifact);
            String attestationId = fixture.authority.listForVersion(
                    TENANT, artifact.artifactId(), artifact.versionId()).getFirst()
                    .attestation().attestationId();

            assertThatThrownBy(() -> ingestion.revokeProductLicense(fixture.registrar(), attestationId,
                    "different-catalog-entry", artifact.artifactId(), artifact.versionId(), "Publisher withdrawal"))
                    .isInstanceOf(MediaVerifiedLicenseIngestion.RevocationException.class)
                    .satisfies(failure -> assertThat(((MediaVerifiedLicenseIngestion.RevocationException) failure).code())
                            .isEqualTo(MediaVerifiedLicenseIngestion.RevocationCode.LICENSE_RECORD_NOT_FOUND));
            assertThat(fixture.authority.find(TENANT, attestationId).orElseThrow().revocation()).isNull();
        }
    }

    private final class Fixture implements AutoCloseable {
        private final MediaRuntime runtime;
        private final MediaRightsConsentAuthority authority;
        private final MediaDevVerifiedLicenseCatalog catalog;
        private final ToggleReadyRightsStore store = new ToggleReadyRightsStore();

        Fixture(Path root, String digest, String catalogTenant, String catalogWorkspace) throws Exception {
            Files.createDirectories(root);
            Path catalogPath = root.resolve("catalog.json");
            Files.writeString(catalogPath, catalogJson(digest, catalogTenant, catalogWorkspace));
            catalog = MediaDevVerifiedLicenseCatalog.load(
                    Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogPath.toString()));
            authority = new MediaRightsConsentAuthority(store, TEST_CLOCK);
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
            return MediaVerifiedLicenseIngestion.forTest(
                    runtime, authority, TEST_CLOCK, catalog, REGISTRAR_SUBJECT, registrar());
        }

        VerifiedIdentity registrar() {
            VerifiedIdentity registrar = new VerifiedIdentity("https://issuer.example.test", REGISTRAR_SUBJECT,
                    TENANT, TEST_CLOCK.instant(), AssuranceSource.OIDC_VERIFIED);
            return registrar;
        }

        @Override public void close() { runtime.close(); }
    }

    private static final class ToggleReadyRightsStore implements AttestationStore {
        private final InMemoryMediaRightsAttestationStore delegate = new InMemoryMediaRightsAttestationStore();
        private volatile boolean available = true;

        @Override public String storeId() { return "toggle-ready-test-store"; }
        @Override public boolean ready() { return available; }
        @Override public void append(Attestation attestation) { delegate.append(attestation); }
        @Override public java.util.Optional<AttestationRecord> find(String tenantId, String attestationId) {
            return delegate.find(tenantId, attestationId);
        }
        @Override public java.util.List<AttestationRecord> listForArtifact(String tenantId, String artifactId) {
            return delegate.listForArtifact(tenantId, artifactId);
        }
        @Override public ConfirmResult confirm(String tenantId, String attestationId, Confirmation confirmation) {
            return delegate.confirm(tenantId, attestationId, confirmation);
        }
        @Override public RevokeResult revoke(String tenantId, String attestationId, Revocation revocation) {
            return delegate.revoke(tenantId, attestationId, revocation);
        }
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
