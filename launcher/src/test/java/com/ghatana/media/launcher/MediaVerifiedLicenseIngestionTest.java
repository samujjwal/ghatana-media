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
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.provider.aws.PostgresqlMediaRightsAttestationStore;
import com.ghatana.media.provider.aws.PostgresqlMediaSourceAuthorizationAuthority;
import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEngineLifecycle;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.governance.PolicyEvaluationRequest;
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
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.S3Client;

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
    void openImagesRegisterExactBytesAttributionAndOnlyAnalysisPurpose() throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "An isolated PostgreSQL container requires Docker");
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse("postgres:16-alpine"))) {
            postgres.start();
            try (AutoCloseable installed = installIsolatedPostgres(postgres);
                 var policy = new AllowFixturePolicy();
                 var sourceAuthority = new PostgresqlMediaSourceAuthorizationAuthority(policy, "policy-v1")) {
                verifyOpenImagesRegistration(sourceAuthority);
            }
        }
    }

    @Test
    void animatedJ16SourcesUseUniqueCatalogBindingsAndCurrentPurpose() throws Exception {
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isRegularFile(
                repository.resolve("config/development/verified-source-license-catalog.json"))) {
            repository = repository.getParent();
        }
        if (repository == null) throw new IllegalStateException("Media repository root is unavailable");
        var catalog = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                repository.resolve("config/development/verified-source-license-catalog.json").toString()));
        catalog.verifyEvidence(repository);
        Path pack = repository.resolve("examples/media-reference-pack/j16-animated-stock-v4");
        for (String name : List.of("source.mp4", "stock-speech.wav")) {
            String digest = sha256(Files.readAllBytes(pack.resolve(name)));
            var matches = catalog.matchingPreparedArtifactSha256(digest);
            assertThat(matches).hasSize(1);
            assertThat(matches.getFirst().allowedProcessingPurposes()).contains(MediaDevDubVideoRuntime.ANIMATE_PURPOSE);
        }
    }

    @Test
    void animatedJ16SourcesIngestAndAuthorizeTheirExactPurpose() throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "An isolated PostgreSQL container requires Docker");
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isRegularFile(
                repository.resolve("config/development/verified-source-license-catalog.json"))) repository = repository.getParent();
        if (repository == null) throw new IllegalStateException("Media repository root is unavailable");
        var catalog = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                repository.resolve("config/development/verified-source-license-catalog.json").toString()));
        Path pack = repository.resolve("examples/media-reference-pack/j16-animated-stock-v4");
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))) {
            postgres.start();
            try (AutoCloseable installed = installIsolatedPostgres(postgres);
                 var fixture = new Fixture(tempDir.resolve("animated"), "", TENANT, "workspace-a", catalog, true)) {
                for (String name : List.of("source.mp4", "stock-speech.wav")) {
                    byte[] bytes = Files.readAllBytes(pack.resolve(name));
                    var artifact = fixture.upload(bytes, "workspace-a", name,
                            name.endsWith("mp4") ? "video/mp4" : "audio/wav");
                    fixture.ingestion().registerCompletedUpload(artifact);
                    fixture.ingestion().registerCompletedUpload(artifact);
                    assertThat(fixture.authority.listForVersion(TENANT, artifact.artifactId(), artifact.versionId())).hasSize(1);
                    var request = new ResolutionRequest(TENANT, artifact.artifactId(), artifact.versionId(), artifact.sha256(),
                            Scope.PROCESSING, MediaDevDubVideoRuntime.ANIMATE_PURPOSE);
                    assertThat(fixture.authority.resolve(request).verdict()).isEqualTo(Verdict.ADMITTED);
                    var denied = new ResolutionRequest(TENANT, artifact.artifactId(), artifact.versionId(), artifact.sha256(),
                            Scope.PROCESSING, "unapproved.operation");
                    assertThat(fixture.authority.resolve(denied).verdict()).isNotEqualTo(Verdict.ADMITTED);
                }
            }
        }
    }

    @Test
    void generatedRecorderNarrationRegistersExactStockAudioWithoutHumanConsent() throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "An isolated PostgreSQL container requires Docker");
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isRegularFile(
                repository.resolve("config/development/verified-source-license-catalog.json"))) {
            repository = repository.getParent();
        }
        if (repository == null) throw new IllegalStateException("Media repository root is unavailable");
        var catalog = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                repository.resolve("config/development/verified-source-license-catalog.json").toString()));
        catalog.verifyEvidence(repository);
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse("postgres:16-alpine"))) {
            postgres.start();
            try (AutoCloseable installed = installIsolatedPostgres(postgres);
                 var policy = new AllowFixturePolicy();
                 var sourceAuthority = new PostgresqlMediaSourceAuthorizationAuthority(policy, "policy-v1");
                 var fixture = new Fixture(tempDir.resolve("stock-narration"), "", TENANT,
                         "workspace-a", catalog, true)) {
                var owner = new AuthenticatedPrincipal(TENANT, UPLOADER, TEST_CLOCK.instant());
                String purpose = MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE;
                for (var source : Map.of(
                        "j18", "examples/media-reference-pack/j18-generated-creative-v1/stock-narration.wav",
                        "j06", "examples/media-reference-pack/j06-generated-grounded-v1/sources/narration.wav").entrySet()) {
                    byte[] bytes = Files.readAllBytes(repository.resolve(source.getValue()));
                    var audio = fixture.upload(bytes, "workspace-a", source.getKey() + ".wav", "audio/wav");
                    fixture.ingestion().registerCompletedUpload(audio);
                    var records = fixture.authority.listForVersion(TENANT, audio.artifactId(), audio.versionId());
                    assertThat(records).hasSize(1);
                    assertThat(records.getFirst().attestation().origin()).isEqualTo(AttestationOrigin.VERIFIED_LICENSE);
                    assertThat(MediaRecorderStockNarration.verified(records.getFirst(), owner, audio,
                            purpose, TEST_CLOCK.instant())).isTrue();
                    assertThat(fixture.authority.resolve(new ResolutionRequest(TENANT, audio.artifactId(),
                            audio.versionId(), audio.sha256(), Scope.PROCESSING, purpose)).verdict())
                            .isEqualTo(Verdict.ADMITTED);
                    var request = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER,
                            audio.artifactId(), new ArtifactVersion("sha256:" + audio.sha256()), audio.sha256(),
                            MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION, purpose,
                            "local-ffmpeg-composite", "fixture-v1", ProcessingBoundary.LOCAL,
                            "local", ProviderDataRetention.NONE, audio.versionId());
                    var decision = sourceAuthority.resolve(request, owner);
                    assertThat(decision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                    assertThat(sourceAuthority.revalidate(request, decision.evidence(), owner).status())
                            .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                    bytes[bytes.length - 1] ^= 1;
                    var changed = fixture.upload(bytes, "workspace-a", source.getKey() + "-changed.wav", "audio/wav");
                    fixture.ingestion().registerCompletedUpload(changed);
                    assertThat(fixture.authority.listForVersion(TENANT, changed.artifactId(), changed.versionId())).isEmpty();
                }
            }
        }
    }

    private void verifyOpenImagesRegistration(PostgresqlMediaSourceAuthorizationAuthority sourceAuthority)
            throws Exception {
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isRegularFile(
                repository.resolve("config/development/verified-source-license-catalog.json"))) {
            repository = repository.getParent();
        }
        if (repository == null) throw new IllegalStateException("Media repository root is unavailable");
        var catalog = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                repository.resolve("config/development/verified-source-license-catalog.json").toString()));
        catalog.verifyEvidence(repository);
        Path pack = repository.resolve("examples/media-reference-pack/open-images-vision-pilot-v1");
        String purpose = MediaSourceAuthorizationContracts.VISION_ANALYSIS_PURPOSE;
        try (Fixture fixture = new Fixture(tempDir.resolve("open-images"), "", TENANT, "workspace-a", catalog, true)) {
            var ingestion = fixture.ingestion();
            for (String imageId : List.of("00a36f96e31731c4", "02d3d8579d152a67", "06070528d72660ea")) {
                byte[] bytes = Files.readAllBytes(pack.resolve(imageId + ".jpg"));
                var entry = catalog.entry("open-images-vision-" + imageId);
                MediaArtifact artifact = fixture.upload(bytes, "workspace-a", imageId + ".jpg", "image/jpeg");
                ingestion.registerCompletedUpload(artifact);
                ingestion.registerCompletedUpload(artifact);
                var records = fixture.authority.listForVersion(TENANT, artifact.artifactId(), artifact.versionId());
                assertThat(records).hasSize(1);
                var attestation = records.getFirst().attestation();
                var provenance = attestation.verifiedLicenseProvenance();
                assertThat(attestation.origin()).isEqualTo(AttestationOrigin.VERIFIED_LICENSE);
                assertThat(attestation.contentSha256()).isEqualTo(sha256(bytes));
                assertThat(provenance.catalogEntryId()).isEqualTo(entry.id());
                assertThat(provenance.preparedArtifactSha256()).isEqualTo(sha256(bytes));
                assertThat(provenance.requiredAttribution()).isEqualTo(entry.requiredAttribution())
                        .contains("CC BY 2.0", "CC BY 4.0", entry.sourceOwner());
                assertThat(provenance.allowedProcessingPurposes()).containsExactly(purpose);

                var exact = new ResolutionRequest(TENANT, artifact.artifactId(), artifact.versionId(),
                        artifact.sha256(), Scope.PROCESSING, purpose);
                assertThat(fixture.authority.resolve(exact).verdict()).isEqualTo(Verdict.ADMITTED);
                var wrongPurpose = new ResolutionRequest(TENANT, artifact.artifactId(), artifact.versionId(),
                        artifact.sha256(), Scope.PROCESSING, "vision.ask");
                assertThat(fixture.authority.resolve(wrongPurpose).verdict()).isNotEqualTo(Verdict.ADMITTED);
                var wrongDigest = new ResolutionRequest(TENANT, artifact.artifactId(), artifact.versionId(),
                        "0".repeat(64), Scope.PROCESSING, purpose);
                assertThat(fixture.authority.resolve(wrongDigest).verdict()).isNotEqualTo(Verdict.ADMITTED);
                var wrongTenant = new ResolutionRequest("tenant-other", artifact.artifactId(), artifact.versionId(),
                        artifact.sha256(), Scope.PROCESSING, purpose);
                assertThat(fixture.authority.resolve(wrongTenant).verdict()).isNotEqualTo(Verdict.ADMITTED);

                var owner = new com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                        TENANT, UPLOADER, TEST_CLOCK.instant());
                for (String requestedPurpose : List.of(purpose, "vision.ask")) {
                    var request = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER,
                            artifact.artifactId(), new ArtifactVersion("sha256:" + artifact.sha256()), artifact.sha256(),
                            "VISION", requestedPurpose, "local-florence", "fixture-v1", ProcessingBoundary.LOCAL,
                            "local", ProviderDataRetention.NONE, artifact.versionId());
                    var decision = sourceAuthority.resolve(request, owner);
                    assertThat(decision.status()).isEqualTo(requestedPurpose.equals(purpose)
                            ? MediaSourceAuthorizationContracts.Status.ALLOWED
                            : MediaSourceAuthorizationContracts.Status.DENIED);
                    if (requestedPurpose.equals(purpose)) {
                        assertThat(decision.evidence().matches(request)).isTrue();
                        assertThat(sourceAuthority.revalidate(request, decision.evidence(), owner).status())
                                .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                    }
                }
                var mismatched = new MediaSourceAuthorizationContracts.Request(TENANT, UPLOADER,
                        artifact.artifactId(), new ArtifactVersion("sha256:" + "0".repeat(64)), "0".repeat(64),
                        "VISION", purpose, "local-florence", "fixture-v1", ProcessingBoundary.LOCAL,
                        "local", ProviderDataRetention.NONE, artifact.versionId());
                assertThat(sourceAuthority.resolve(mismatched, owner).status())
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            }
            byte[] changed = Files.readAllBytes(pack.resolve("00a36f96e31731c4.jpg"));
            changed[changed.length - 1] ^= 1;
            MediaArtifact unmatched = fixture.upload(changed, "workspace-a", "changed.jpg", "image/jpeg");
            ingestion.registerCompletedUpload(unmatched);
            assertThat(fixture.authority.listForVersion(TENANT, unmatched.artifactId(), unmatched.versionId())).isEmpty();
        }
    }

    /** Installs an isolated database and suppresses S3 readiness only. No installed target is accessed. */
    private static AutoCloseable installIsolatedPostgres(PostgreSQLContainer<?> postgres) throws Exception {
        Map<String, String> environment = Map.of(
                "MEDIA_RUNTIME_ENVIRONMENT", "test",
                "MEDIA_POSTGRES_JDBC_URL", postgres.getJdbcUrl(),
                "MEDIA_POSTGRES_USER", postgres.getUsername(),
                "MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_TEST_PASSWORD",
                "MEDIA_TEST_PASSWORD", postgres.getPassword(),
                "MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver",
                "MEDIA_S3_BUCKET", "media-test-isolated",
                "MEDIA_S3_REGION", "us-east-1",
                "MEDIA_S3_ENDPOINT", "http://127.0.0.1:9");
        var install = Class.forName("com.ghatana.media.provider.aws.MediaAwsPostgresqlRuntimeState")
                .getDeclaredMethod("installForTesting", Map.class, java.util.function.UnaryOperator.class);
        install.setAccessible(true);
        java.util.function.UnaryOperator<S3Client> noS3 = client -> {
            client.close();
            return org.mockito.Mockito.mock(S3Client.class);
        };
        return (AutoCloseable) install.invoke(null, environment, noS3);
    }

    private static final class AllowFixturePolicy implements PolicyEngine {
        @Override public java.util.concurrent.CompletionStage<PolicyDecisionRecord> evaluate(PolicyEvaluationRequest r) {
            var context = new PolicyEvaluationContext(r.principalId(), r.tenantId(), r.actionClass(), r.targetType(),
                    r.targetId(), r.toolId(), r.criticality(), r.reversibility(), r.attributes(), Instant.now(),
                    r.correlationId(), r.verifiedContext());
            var decision = new PolicyDecisionRecord("policy-fixture-" + r.actionClass(), PolicyDecisionOutcome.ALLOW,
                    List.of("policy-v1:rule-allow-media"), List.of("rule-allow-media"), List.of("fixture policy"),
                    context, Instant.now(), null, "policy-v1",
                    List.of(com.ghatana.governance.PolicyReasonCode.POLICY_ALLOWED));
            return java.util.concurrent.CompletableFuture.completedFuture(decision);
        }
        @Override public java.util.concurrent.CompletionStage<Boolean> policyExists(String id) {
            return java.util.concurrent.CompletableFuture.completedFuture(true);
        }
        @Override public java.util.concurrent.CompletionStage<Boolean> policyExists(String id, String version) {
            return policyExists(id);
        }
        @Override public boolean isOpen() { return true; }
        @Override public PolicyEngineLifecycle.State lifecycleState() { return PolicyEngineLifecycle.State.OPEN; }
        @Override public long inFlightEvaluations() { return 0; }
        @Override public PolicyEngineLifecycle.Result drain(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.DRAINED, 0);
        }
        @Override public PolicyEngineLifecycle.Result close(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.CLOSED, 0);
        }
        @Override public void close() { }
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
        private final PostgresqlMediaRightsAttestationStore durableStore;

        Fixture(Path root, String digest, String catalogTenant, String catalogWorkspace) throws Exception {
            this(root, digest, catalogTenant, catalogWorkspace, null);
        }

        Fixture(Path root, String digest, String catalogTenant, String catalogWorkspace,
                MediaDevVerifiedLicenseCatalog override) throws Exception {
            this(root, digest, catalogTenant, catalogWorkspace, override, false);
        }

        Fixture(Path root, String digest, String catalogTenant, String catalogWorkspace,
                MediaDevVerifiedLicenseCatalog override, boolean durable) throws Exception {
            Files.createDirectories(root);
            Path catalogPath = root.resolve("catalog.json");
            if (override == null) {
                Files.writeString(catalogPath, catalogJson(digest, catalogTenant, catalogWorkspace));
                catalog = MediaDevVerifiedLicenseCatalog.load(
                        Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogPath.toString()));
            } else {
                catalog = override;
            }
            durableStore = durable ? new PostgresqlMediaRightsAttestationStore() : null;
            authority = new MediaRightsConsentAuthority(durable ? durableStore : store, TEST_CLOCK);
            var config = new MediaRuntimeConfig(true, "local", 8093, 1_048_576, 1_048_576, 1_048_576,
                    Duration.ofSeconds(2), 1, "", "", true, false, root);
            runtime = new MediaRuntime(config, new LocalMediaRuntimeSupport.FileArtifactStore(root),
                    new LocalMediaRuntimeSupport.JobStore(), new LocalMediaRuntimeSupport.StreamStore(), null,
                    MediaSemanticRedactionRuntime.disabled(config.jobTimeout()), MediaLifecyclePublisher.disabled(),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticProcessor()),
                    List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), null, null,
                    TEST_CLOCK, authority);
        }

        MediaArtifact upload(byte[] bytes, String workspaceId) {
            return upload(bytes, workspaceId, "source.wav", "audio/wav");
        }

        MediaArtifact upload(byte[] bytes, String workspaceId, String fileName, String contentType) {
            var authenticated = new AuthenticatedPrincipal(TENANT, UPLOADER, TEST_CLOCK.instant());
            UploadRequest request = new UploadRequest(TENANT, UPLOADER, fileName, contentType, bytes.length,
                    sha256(bytes), "PUBLIC", Duration.ofDays(2), Map.of());
            var session = runtime.beginUpload(request, "catalog-ingestion-" + workspaceId + "-" + sha256(bytes),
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

        @Override public void close() {
            runtime.close();
            if (durableStore != null) durableStore.close();
        }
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
