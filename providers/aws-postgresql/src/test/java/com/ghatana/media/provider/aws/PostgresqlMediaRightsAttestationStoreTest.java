package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaRightsConsentAuthority.AttestRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ConfirmResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Confirmation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.ResolutionRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.RevokeResult;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Reason;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Verdict;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseRegistration;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseParent;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseRegistration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

/** PostgreSQL persistence of rights/consent attestations. Principals are clearly synthetic TEST principals. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaRightsAttestationStoreTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
    @Container static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    private static final String UPLOADER = "test-principal-uploader";
    private static final String REVIEWER = "test-principal-reviewer";
    private static final String DIGEST = "c".repeat(64);
    private static final String VERSION = "av1_test_rights_version_a";
    private static final String OTHER_VERSION = "av1_test_rights_version_b";

    private static AuthenticatedPrincipal who(String tenant, String principal) {
        return new AuthenticatedPrincipal(tenant, principal, Instant.now());
    }

    private static AttestRequest delivery(String artifact) {
        return new AttestRequest(artifact, VERSION, DIGEST, StatementKind.MEDIA_RIGHTS,
                Set.of(Scope.PROCESSING, Scope.EXTERNAL_DELIVERY), "TEST basis for a synthetic fixture", "doc-artifact-1",
                null, Instant.now().plusSeconds(3600));
    }

    @Test
    void attestationsConfirmationsAndRevocationsSurviveStoreRecreationAndResolveFromDurableRecords() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            String id;
            try (PostgresqlMediaRightsAttestationStore first = new PostgresqlMediaRightsAttestationStore()) {
                MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(first, Clock.systemUTC());
                AttestationRecord attested = authority.attest(who(tenant, UPLOADER), delivery(artifact));
                id = attested.attestation().attestationId();
                assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, VERSION, DIGEST,
                        Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.DENIED);
            }
            try (PostgresqlMediaRightsAttestationStore restarted = new PostgresqlMediaRightsAttestationStore()) {
                MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(restarted, Clock.systemUTC());
                AttestationRecord read = authority.find(tenant, id).orElseThrow();
                assertThat(read.attestation().attestingPrincipalId()).isEqualTo(UPLOADER);
                assertThat(read.attestation().supportingDocumentArtifactRef()).isEqualTo("doc-artifact-1");
                assertThat(read.attestation().scopes()).containsExactlyInAnyOrder(Scope.PROCESSING, Scope.EXTERNAL_DELIVERY);
                assertThat(read.confirmation()).isNull();
                authority.confirm(who(tenant, REVIEWER), id, "TEST reviewer confirmation");
            }
            try (PostgresqlMediaRightsAttestationStore reopened = new PostgresqlMediaRightsAttestationStore()) {
                MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(reopened, Clock.systemUTC());
                AttestationRecord read = authority.find(tenant, id).orElseThrow();
                assertThat(read.confirmation().confirmingPrincipalId()).isEqualTo(REVIEWER);
                assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, VERSION, DIGEST,
                        Scope.EXTERNAL_DELIVERY)).admitted()).isTrue();
                // Another tenant and another version never see or inherit it.
                assertThat(authority.resolve(new ResolutionRequest("tenant-other", artifact, VERSION, DIGEST,
                        Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.DENIED);
                assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, OTHER_VERSION, DIGEST,
                        Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.STALE);
                assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, VERSION, "d".repeat(64),
                        Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.MISMATCH);
                authority.revoke(who(tenant, UPLOADER), id, "TEST: statement withdrawn");
            }
            try (PostgresqlMediaRightsAttestationStore finalRead = new PostgresqlMediaRightsAttestationStore()) {
                MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(finalRead, Clock.systemUTC());
                AttestationRecord read = authority.find(tenant, id).orElseThrow();
                assertThat(read.revocation().revokedByPrincipalId()).isEqualTo(UPLOADER);
                assertThat(read.revocation().reason()).isEqualTo("TEST: statement withdrawn");
                assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, VERSION, DIGEST,
                        Scope.EXTERNAL_DELIVERY)).verdict()).isEqualTo(Verdict.REVOKED);
                assertThat(authority.listForVersion(tenant, artifact, VERSION)).hasSize(1);
            }
        }
    }

    @Test
    void verifiedLicenseProvenancePersistsAndRemainsExactProcessingOnlyAcrossRestart() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            String version = "av1_verified_license_" + UUID.randomUUID().toString().replace("-", "");
            String preparedDigest = "9".repeat(64);
            var workload = new AuthenticatedPrincipal(tenant, "oidc:123456789012:license-worker",
                    Instant.now(), AssuranceSource.OIDC_VERIFIED);
            VerifiedLicenseProvenance provenance = new VerifiedLicenseProvenance(
                    "fixture-library-" + UUID.randomUUID(), "catalog-7-" + UUID.randomUUID(),
                    "artifact-owner-principal", "workspace-" + UUID.randomUUID(), "Fixture Source Owner",
                    "Fixture Publisher", "CC-BY-3.0", "3.0", "https://example.test/asset.zip",
                    "a".repeat(64), Set.of("b".repeat(64), "c".repeat(64)), "d".repeat(64), preparedDigest,
                    "evidence:fixture/license-and-modification-record", "e".repeat(64),
                    "repo:fixture/preparation-manifest.json", "f".repeat(64),
                    "Attribution: Fixture Publisher; modifications: normalized audio excerpts",
                    Set.of("audio.restore", "audio.master"));
            VerifiedLicenseRegistration registration = new VerifiedLicenseRegistration(
                    artifact, version, preparedDigest, Instant.now().plusSeconds(3600), provenance);
            String id;
            try (PostgresqlMediaRightsAttestationStore first = new PostgresqlMediaRightsAttestationStore()) {
                var result = new MediaRightsConsentAuthority(first, Clock.systemUTC())
                        .registerVerifiedLicense(workload, registration);
                id = result.record().attestation().attestationId();
                assertThat(result.replayed()).isFalse();
            }
            try (PostgresqlMediaRightsAttestationStore reopened = new PostgresqlMediaRightsAttestationStore()) {
                MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(reopened, Clock.systemUTC());
                var record = authority.find(tenant, id).orElseThrow();
                assertThat(record.attestation().origin()).isEqualTo(AttestationOrigin.VERIFIED_LICENSE);
                assertThat(record.attestation().attestingPrincipalId()).isEqualTo(workload.principalId());
                assertThat(record.attestation().verifiedLicenseProvenance()).isEqualTo(provenance);
                assertThat(record.attestation().scopes()).containsExactly(Scope.PROCESSING);
                assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, version, preparedDigest,
                        Scope.PROCESSING, "audio.restore")).verdict()).isEqualTo(Verdict.ADMITTED);
                assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, version, preparedDigest,
                        Scope.EXTERNAL_DELIVERY)).reasons()).containsExactly(Reason.SCOPE_NOT_COVERED);
                var replay = authority.registerVerifiedLicense(workload, registration);
                assertThat(replay.replayed()).isTrue();
                assertThat(replay.record().attestation().attestationId()).isEqualTo(id);
                authority.revoke(workload, id, "TEST: verified source license withdrawn");
            }
            try (PostgresqlMediaRightsAttestationStore finalRead = new PostgresqlMediaRightsAttestationStore()) {
                assertThat(new MediaRightsConsentAuthority(finalRead, Clock.systemUTC()).resolve(
                        new ResolutionRequest(tenant, artifact, version, preparedDigest, Scope.PROCESSING,
                                "audio.restore")).verdict())
                        .isEqualTo(Verdict.REVOKED);
            }
        }
    }

    @Test
    void derivedLicenseProvenancePersistsAndTransactionChecksExactOutputAndLiveParent() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-derived-" + UUID.randomUUID();
            String sourceArtifact = "source-" + UUID.randomUUID();
            String sourceVersion = "av1_derived_source_" + UUID.randomUUID().toString().replace("-", "");
            String sourceDigest = "a".repeat(64);
            String outputArtifact = "output-" + UUID.randomUUID();
            String outputVersion = "av1_derived_output_" + UUID.randomUUID().toString().replace("-", "");
            String outputDigest = "b".repeat(64);
            Instant parentExpiry = Instant.now().plusSeconds(3600);
            Instant outputExpiry = Instant.now().plusSeconds(1800);
            String issuer = "https://issuer.example.test/realm";
            String subject = "derived-test-worker";
            AuthenticatedPrincipal workload = new AuthenticatedPrincipal(tenant,
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject),
                    Instant.now(), AssuranceSource.OIDC_VERIFIED);
            VerifiedLicenseProvenance sourceLicense = new VerifiedLicenseProvenance("fixture-derived", "v1",
                    "source-owner", "workspace-derived", "Fixture Source Owner", "Fixture Publisher",
                    "CC-BY-3.0", "3.0", "https://example.test/derived-source", "c".repeat(64),
                    Set.of("d".repeat(64)), "", sourceDigest, "evidence:derived/source", "f".repeat(64),
                    "Attribution: Fixture Publisher; modifications must be disclosed",
                    Set.of("video.optimize", "audio.restore"));
            String params = "{}";
            String paramsSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
            String parentId;
            String derivedId;
            DerivedLicenseProvenance derivedProvenance;
            String nestedChildId;
            String nestedSiblingId;
            String nestedChildArtifact = "nested-child-" + UUID.randomUUID();
            String nestedChildVersion = "av1_nested_child_" + UUID.randomUUID().toString().replace("-", "");
            String nestedChildDigest = "3".repeat(64);
            String nestedSiblingArtifact = "nested-sibling-" + UUID.randomUUID();
            String nestedSiblingVersion = "av1_nested_sibling_" + UUID.randomUUID().toString().replace("-", "");
            String nestedSiblingDigest = "4".repeat(64);
            Instant nestedExpiry = outputExpiry.minusSeconds(300);
            DerivedLicenseProvenance nestedChildProvenance;
            DerivedLicenseProvenance nestedSiblingProvenance;
            try (PostgresqlMediaRightsAttestationStore first = new PostgresqlMediaRightsAttestationStore()) {
                MediaRightsConsentAuthority authority = MediaRightsConsentAuthority.withDerivedLicenseRegistrar(
                        first, Clock.systemUTC(), issuer, subject);
                var source = authority.registerVerifiedLicense(workload, new VerifiedLicenseRegistration(
                        sourceArtifact, sourceVersion, sourceDigest, parentExpiry, sourceLicense)).record().attestation();
                parentId = source.attestationId();
                DerivedLicenseParent parent = new DerivedLicenseParent(parentId, sourceArtifact, sourceVersion,
                        sourceDigest, source.expiresAt(), sourceLicense);
                derivedProvenance = new DerivedLicenseProvenance(outputDigest, List.of(parent), "video.optimize",
                        "TEST_MIN_BYTES_AT_QUALITY", "ffmpeg/libx264", "fixture-version", params,
                        "sha256:" + paramsSha, paramsSha, sourceLicense.requiredAttribution(),
                        Set.of("video.optimize"));
                var registration = new DerivedLicenseRegistration(outputArtifact, outputVersion, outputDigest,
                        outputExpiry, derivedProvenance);
                var derivedAttestation = authority.registerDerivedLicense(workload, registration).record()
                        .attestation();
                derivedId = derivedAttestation.attestationId();
                DerivedLicenseParent derivedParent = DerivedLicenseParent.derivedLicense(derivedId, outputArtifact,
                        outputVersion, outputDigest, derivedAttestation.expiresAt(), derivedProvenance);
                nestedChildProvenance = new DerivedLicenseProvenance(nestedChildDigest, List.of(derivedParent),
                        "video.optimize", "TEST_SECOND_PASS", "ffmpeg/libx264", "fixture-version", params,
                        "sha256:" + paramsSha, paramsSha, sourceLicense.requiredAttribution(),
                        Set.of("video.optimize"));
                nestedSiblingProvenance = new DerivedLicenseProvenance(nestedSiblingDigest, List.of(derivedParent),
                        "video.optimize", "TEST_SECOND_PASS", "ffmpeg/libx264", "fixture-version", params,
                        "sha256:" + paramsSha, paramsSha, sourceLicense.requiredAttribution(),
                        Set.of("video.optimize"));
                nestedChildId = authority.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                        nestedChildArtifact, nestedChildVersion, nestedChildDigest, nestedExpiry,
                        nestedChildProvenance)).record().attestation().attestationId();
                nestedSiblingId = authority.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                        nestedSiblingArtifact, nestedSiblingVersion, nestedSiblingDigest, nestedExpiry,
                        nestedSiblingProvenance)).record().attestation().attestationId();
            }
            try (PostgresqlMediaRightsAttestationStore reopened = new PostgresqlMediaRightsAttestationStore()) {
                MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(reopened, Clock.systemUTC());
                var persisted = authority.find(tenant, derivedId).orElseThrow();
                assertThat(persisted.attestation().origin()).isEqualTo(AttestationOrigin.DERIVED_LICENSE);
                assertThat(persisted.attestation().derivedLicenseProvenance()).isEqualTo(derivedProvenance);
                assertThat(persisted.attestation().derivedLicenseProvenance().parents()).singleElement()
                        .satisfies(parent -> assertThat(parent.attestationId()).isEqualTo(parentId));
                ResolutionRequest exactOutput = new ResolutionRequest(tenant, outputArtifact, outputVersion,
                        outputDigest, Scope.PROCESSING, "video.optimize");
                assertThat(authority.resolve(exactOutput).verdict()).isEqualTo(Verdict.ADMITTED);
                var nestedChild = authority.find(tenant, nestedChildId).orElseThrow();
                assertThat(nestedChild.attestation().derivedLicenseProvenance()).isEqualTo(nestedChildProvenance);
                assertThat(nestedChild.attestation().derivedLicenseProvenance().parents()).singleElement()
                        .satisfies(parent -> {
                            assertThat(parent.origin()).isEqualTo(AttestationOrigin.DERIVED_LICENSE);
                            assertThat(parent.attestationId()).isEqualTo(derivedId);
                            assertThat(parent.parentProvenanceSha256()).isEqualTo(derivedProvenance.bindingSha256());
                        });
                ResolutionRequest exactNestedChild = new ResolutionRequest(tenant, nestedChildArtifact,
                        nestedChildVersion, nestedChildDigest, Scope.PROCESSING, "video.optimize");
                ResolutionRequest exactNestedSibling = new ResolutionRequest(tenant, nestedSiblingArtifact,
                        nestedSiblingVersion, nestedSiblingDigest, Scope.PROCESSING, "video.optimize");
                assertThat(authority.resolve(exactNestedChild).verdict()).isEqualTo(Verdict.ADMITTED);
                assertThat(authority.resolve(exactNestedSibling).verdict()).isEqualTo(Verdict.ADMITTED);
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword())) {
                    connection.setAutoCommit(false);
                    assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection, exactOutput,
                            List.of(derivedId), outputExpiry.toEpochMilli())).isTrue();
                    connection.rollback();
                    assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection,
                            exactNestedChild, List.of(nestedChildId), nestedExpiry.toEpochMilli())).isTrue();
                    connection.rollback();
                    ResolutionRequest wrongDigest = new ResolutionRequest(tenant, outputArtifact, outputVersion,
                            "9".repeat(64), Scope.PROCESSING, "video.optimize");
                    assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection, wrongDigest,
                            List.of(derivedId), outputExpiry.toEpochMilli())).isFalse();
                    connection.rollback();
                }
                authority.revoke(workload, nestedChildId, "TEST: second-hop child grant withdrawn");
                assertThat(authority.resolve(exactNestedChild).verdict()).isEqualTo(Verdict.REVOKED);
                authority.revoke(workload, derivedId, "TEST: first-hop derived grant withdrawn");
                assertThat(authority.resolve(exactNestedSibling).verdict()).isEqualTo(Verdict.REVOKED);
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword())) {
                    connection.setAutoCommit(false);
                    assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection,
                            exactNestedSibling, List.of(nestedSiblingId), nestedExpiry.toEpochMilli())).isFalse();
                    connection.rollback();
                }
                authority.revoke(workload, parentId, "TEST: derived parent grant withdrawn");
                assertThat(authority.resolve(exactOutput).verdict()).isEqualTo(Verdict.REVOKED);
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword())) {
                    connection.setAutoCommit(false);
                    assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection, exactOutput,
                            List.of(derivedId), outputExpiry.toEpochMilli())).isFalse();
                    connection.rollback();
                }
            }
        }
    }

    @Test
    void publicationTransactionBoundsDerivedLineageDepthAndRejectsCycles() throws Exception {
        try (Fixture fixture = openFixture();
             PostgresqlMediaRightsAttestationStore store = new PostgresqlMediaRightsAttestationStore()) {
            String tenant = "tenant-derived-bounds-" + UUID.randomUUID();
            String issuer = "https://issuer.example.test/realm";
            String subject = "derived-bounds-worker";
            var workload = new AuthenticatedPrincipal(tenant,
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.oidcPrincipalId(issuer, subject),
                    Instant.now(), AssuranceSource.OIDC_VERIFIED);
            Instant sourceExpiry = Instant.now().plusSeconds(3600);
            String sourceArtifact = "source-bounds-" + UUID.randomUUID();
            String sourceVersion = "av1_source_bounds_" + UUID.randomUUID().toString().replace("-", "");
            String sourceDigest = "a".repeat(64);
            var sourceLicense = new VerifiedLicenseProvenance("fixture-bounds", "v1", "source-owner",
                    "workspace-bounds", "Fixture Source Owner", "Fixture Publisher", "CC-BY-3.0", "3.0",
                    "https://example.test/bounds", "b".repeat(64), Set.of("c".repeat(64)), "", sourceDigest,
                    "evidence:fixture/bounds", "d".repeat(64), "Attribution: Fixture Publisher",
                    Set.of("video.optimize"));
            String paramsSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
            MediaRightsConsentAuthority authority = MediaRightsConsentAuthority.withDerivedLicenseRegistrar(
                    store, Clock.systemUTC(), issuer, subject);
            Attestation current = authority.registerVerifiedLicense(workload, new VerifiedLicenseRegistration(
                    sourceArtifact, sourceVersion, sourceDigest, sourceExpiry, sourceLicense)).record().attestation();
            for (int level = 1; level <= 8; level++) {
                DerivedLicenseParent parent = current.origin() == AttestationOrigin.DERIVED_LICENSE
                        ? DerivedLicenseParent.derivedLicense(current.attestationId(), current.artifactId(),
                                current.artifactVersion(), current.contentSha256(), current.expiresAt(),
                                current.derivedLicenseProvenance())
                        : new DerivedLicenseParent(current.attestationId(), current.artifactId(),
                                current.artifactVersion(), current.contentSha256(), current.expiresAt(),
                                current.verifiedLicenseProvenance());
                String digest = String.format("%064x", level + 100);
                var provenance = new DerivedLicenseProvenance(digest, List.of(parent), "video.optimize",
                        "TEST_PG_DEPTH_" + level, "ffmpeg/libx264", "fixture-version", "{}",
                        "sha256:" + paramsSha, paramsSha, sourceLicense.requiredAttribution(),
                        Set.of("video.optimize"));
                current = authority.registerDerivedLicense(workload, new DerivedLicenseRegistration(
                        "artifact-pg-depth-" + level, "av1_pg_depth_" + level, digest,
                        sourceExpiry.minusSeconds(level * 60L), provenance)).record().attestation();
            }

            ResolutionRequest deepest = new ResolutionRequest(tenant, current.artifactId(),
                    current.artifactVersion(), current.contentSha256(), Scope.PROCESSING, "video.optimize");
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword())) {
                connection.setAutoCommit(false);
                assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection, deepest,
                        List.of(current.attestationId()), current.expiresAt().toEpochMilli())).isTrue();
                connection.rollback();

                DerivedLicenseParent deepParent = DerivedLicenseParent.derivedLicense(current.attestationId(),
                        current.artifactId(), current.artifactVersion(), current.contentSha256(), current.expiresAt(),
                        current.derivedLicenseProvenance());
                String tooDeepDigest = "e".repeat(64);
                var tooDeepProvenance = new DerivedLicenseProvenance(tooDeepDigest, List.of(deepParent),
                        "video.optimize", "TEST_PG_DEPTH_9", "ffmpeg/libx264", "fixture-version", "{}",
                        "sha256:" + paramsSha, paramsSha, sourceLicense.requiredAttribution(),
                        Set.of("video.optimize"));
                String tooDeepId = "att-derived-over-depth-" + UUID.randomUUID();
                String tooDeepArtifact = "artifact-pg-over-depth-" + UUID.randomUUID();
                String tooDeepVersion = "av1_pg_over_depth_" + UUID.randomUUID().toString().replace("-", "");
                Instant tooDeepExpiry = current.expiresAt().minusSeconds(60);
                store.append(new Attestation(tenant, tooDeepId, tooDeepArtifact, tooDeepVersion, tooDeepDigest,
                        workload.principalId(), Instant.now(), StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING),
                        "TEST synthetic over-depth record", "", "", tooDeepExpiry, AttestationOrigin.DERIVED_LICENSE,
                        null, tooDeepProvenance));
                ResolutionRequest overDepth = new ResolutionRequest(tenant, tooDeepArtifact, tooDeepVersion,
                        tooDeepDigest, Scope.PROCESSING, "video.optimize");
                assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection, overDepth,
                        List.of(tooDeepId), tooDeepExpiry.toEpochMilli())).isFalse();
                connection.rollback();

                String cycleId = "att-derived-cycle-" + UUID.randomUUID();
                String cycleArtifact = "artifact-pg-cycle-" + UUID.randomUUID();
                String cycleVersion = "av1_pg_cycle_" + UUID.randomUUID().toString().replace("-", "");
                String cycleDigest = "f".repeat(64);
                Instant cycleExpiry = sourceExpiry.minusSeconds(60);
                DerivedLicenseParent cycleRef = new DerivedLicenseParent(cycleId, cycleArtifact, cycleVersion,
                        cycleDigest, AttestationOrigin.DERIVED_LICENSE, cycleExpiry, "9".repeat(64),
                        sourceLicense.requiredAttribution(), Set.of("video.optimize"), null);
                var cycleProvenance = new DerivedLicenseProvenance(cycleDigest, List.of(cycleRef),
                        "video.optimize", "TEST_PG_CYCLE", "ffmpeg/libx264", "fixture-version", "{}",
                        "sha256:" + paramsSha, paramsSha, sourceLicense.requiredAttribution(),
                        Set.of("video.optimize"));
                store.append(new Attestation(tenant, cycleId, cycleArtifact, cycleVersion, cycleDigest,
                        workload.principalId(), Instant.now(), StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING),
                        "TEST synthetic cyclic record", "", "", cycleExpiry, AttestationOrigin.DERIVED_LICENSE,
                        null, cycleProvenance));
                ResolutionRequest cycle = new ResolutionRequest(tenant, cycleArtifact, cycleVersion,
                        cycleDigest, Scope.PROCESSING, "video.optimize");
                assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection, cycle,
                        List.of(cycleId), cycleExpiry.toEpochMilli())).isFalse();
                connection.rollback();
            }
        }
    }

    @Test
    void publicationTransactionRechecksVerifiedLicensePurposeButKeepsHumanProcessingDeclarations() throws Exception {
        try (Fixture fixture = openFixture();
             PostgresqlMediaRightsAttestationStore store = new PostgresqlMediaRightsAttestationStore()) {
            String tenant = "tenant-" + UUID.randomUUID();
            String licenseArtifact = "artifact-" + UUID.randomUUID();
            String licenseVersion = "av1_license_tx_" + UUID.randomUUID().toString().replace("-", "");
            String preparedDigest = "8".repeat(64);
            Instant sourceExpiresAt = Instant.now().plusSeconds(3_600);
            var workload = new AuthenticatedPrincipal(tenant, "oidc:123456789012:license-worker",
                    Instant.now(), AssuranceSource.OIDC_VERIFIED);
            var provenance = new VerifiedLicenseProvenance("fixture-library", "catalog-tx-v1",
                    "artifact-owner", "workspace-" + UUID.randomUUID(), "Fixture Source Owner", "Fixture Publisher",
                    "CC-BY-3.0", "3.0", "https://example.test/asset.zip", "a".repeat(64),
                    Set.of("b".repeat(64)), "", preparedDigest, "evidence:fixture/license", "c".repeat(64),
                    "Attribution: Fixture Publisher", Set.of("audio.restore"));
            var authority = new MediaRightsConsentAuthority(store, Clock.systemUTC());
            var registeredLicense = authority.registerVerifiedLicense(workload,
                    new VerifiedLicenseRegistration(licenseArtifact, licenseVersion, preparedDigest,
                            sourceExpiresAt, provenance));
            String humanArtifact = "artifact-" + UUID.randomUUID();
            var human = authority.attest(who(tenant, UPLOADER), new AttestRequest(humanArtifact, VERSION, DIGEST,
                    StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "TEST human processing declaration",
                    null, null, sourceExpiresAt));

            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword())) {
                connection.setAutoCommit(false);
                assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection,
                        new ResolutionRequest(tenant, licenseArtifact, licenseVersion, preparedDigest,
                                Scope.PROCESSING, "audio.restore"),
                        List.of(registeredLicense.record().attestation().attestationId()),
                        sourceExpiresAt.toEpochMilli())).isTrue();
                connection.rollback();

                assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection,
                        new ResolutionRequest(tenant, licenseArtifact, licenseVersion, preparedDigest,
                                Scope.PROCESSING, "audio.master"),
                        List.of(registeredLicense.record().attestation().attestationId()),
                        sourceExpiresAt.toEpochMilli())).isFalse();
                connection.rollback();

                assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection,
                        new ResolutionRequest(tenant, licenseArtifact, licenseVersion, preparedDigest,
                                Scope.PROCESSING),
                        List.of(registeredLicense.record().attestation().attestationId()),
                        sourceExpiresAt.toEpochMilli())).isFalse();
                connection.rollback();

                assertThat(PostgresqlMediaRightsAttestationStore.allAdmitInTransaction(connection,
                        new ResolutionRequest(tenant, humanArtifact, VERSION, DIGEST, Scope.PROCESSING),
                        List.of(human.attestation().attestationId()), sourceExpiresAt.toEpochMilli())).isTrue();
                connection.rollback();
            }
        }
    }

    @Test
    void schemaRefusesSelfConfirmationDuplicateEventsAndInconsistentVersionDigest() throws Exception {
        try (Fixture fixture = openFixture();
             PostgresqlMediaRightsAttestationStore store = new PostgresqlMediaRightsAttestationStore()) {
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(store, Clock.systemUTC());
            String id = authority.attest(who(tenant, UPLOADER), delivery(artifact)).attestation().attestationId();

            Confirmation self = new Confirmation(UPLOADER, Instant.now(), "self");
            assertThat(store.confirm(tenant, id, self)).isEqualTo(ConfirmResult.SELF_CONFIRMATION);
            assertThat(store.confirm(tenant, "missing", self)).isEqualTo(ConfirmResult.NOT_FOUND);
            // Direct SQL cannot bypass the second-person rule either.
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
                 var insert = connection.prepareStatement("""
                         INSERT INTO media_rights_attestation_events
                           (tenant_id,attestation_id,event_kind,principal_id,attesting_principal_id,occurred_at,detail)
                         VALUES (?,?,'CONFIRMED',?,?,CURRENT_TIMESTAMP,'')""")) {
                insert.setString(1, tenant); insert.setString(2, id);
                insert.setString(3, UPLOADER); insert.setString(4, UPLOADER);
                assertThatThrownBy(insert::executeUpdate).hasMessageContaining("media_rights_event_self_confirmation_check");
            }
            Confirmation other = new Confirmation(REVIEWER, Instant.now(), "ok");
            assertThat(store.confirm(tenant, id, other)).isEqualTo(ConfirmResult.CONFIRMED);
            assertThat(store.confirm(tenant, id, new Confirmation("test-principal-third", Instant.now(), ""))).isEqualTo(
                    ConfirmResult.ALREADY_CONFIRMED);
            assertThat(store.revoke(tenant, id, new Revocation(REVIEWER, Instant.now(), "TEST reason")))
                    .isEqualTo(RevokeResult.REVOKED);
            assertThat(store.revoke(tenant, id, new Revocation(UPLOADER, Instant.now(), "TEST again")))
                    .isEqualTo(RevokeResult.ALREADY_REVOKED);
            assertThat(store.revoke(tenant, "missing", new Revocation(UPLOADER, Instant.now(), "x")))
                    .isEqualTo(RevokeResult.NOT_FOUND);
            assertThatThrownBy(() -> store.append(store.find(tenant, id).orElseThrow().attestation()))
                    .isInstanceOf(IllegalStateException.class);
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
                 var bad = connection.prepareStatement("""
                         INSERT INTO media_rights_attestations
                           (tenant_id,attestation_id,artifact_id,artifact_version,content_sha256,attesting_principal_id,
                            attested_at,statement_kind,scopes_csv,basis)
                         VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP,'MEDIA_RIGHTS','PROCESSING','basis')""")) {
                bad.setString(1, tenant); bad.setString(2, "bad-version");
                bad.setString(3, artifact); bad.setString(4, "sha256:" + "e".repeat(64));
                bad.setString(5, DIGEST); bad.setString(6, UPLOADER);
                assertThatThrownBy(bad::executeUpdate).hasMessageContaining("media_rights_attestation_version_identity_check");
            }

            int invalidIndex = 0;
            for (String invalidVersion : new String[] {
                    "", String.valueOf((char) 0x2003), "é".repeat(65),
                    "version" + (char) 1 + "control", "f".repeat(64),
                    "sha256:" + "e".repeat(64)}) {
                String invalidId = "invalid-version-" + invalidIndex++;
                assertThatThrownBy(() -> insertCanonicalAttestation(tenant, artifact, invalidId, invalidVersion))
                        .hasMessageContaining("media_rights_attestation_version_identity_check");
            }

            // The legacy prefix is not reserved wholesale: only the exact historical digest-token form is excluded.
            String prefixedOpaqueId = "sha256:owner-issued-version";
            insertCanonicalAttestation(tenant, artifact, "opaque-prefixed-version", prefixedOpaqueId);
            assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, prefixedOpaqueId, DIGEST,
                    Scope.PROCESSING)).verdict()).isEqualTo(Verdict.ADMITTED);
            String nonblankUnicodeId = "av1_雪";
            insertCanonicalAttestation(tenant, artifact, "opaque-unicode-version", nonblankUnicodeId);
            assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, nonblankUnicodeId, DIGEST,
                    Scope.PROCESSING)).verdict()).isEqualTo(Verdict.ADMITTED);
        }
    }

    @Test
    void schemaRejectsUnboundOrOverbroadVerifiedLicenseRows() throws Exception {
        try (Fixture fixture = openFixture();
             var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                     POSTGRES.getPassword())) {
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            try (var invalidProvenance = connection.prepareStatement("""
                    INSERT INTO media_rights_attestations
                      (tenant_id,attestation_id,artifact_id,artifact_version_id,content_sha256,attesting_principal_id,
                       attested_at,statement_kind,scopes_csv,basis,attestation_origin)
                    VALUES (?,?,?,? ,?,'oidc:123456789012:license-worker',CURRENT_TIMESTAMP,
                            'MEDIA_RIGHTS','PROCESSING','catalog entry','VERIFIED_LICENSE')""")) {
                invalidProvenance.setString(1, tenant); invalidProvenance.setString(2, "missing-license-provenance");
                invalidProvenance.setString(3, artifact); invalidProvenance.setString(4, VERSION);
                invalidProvenance.setString(5, DIGEST);
                assertThatThrownBy(invalidProvenance::executeUpdate)
                        .hasMessageContaining("media_rights_attestation_license_key_check");
            }
            try (var overbroad = connection.prepareStatement("""
                    INSERT INTO media_rights_attestations
                      (tenant_id,attestation_id,artifact_id,artifact_version_id,content_sha256,attesting_principal_id,
                       attested_at,statement_kind,scopes_csv,basis,expires_at,attestation_origin,
                       license_catalog_entry_id,license_catalog_version,license_prepared_artifact_sha256)
                    VALUES (?,?,?,? ,?,'oidc:123456789012:license-worker',CURRENT_TIMESTAMP,
                            'MEDIA_RIGHTS','PROCESSING,EXTERNAL_DELIVERY','catalog entry',CURRENT_TIMESTAMP + INTERVAL '1' HOUR,
                            'VERIFIED_LICENSE','fixture-entry','v1',?)""")) {
                overbroad.setString(1, tenant); overbroad.setString(2, "overbroad-license-scopes");
                overbroad.setString(3, artifact); overbroad.setString(4, VERSION);
                overbroad.setString(5, DIGEST); overbroad.setString(6, DIGEST);
                assertThatThrownBy(overbroad::executeUpdate)
                        .hasMessageContaining("media_rights_attestation_origin_check");
            }
        }
    }

    @Test
    void v036DigestOnlyRowsRemainUnmappedAndCannotAuthorizeAnOpaqueVersion() throws Exception {
        try (Fixture fixture = openFixture();
             PostgresqlMediaRightsAttestationStore store = new PostgresqlMediaRightsAttestationStore()) {
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            String legacyId = "legacy-" + UUID.randomUUID();
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
                 var insert = connection.prepareStatement("""
                         INSERT INTO media_rights_attestations
                           (tenant_id,attestation_id,artifact_id,artifact_version,content_sha256,attesting_principal_id,
                            attested_at,statement_kind,scopes_csv,basis)
                         VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP,'MEDIA_RIGHTS','PROCESSING','legacy V036 row')""")) {
                insert.setString(1, tenant); insert.setString(2, legacyId); insert.setString(3, artifact);
                insert.setString(4, "sha256:" + DIGEST); insert.setString(5, DIGEST); insert.setString(6, UPLOADER);
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }

            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
                 var select = connection.prepareStatement("""
                         SELECT artifact_version_id FROM media_rights_attestations
                          WHERE tenant_id=? AND attestation_id=?""")) {
                select.setString(1, tenant); select.setString(2, legacyId);
                try (var row = select.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isNull();
                }
            }

            MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(store, Clock.systemUTC());
            AttestationRecord legacy = authority.find(tenant, legacyId).orElseThrow();
            assertThat(legacy.attestation().legacyDigestOnly()).isTrue();
            var resolution = authority.resolve(new ResolutionRequest(tenant, artifact, VERSION, DIGEST,
                    Scope.PROCESSING));
            assertThat(resolution.verdict()).isEqualTo(Verdict.STALE);
            assertThat(resolution.reasons()).containsExactly(Reason.OTHER_VERSION_ONLY);
            assertThat(authority.listForVersion(tenant, artifact, VERSION)).isEmpty();
        }
    }

    @Test
    void databaseRejectsUpdateDeleteTruncateAndConfirmAfterRevocation() throws Exception {
        try (Fixture fixture = openFixture();
             PostgresqlMediaRightsAttestationStore store = new PostgresqlMediaRightsAttestationStore()) {
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(store, Clock.systemUTC());
            String id = authority.attest(who(tenant, UPLOADER), delivery(artifact)).attestation().attestationId();
            assertThat(store.confirm(tenant, id, new Confirmation(REVIEWER, Instant.now(), "ok")))
                    .isEqualTo(ConfirmResult.CONFIRMED);
            // Direct SQL sessions, bypassing the store, are refused by the database itself.
            for (String sql : new String[] {
                    "UPDATE media_rights_attestations SET basis='rewritten' WHERE tenant_id=? AND attestation_id=?",
                    "DELETE FROM media_rights_attestations WHERE tenant_id=? AND attestation_id=?",
                    "UPDATE media_rights_attestation_events SET detail='rewritten' WHERE tenant_id=? AND attestation_id=?",
                    "DELETE FROM media_rights_attestation_events WHERE tenant_id=? AND attestation_id=?"}) {
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                     var statement = connection.prepareStatement(sql)) {
                    statement.setString(1, tenant);
                    statement.setString(2, id);
                    assertThatThrownBy(statement::executeUpdate)
                            .isInstanceOfSatisfying(java.sql.SQLException.class, failure -> {
                                assertThat(failure.getSQLState()).isEqualTo("23001");
                                assertThat(failure.getMessage()).contains("append-only");
                            });
                }
            }
            for (String table : new String[] {"media_rights_attestations", "media_rights_attestation_events"}) {
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                     var statement = connection.createStatement()) {
                    assertThatThrownBy(() -> statement.execute("TRUNCATE " + table + " CASCADE"))
                            .hasMessageContaining("append-only");
                }
            }
            // Nothing was altered by the refused statements.
            AttestationRecord record = store.find(tenant, id).orElseThrow();
            assertThat(record.attestation().basis()).isEqualTo("TEST basis for a synthetic fixture");
            assertThat(record.confirmation()).isNotNull();

            // Revocation is final: a revoked attestation cannot be confirmed, not even by direct SQL.
            String revoked = authority.attest(who(tenant, UPLOADER), delivery(artifact)).attestation().attestationId();
            assertThat(store.revoke(tenant, revoked, new Revocation(UPLOADER, Instant.now(), "TEST revoke")))
                    .isEqualTo(RevokeResult.REVOKED);
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
                 var insert = connection.prepareStatement("""
                         INSERT INTO media_rights_attestation_events
                           (tenant_id,attestation_id,event_kind,principal_id,attesting_principal_id,occurred_at,detail)
                         VALUES (?,?,'CONFIRMED',?,?,CURRENT_TIMESTAMP,'')""")) {
                insert.setString(1, tenant); insert.setString(2, revoked);
                insert.setString(3, REVIEWER); insert.setString(4, UPLOADER);
                assertThatThrownBy(insert::executeUpdate).hasMessageContaining("revoked and cannot be confirmed");
            }
            assertThat(store.confirm(tenant, revoked, new Confirmation(REVIEWER, Instant.now(), "late")))
                    .isEqualTo(ConfirmResult.REVOKED);
            assertThat(store.find(tenant, revoked).orElseThrow().confirmation()).isNull();
        }
    }

    @Test
    void canonicalFactoryRequiresExplicitSelectionAndReusesTheSharedDatasource() throws Exception {
        PostgresqlRightsStoreFactory factory = new PostgresqlRightsStoreFactory();
        assertThatThrownBy(() -> factory.createCanonical(Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> factory.createDevOnly(Map.of()))
                .isInstanceOf(UnsupportedOperationException.class);
        try (Fixture fixture = openFixture();
             var store = factory.createCanonical(Map.of("MEDIA_RIGHTS_AUTHORITY", "postgresql"))) {
            assertThat(store.ready()).isTrue();
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            MediaRightsConsentAuthority authority = new MediaRightsConsentAuthority(store, Clock.systemUTC());
            authority.attest(who(tenant, UPLOADER), delivery(artifact));
            assertThat(authority.resolve(new ResolutionRequest(tenant, artifact, VERSION, DIGEST, Scope.PROCESSING))
                    .verdict()).isEqualTo(Verdict.ADMITTED);
        }
    }

    @Test
    void concurrentConfirmationsRecordExactlyOneConfirmation() throws Exception {
        try (Fixture fixture = openFixture();
             PostgresqlMediaRightsAttestationStore left = new PostgresqlMediaRightsAttestationStore();
             PostgresqlMediaRightsAttestationStore right = new PostgresqlMediaRightsAttestationStore();
             ExecutorService workers = Executors.newFixedThreadPool(2)) {
            String tenant = "tenant-" + UUID.randomUUID();
            String artifact = "artifact-" + UUID.randomUUID();
            String id = new MediaRightsConsentAuthority(left, Clock.systemUTC())
                    .attest(who(tenant, UPLOADER), delivery(artifact)).attestation().attestationId();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger confirmed = new AtomicInteger();
            Future<?> a = workers.submit(() -> race(left, tenant, id, "test-principal-a", ready, start, confirmed));
            Future<?> b = workers.submit(() -> race(right, tenant, id, "test-principal-b", ready, start, confirmed));
            ready.await();
            start.countDown();
            a.get();
            b.get();
            assertThat(confirmed.get()).isEqualTo(1);
        }
    }

    private static void race(PostgresqlMediaRightsAttestationStore store, String tenant, String id, String principal,
                             CountDownLatch ready, CountDownLatch start, AtomicInteger confirmed) {
        try {
            ready.countDown();
            start.await();
            if (store.confirm(tenant, id, new Confirmation(principal, Instant.now(), "")) == ConfirmResult.CONFIRMED) {
                confirmed.incrementAndGet();
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        }
    }

    private static void insertCanonicalAttestation(String tenant, String artifact, String id, String versionId)
            throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             var insert = connection.prepareStatement("""
                     INSERT INTO media_rights_attestations
                       (tenant_id,attestation_id,artifact_id,artifact_version,artifact_version_id,content_sha256,
                        attesting_principal_id,attested_at,statement_kind,scopes_csv,basis)
                     VALUES (?,?,?,NULL,?,?,?,CURRENT_TIMESTAMP,'MEDIA_RIGHTS','PROCESSING','canonical fixture')""")) {
            insert.setString(1, tenant); insert.setString(2, id); insert.setString(3, artifact);
            insert.setString(4, versionId); insert.setString(5, DIGEST); insert.setString(6, UPLOADER);
            insert.executeUpdate();
        }
    }

    private static Fixture openFixture() throws Exception {
        String bucket = "media-rights-" + UUID.randomUUID().toString().replace("-", "");
        try (S3Client client = S3Client.builder().endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState keepAlive = MediaAwsPostgresqlRuntimeState.acquire();
        return new Fixture(installed, keepAlive);
    }

    private record Fixture(AutoCloseable installed, MediaAwsPostgresqlRuntimeState keepAlive) implements AutoCloseable {
        @Override public void close() throws Exception {
            try { keepAlive.release(); } finally { installed.close(); }
        }
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_RIGHTS_DB_PASSWORD");
        env.put("MEDIA_RIGHTS_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_RIGHTS_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_RIGHTS_SECRET");
        env.put("MEDIA_RIGHTS_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_RIGHTS_SECRET", LOCALSTACK.getSecretKey());
        return env;
    }
}
