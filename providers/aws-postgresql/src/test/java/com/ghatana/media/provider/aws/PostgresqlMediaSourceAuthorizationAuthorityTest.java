package com.ghatana.media.provider.aws;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEngineLifecycle;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.PolicyReasonCode;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationMetrics;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.RegisterRequest;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseParent;
import com.ghatana.media.runtime.MediaRightsConsentContracts.DerivedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaSourceAuthorizationAuthorityTest {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));
    @Container static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices("s3");

    private static final String DIGEST = "a".repeat(64);
    private static final String VERSION_A = "av1_same_digest_a";
    private static final String VERSION_B = "av1_same_digest_b";

    private enum EvidenceTampering {
        SOURCE_OWNER,
        SCOPE,
        POLICY_DECISION,
        POLICY_VERSION,
        HUMAN_CONSENT,
        SOURCE_CLOCK,
        VERIFIED_AT,
        EXPIRES_AT
    }

    @Test
    void sourceAndConsentReadsReuseCheckoutsWithoutHoldingOneAcrossPolicy() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-checkout-reuse", principal = "principal-a", artifact = "artifact-a";
            var actor = authenticated(tenant, principal);
            var exact = request(tenant, principal, artifact);
            fixture.administration().register(humanRegister(tenant, principal, artifact, "consent-a"), actor);
            seedConsent(fixture.state(), tenant, "consent-a", principal, "transcription", "local",
                    Instant.now().minusSeconds(10).toEpochMilli(),
                    Instant.now().plusSeconds(300).toEpochMilli(), null, true, false);

            var checkouts = new java.util.concurrent.atomic.AtomicInteger();
            var stages = new CopyOnWriteArrayList<MediaSourceAuthorizationMetrics.Stage>();
            var durations = new CopyOnWriteArrayList<Long>();
            var observer = new com.ghatana.media.runtime.MediaConnectionPoolMetrics.Observer() {
                @Override public void checkoutNanos(long nanos) { checkouts.incrementAndGet(); }
                @Override public void usageMillis(long millis) { }
                @Override public void timeout() { }
            };
            try (var binding = MediaAwsPostgresqlRuntimeState.bindExistingPoolMetrics(observer);
                 var timing = fixture.authority().bind((stage, nanos) -> {
                     stages.add(stage);
                     durations.add(nanos);
                 });
                 var failingObserver = fixture.authority().bind((stage, nanos) -> {
                     throw new IllegalStateException("observation failure");
                 })) {
                assertThat(fixture.authority().ready()).isTrue();
                assertThat(checkouts.getAndSet(0)).as("combined core and source schema probe").isOne();
                var resolved = fixture.authority().resolve(exact, actor);
                assertThat(resolved.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                assertThat(checkouts.getAndSet(0)).as("initial reads and locked issuance").isEqualTo(2);
                assertThat(stages).containsExactly(MediaSourceAuthorizationMetrics.Stage.SOURCE_READ,
                        MediaSourceAuthorizationMetrics.Stage.SOURCE_POLICY, MediaSourceAuthorizationMetrics.Stage.ISSUE);

                var revalidated = fixture.authority().revalidate(exact, resolved.evidence(), actor);
                assertThat(revalidated.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                assertThat(revalidated.evidence()).isEqualTo(resolved.evidence());
                assertThat(checkouts.get()).as("fresh reads before and after policy").isEqualTo(2);
                assertThat(stages).containsExactly(MediaSourceAuthorizationMetrics.Stage.SOURCE_READ,
                        MediaSourceAuthorizationMetrics.Stage.SOURCE_POLICY, MediaSourceAuthorizationMetrics.Stage.ISSUE,
                        MediaSourceAuthorizationMetrics.Stage.EVIDENCE_READ,
                        MediaSourceAuthorizationMetrics.Stage.SOURCE_POLICY, MediaSourceAuthorizationMetrics.Stage.EVIDENCE_READ);
                assertThat(durations).allMatch(value -> value >= 0);
            }
            fixture.authority().resolve(exact, actor);
            assertThat(stages).hasSize(6);
        }
    }

    @Test
    void concurrentIssuanceSharesSourceFenceAndRevocationStillWaits() throws Exception {
        try (Fixture fixture = openFixture(); Connection fence = fixture.state().connection()) {
            String tenant = "tenant-shared-issuance", principal = "principal-a", artifact = "artifact-a";
            var actor = authenticated(tenant, principal);
            fixture.administration().register(register(tenant, principal, artifact), actor);
            fence.setAutoCommit(false);
            try (PreparedStatement lock = fence.prepareStatement("""
                    SELECT 1 FROM media_source_records
                     WHERE tenant_id=? AND artifact_id=? AND source_version=? FOR SHARE
                    """)) {
                lock.setString(1, tenant);
                lock.setString(2, artifact);
                lock.setString(3, versionId(DIGEST));
                try (var rows = lock.executeQuery()) { assertThat(rows.next()).isTrue(); }
            }
            var workers = java.util.concurrent.Executors.newFixedThreadPool(3);
            try {
                var first = workers.submit(() -> fixture.authority().resolve(request(tenant, principal, artifact), actor));
                var second = workers.submit(() -> fixture.authority().resolve(request(tenant, principal, artifact), actor));
                var a = first.get(10, java.util.concurrent.TimeUnit.SECONDS);
                var b = second.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(a.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                assertThat(b.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                assertThat(a.evidence().rightsDecisionId()).isNotEqualTo(b.evidence().rightsDecisionId());
                var started = new java.util.concurrent.CountDownLatch(1);
                var revoke = workers.submit(() -> {
                    started.countDown();
                    return fixture.administration().revoke(tenant, artifact, versionId(DIGEST), actor, "revoke-shared-fence");
                });
                assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> revoke.get(250, java.util.concurrent.TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                fence.commit();
                assertThat(revoke.get(10, java.util.concurrent.TimeUnit.SECONDS)).isPresent();
                assertThat(fixture.authority().revalidate(request(tenant, principal, artifact), a.evidence(), actor).status())
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
            } finally {
                fence.rollback();
                workers.shutdownNow();
                assertThat(workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void registeredNonhumanSourceResolvesToAllowedEvidenceAndSurvivesRevalidation() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-reg", "principal-a", "artifact-a"),
                    authenticated("tenant-reg", "principal-a"));
            var decision = fixture.authority().resolve(request("tenant-reg", "principal-a", "artifact-a"),
                    authenticated("tenant-reg", "principal-a"));
            assertThat(decision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            var evidence = decision.evidence();
            assertThat(evidence.authorityId()).isEqualTo("postgresql-media-source-authorization");
            assertThat(evidence.sourceKind())
                    .isEqualTo(MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN);
            assertThat(evidence.humanConsentDisposition()).isEqualTo(
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT);
            assertThat(evidence.revocationEpoch()).isZero();
            assertThat(evidence.policyDecisionId()).isEqualTo("policy-decision-fixture");
            assertThat(evidence.policyVersion()).isEqualTo("policy-v1");
            assertThat(fixture.engine().lastRequest().policyVersion()).isEqualTo("policy-v1");
            assertThat(fixture.engine().lastRequest().attributes()).containsEntry("actorPrincipalId", "principal-a")
                    .containsEntry("operation", "SPEECH_TO_TEXT")
                    .containsEntry("policyTargetType", "MEDIA_SOURCE_ARTIFACT")
                    .containsEntry("policyTargetId", "artifact-a")
                    .containsEntry("sourceVersion", versionId(DIGEST))
                    .containsEntry("sourceSha256", DIGEST)
                    .containsEntry("purpose", "transcription")
                    .containsEntry("processingRegion", "local")
                    .containsEntry("providerRetention", "NONE")
                    .containsEntry("providerId", "provider-a")
                    .containsEntry("providerVersion", "v1")
                    .containsEntry("processingBoundary", "LOCAL")
                    .containsEntry("provenanceRef", "provenance://record/1")
                    .containsEntry("consentDisposition", "NOT_APPLICABLE_HUMAN_CONSENT")
                    .containsEntry("revocationEpoch", "0")
                    .doesNotContainKey("workspaceId");
            var revalidated = fixture.authority().revalidate(
                    request("tenant-reg", "principal-a", "artifact-a"), evidence,
                    authenticated("tenant-reg", "principal-a"));
            assertThat(revalidated.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(revalidated.evidence()).isEqualTo(evidence);
        }
    }

    @Test
    void derivedSourceRequiresExactOwnedArtifactAndCurrentNonhumanParents() throws Exception {
        try (Fixture fixture = openFixture(); var rights = new PostgresqlMediaRightsAttestationStore()) {
            String tenant = "tenant-derived", principal = "owner-derived", workspace = "workspace-derived";
            String registrarId = "oidc:derived-registrar", parentId = "att-license-" + "b".repeat(64);
            String derivedId = "att-derived-license-" + "c".repeat(64), outputDigest = "d".repeat(64);
            String outputVersion = "av1_derived_output_test", outputArtifact = "derived-output";
            Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS), expiry = now.plusSeconds(3600);
            Set<String> purposes = Set.of(MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE,
                    MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);
            var registrar = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(tenant, registrarId, now,
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
            var license = new VerifiedLicenseProvenance("catalog-derived", "v1", principal, workspace,
                    "publisher-owner", "publisher", "CC0-1.0", "1.0", "https://example.org/source", "b".repeat(64),
                    Set.of("c".repeat(64)), "", DIGEST, "test/license", "d".repeat(64), "", "", "", purposes);
            var pairs = MediaSourceRightsAdministration.licensedSourceUsePairs(purposes);
            Set<String> operations = pairs.stream().map(OperationPurposePair::operation)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            var parentRequest = new RegisterRequest(tenant, principal, "parent-output", versionId(DIGEST), DIGEST,
                    license.sourceOwner(), MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                    operations, purposes, pairs, Set.of("local"), Set.of(ProviderDataRetention.NONE),
                    "source-clock:not-applicable:license:" + parentId, "verified-license:" + parentId, expiry,
                    "parent-registration", workspace, parentId);
            fixture.administration().registerLicensed(parentRequest, parentId, license, registrar);
            rights.append(new Attestation(tenant, parentId, "parent-output", versionId(DIGEST), DIGEST, registrarId,
                    now, StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "CC0", "", "", expiry,
                    AttestationOrigin.VERIFIED_LICENSE, license));
            var parent = new DerivedLicenseParent(parentId, "parent-output", versionId(DIGEST), DIGEST, expiry, license);
            String parametersSha = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";
            var provenance = new DerivedLicenseProvenance(outputDigest, List.of(parent),
                    MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE, "test-profile", "test-engine", "1",
                    "{}", "sha256:" + parametersSha, parametersSha, "", purposes);
            rights.append(new Attestation(tenant, derivedId, outputArtifact, outputVersion, outputDigest, registrarId,
                    now, StatementKind.MEDIA_RIGHTS, Set.of(Scope.PROCESSING), "derived", "", "", expiry,
                    AttestationOrigin.DERIVED_LICENSE, null, provenance));
            try (Connection connection = fixture.state().connection(); PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO media_artifacts (tenant_id,artifact_id,principal_id,file_name,content_type,size_bytes,"
                            + "version_id,sha256,object_reference,classification,created_at,expires_at,metadata_json,scan_status,workspace_id)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, tenant); insert.setString(2, outputArtifact); insert.setString(3, principal);
                insert.setString(4, "derived.mp4"); insert.setString(5, "video/mp4"); insert.setLong(6, 128);
                insert.setString(7, outputVersion); insert.setString(8, outputDigest); insert.setString(9, "s3://bucket/derived");
                insert.setString(10, "INTERNAL"); insert.setLong(11, now.toEpochMilli()); insert.setLong(12, expiry.toEpochMilli());
                insert.setString(13, "{}"); insert.setString(14, "CLEAN"); insert.setString(15, workspace);
                insert.executeUpdate();
            }
            var outputRequest = derivedSourceRequest(tenant, principal, workspace, outputArtifact, outputVersion,
                    outputDigest, derivedId, operations, purposes, pairs, expiry);
            var wrongOwner = derivedSourceRequest(tenant, "another-owner", workspace, outputArtifact, outputVersion,
                    outputDigest, derivedId, operations, purposes, pairs, expiry);
            assertThatThrownBy(() -> fixture.administration().registerDerivedLicensed(wrongOwner, registrar))
                    .isInstanceOf(SecurityException.class);
            var wrongWorkspace = derivedSourceRequest(tenant, principal, "workspace-other", outputArtifact, outputVersion,
                    outputDigest, derivedId, operations, purposes, pairs, expiry);
            assertThatThrownBy(() -> fixture.administration().registerDerivedLicensed(wrongWorkspace, registrar))
                    .isInstanceOf(SecurityException.class);
            var registered = fixture.administration().registerDerivedLicensed(outputRequest, registrar);
            assertThat(registered.sourceOwnerId()).isEqualTo(MediaSourceRightsAdministration.derivedSourceOwner(derivedId));
            assertThat(fixture.administration().registerDerivedLicensed(outputRequest, registrar)).isEqualTo(registered);
            var context = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(workspace, workspace,
                    "project-derived", "revision-v1", "revision-v1", "timeline-main", "timeline-v1");
            var use = new MediaSourceAuthorizationContracts.Request(tenant, principal, outputArtifact,
                    new ArtifactVersion("sha256:" + outputDigest), outputDigest,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION, MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE,
                    "", "", ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, outputVersion,
                    MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, context);
            var owner = authenticated(tenant, principal);
            var admitted = fixture.authority().resolve(use, owner);
            assertThat(admitted.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            var otherSource = new MediaSourceAuthorizationContracts.ProjectReferenceBinding("workspace-other", workspace,
                    "project-derived", "revision-v1", "revision-v1", "timeline-main", "timeline-v1");
            var crossWorkspace = new MediaSourceAuthorizationContracts.Request(tenant, principal, outputArtifact,
                    new ArtifactVersion("sha256:" + outputDigest), outputDigest,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE, "", "", ProcessingBoundary.LOCAL,
                    "local", ProviderDataRetention.NONE, outputVersion,
                    MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, otherSource);
            assertThat(fixture.authority().resolve(crossWorkspace, owner).status())
                    .as("derived source remains bound to the artifact's actual workspace")
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            var otherProject = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(workspace, workspace,
                    "project-other", "revision-v1", "revision-v1", "timeline-main", "timeline-v1");
            var crossProject = new MediaSourceAuthorizationContracts.Request(tenant, principal, outputArtifact,
                    new ArtifactVersion("sha256:" + outputDigest), outputDigest,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                    MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE, "", "", ProcessingBoundary.LOCAL,
                    "local", ProviderDataRetention.NONE, outputVersion,
                    MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, otherProject);
            assertThat(fixture.authority().revalidate(crossProject, admitted.evidence(), owner).status())
                    .as("a project-bound decision cannot be replayed for another project")
                    .isNotEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            rights.revoke(tenant, parentId, new Revocation(registrarId, Instant.now(), "test parent revoked"));
            assertThat(fixture.authority().resolve(use, owner).status()).isNotEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThatThrownBy(() -> fixture.administration().registerDerivedLicensed(outputRequest, registrar))
                    .isInstanceOf(SecurityException.class);
        }
    }

    private static RegisterRequest derivedSourceRequest(String tenant, String principal, String workspace,
            String artifact, String version, String digest, String id, Set<String> operations, Set<String> purposes,
            Set<OperationPurposePair> pairs, Instant expiry) {
        return new RegisterRequest(tenant, principal, artifact, version, digest,
                MediaSourceRightsAdministration.derivedSourceOwner(id), MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "", operations,
                purposes, pairs, Set.of("local"), Set.of(ProviderDataRetention.NONE), "source-clock:not-applicable:license:" + id,
                "derived-license:" + id, expiry, "derived-registration", workspace, id);
    }

    @Test
    void licensedTranscodeRequiresExactLocalProviderPurposeRetentionAndLiveLicense() throws Exception {
        try (Fixture fixture = openFixture(); var rights = new PostgresqlMediaRightsAttestationStore()) {
            String tenant = "tenant-transcode", principal = "uploader", artifact = "artifact-kick";
            String licenseId = "att-license-" + "e".repeat(64);
            String purpose = "media.deliver.transcode";
            var expiry = Instant.now().plusSeconds(3600);
            var registrar = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    tenant, "oidc:media-license-registrar", Instant.now(),
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
            var provenance = new com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance(
                    "catalog-kick", "catalog-v1", principal, "workspace-kick", "source-owner", "publisher",
                    "CC0-1.0", "1.0", "https://example.org/kick", "b".repeat(64), Set.of("c".repeat(64)),
                    "", DIGEST, "test/license-verification", "d".repeat(64), "", Set.of("master.mix", purpose));
            var request = new RegisterRequest(tenant, principal, artifact, versionId(DIGEST), DIGEST, "source-owner",
                    MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                    Set.of("transcode"), Set.of(purpose), Set.of(new OperationPurposePair("transcode", purpose)),
                    Set.of("local"), Set.of(ProviderDataRetention.TRANSIENT), "source-clock:not-applicable:license:" + licenseId,
                    "verified-license:" + licenseId, expiry, "corr-transcode", "workspace-kick", licenseId);
            fixture.administration().registerLicensed(request, licenseId, provenance, registrar);
            rights.append(new com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation(
                    tenant, licenseId, artifact, versionId(DIGEST), DIGEST, registrar.principalId(), Instant.now(),
                    com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind.MEDIA_RIGHTS,
                    Set.of(com.ghatana.media.runtime.MediaRightsConsentContracts.Scope.PROCESSING),
                    "publisher-declared CC0", "", "", expiry,
                    com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin.VERIFIED_LICENSE, provenance));
            var owner = authenticated(tenant, principal);
            for (String provider : List.of("local-ffmpeg-transcode", "other")) {
                for (String use : List.of(purpose, "delivery")) {
                    for (var retention : List.of(ProviderDataRetention.TRANSIENT, ProviderDataRetention.NONE)) {
                        var source = new MediaSourceAuthorizationContracts.Request(
                                tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                                "TRANSCODE", use, provider, "local-ffmpeg-transcode-v1",
                                ProcessingBoundary.LOCAL, "local", retention, versionId(DIGEST));
                        boolean exact = provider.equals("local-ffmpeg-transcode") && use.equals(purpose)
                                && retention == ProviderDataRetention.TRANSIENT;
                        assertThat(fixture.authority().resolve(source, owner).status()).isEqualTo(exact
                                ? MediaSourceAuthorizationContracts.Status.ALLOWED : MediaSourceAuthorizationContracts.Status.DENIED);
                    }
                }
            }
        }
    }

    @Test
    void licensedSourceRegistrationCanonicalizesSubMillisecondExpiryAndReadsBackExactStoredBinding()
            throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-licensed-expiry";
            String principal = "artifact-uploader";
            String artifact = "artifact-licensed-expiry";
            String workspace = "workspace-licensed-expiry";
            String sourceOwner = "Blender Foundation";
            String licenseId = "att-license-" + "a".repeat(64);
            var registrar = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    tenant, "oidc:media-license-registrar", Instant.now(),
                    com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
            Instant requestedExpiry = Instant.now().plus(Duration.ofHours(1))
                    .truncatedTo(java.time.temporal.ChronoUnit.MILLIS).plusNanos(123_456);
            Instant persistedExpiry = Instant.ofEpochMilli(requestedExpiry.toEpochMilli());
            Set<OperationPurposePair> pairs = Set.of(
                    new OperationPurposePair(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                            MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE),
                    new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                            MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE),
                    new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                            MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE),
                    new OperationPurposePair(MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                            MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE));
            Set<String> operations = pairs.stream().map(OperationPurposePair::operation)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            Set<String> purposes = pairs.stream().map(OperationPurposePair::purpose)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            var provenance = new com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance(
                    "catalog-bbb-frame-02401", "catalog-v1", principal, workspace, sourceOwner, "Xiph.org",
                    "CC-BY-3.0", "3.0", "https://peach.blender.org/about/", "b".repeat(64),
                    Set.of("c".repeat(64)), "", DIGEST, "test/license-verification", "d".repeat(64),
                    "Big Buck Bunny, Blender Foundation, CC BY 3.0; modified for testing.", purposes);
            var request = new RegisterRequest(
                    tenant, principal, artifact, versionId(DIGEST), DIGEST, sourceOwner,
                    MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                    operations, purposes, pairs, Set.of("local"), Set.of(ProviderDataRetention.NONE),
                    "source-clock:not-applicable:license:" + licenseId, "verified-license:" + licenseId,
                    requestedExpiry, "corr-licensed-expiry", workspace, licenseId);

            Set<OperationPurposePair> crossPurposePairs = Set.of(
                    new OperationPurposePair(MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                            MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE),
                    new OperationPurposePair(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                            MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE),
                    new OperationPurposePair(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                            MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE),
                    new OperationPurposePair(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                            MediaSourceAuthorizationContracts.RECORDING_RENDER_PURPOSE));
            var crossPurposeRequest = new RegisterRequest(
                    tenant, principal, artifact, versionId(DIGEST), DIGEST, sourceOwner,
                    MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                    operations, purposes, crossPurposePairs, Set.of("local"), Set.of(ProviderDataRetention.NONE),
                    "source-clock:not-applicable:license:" + licenseId, "verified-license:" + licenseId,
                    requestedExpiry, "corr-licensed-expiry-invalid-pairs", workspace, licenseId);
            assertThatThrownBy(() -> fixture.administration().registerLicensed(
                    crossPurposeRequest, licenseId, provenance, registrar))
                    .as("recording.render is admitted only on the exact submit-render operation pair")
                    .isInstanceOf(SecurityException.class);
            assertThat(fixture.administration().record(tenant, artifact, versionId(DIGEST)))
                    .as("a wrong recording.render operation-purpose pair creates no durable source record")
                    .isEmpty();

            var registered = fixture.administration().registerLicensed(
                    request, licenseId, provenance, registrar);
            var readback = fixture.administration().record(tenant, artifact, versionId(DIGEST)).orElseThrow();

            assertThat(requestedExpiry.getNano() % 1_000_000).isNotZero();
            assertThat(registered.expiresAt()).isEqualTo(persistedExpiry).isNotEqualTo(requestedExpiry);
            assertThat(readback).isEqualTo(registered);
            assertThat(readback.licenseAttestationId()).isEqualTo(licenseId);
            assertThat(readback.sourceOwnerId()).isEqualTo(sourceOwner);
            assertThat(readback.allowedOperationPurposePairs()).containsExactlyInAnyOrderElementsOf(pairs);

            String operationsCsv = operations.stream().sorted().collect(java.util.stream.Collectors.joining(","));
            String purposesCsv = purposes.stream().sorted().collect(java.util.stream.Collectors.joining(","));
            setSourceRecordCsv(fixture.state(), tenant, artifact, "allowed_operations_csv", "unrelated-operation");
            assertThatThrownBy(() -> fixture.administration().registerLicensed(
                    request, licenseId, provenance, registrar))
                    .isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
            setSourceRecordCsv(fixture.state(), tenant, artifact, "allowed_operations_csv", operationsCsv);
            setSourceRecordCsv(fixture.state(), tenant, artifact, "allowed_purposes_csv", "unrelated-purpose");
            assertThatThrownBy(() -> fixture.administration().registerLicensed(
                    request, licenseId, provenance, registrar))
                    .isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
            setSourceRecordCsv(fixture.state(), tenant, artifact, "allowed_purposes_csv", purposesCsv);

            try (var rightsStore = new PostgresqlMediaRightsAttestationStore()) {
                rightsStore.append(new com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation(
                        tenant, licenseId, artifact, versionId(DIGEST), DIGEST, registrar.principalId(),
                        Instant.now(), com.ghatana.media.runtime.MediaRightsConsentContracts.StatementKind.MEDIA_RIGHTS,
                        Set.of(com.ghatana.media.runtime.MediaRightsConsentContracts.Scope.PROCESSING),
                        "publisher-declared CC BY 3.0 license", "", "", requestedExpiry,
                        com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin.VERIFIED_LICENSE,
                        provenance));
                var context = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                        workspace, workspace, "project-licensed-expiry", "revision-v1", "revision-v1",
                        "timeline-main", "timeline-v1");
                var sourceUse = new MediaSourceAuthorizationContracts.Request(
                        tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                        MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                        MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE, "", "",
                        ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, versionId(DIGEST),
                        MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, context);
                var owner = authenticated(tenant, principal);
                var admitted = fixture.authority().resolve(sourceUse, owner);
                assertThat(admitted.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

                var diProcessing = new MediaSourceAuthorizationContracts.Request(
                        tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                        "ghatana.paddleocr", "0.1.0", ProcessingBoundary.EXTERNAL, "local",
                        ProviderDataRetention.NONE, versionId(DIGEST));
                var diAdmitted = fixture.authority().resolve(diProcessing, owner);
                assertThat(diAdmitted.status())
                        .as("license-backed DI processing uses the exact source version and current provider policy")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                assertThat(diAdmitted.evidence().matches(diProcessing)).isTrue();
                assertThat(fixture.engine().lastRequest().attributes())
                        .containsEntry("providerId", "ghatana.paddleocr")
                        .containsEntry("providerVersion", "0.1.0")
                        .containsEntry("workspaceId", workspace)
                        .containsEntry("sourceWorkspaceId", workspace)
                        .containsEntry("processingBoundary", "EXTERNAL")
                        .containsEntry("purpose", MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE);
                assertThat(fixture.authority().revalidate(diProcessing, diAdmitted.evidence(), owner).status())
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

                var otherWorkspace = new MediaSourceAuthorizationContracts.Request(
                        tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                        "ghatana.paddleocr", "0.1.0", ProcessingBoundary.EXTERNAL, "local",
                        ProviderDataRetention.NONE, versionId(DIGEST),
                        MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null,
                        new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                                "workspace-other", "workspace-other", "project-other", "head-other",
                                "revision-other", "timeline-other", "timeline-v1"));
                assertThat(fixture.authority().resolve(otherWorkspace, owner).status())
                        .as("the exact license source record cannot be reused in a different workspace")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

                var wrongVersion = new MediaSourceAuthorizationContracts.Request(
                        tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                        "ghatana.paddleocr", "0.1.0", ProcessingBoundary.EXTERNAL, "local",
                        ProviderDataRetention.NONE, VERSION_B);
                assertThat(fixture.authority().resolve(wrongVersion, owner).status())
                        .as("the license record does not authorize another immutable version")
                        .isNotEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

                var restrictedPurpose = new MediaSourceAuthorizationContracts.Request(
                        tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION, "unapproved.processing",
                        "ghatana.paddleocr", "0.1.0", ProcessingBoundary.EXTERNAL, "local",
                        ProviderDataRetention.NONE, versionId(DIGEST));
                assertThat(fixture.authority().resolve(restrictedPurpose, owner).status())
                        .as("the current license does not cover undeclared processing purposes")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

                var unknownSource = new MediaSourceAuthorizationContracts.Request(
                        tenant, principal, "unknown-artifact", new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                        MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE,
                        "ghatana.paddleocr", "0.1.0", ProcessingBoundary.EXTERNAL, "local",
                        ProviderDataRetention.NONE, versionId(DIGEST));
                assertThat(fixture.authority().resolve(unknownSource, owner).status())
                        .as("an unknown source cannot inherit another source's license")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

                rightsStore.revoke(tenant, licenseId,
                        new com.ghatana.media.runtime.MediaRightsConsentContracts.Revocation(
                                registrar.principalId(), Instant.now(), "test revocation"));
                assertThat(fixture.authority().resolve(sourceUse, owner).status())
                        .as("licensed source-use authorization follows the linked license revocation")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
                assertThat(fixture.authority().revalidate(sourceUse, admitted.evidence(), owner).status())
                        .as("already-issued source-use evidence is invalidated by license revocation")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
                assertThat(fixture.authority().resolve(diProcessing, owner).status())
                        .as("licensed DI processing is invalidated by license revocation")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
                assertThat(fixture.authority().revalidate(diProcessing, diAdmitted.evidence(), owner).status())
                        .as("already-issued DI processing evidence is invalidated by license revocation")
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
            }
        }
    }

    @Test
    void processingPolicyUsesWorkspaceFromExactSourceRecordAndRejectsMismatchedDecisionContext()
            throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-processing-workspace";
            String principal = "principal-a";
            String artifact = "artifact-workspace-bound";
            var actor = authenticated(tenant, principal);
            fixture.administration().register(new RegisterRequest(
                    tenant, principal, artifact, versionId(DIGEST), DIGEST, principal,
                    MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                    Set.of(ProviderDataRetention.NONE), "source-clock-workspace", "provenance://workspace/1",
                    Instant.now().plus(Duration.ofHours(1)), "corr-workspace-register", "workspace-source-a"), actor);
            var request = request(tenant, principal, artifact);

            fixture.engine().attributeOverride.set(Map.entry("workspaceId", "workspace-source-b"));
            var mismatched = fixture.authority().resolve(request, actor);
            assertThat(mismatched.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            assertThat(mismatched.evidence()).isNull();
            assertThat(decisionCount(fixture.state(), tenant)).isZero();

            fixture.engine().attributeOverride.set(null);
            var allowed = fixture.authority().resolve(request, actor);
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(fixture.engine().lastRequest().attributes())
                    .containsEntry("workspaceId", "workspace-source-a")
                    .containsEntry("sourceWorkspaceId", "workspace-source-a");
            assertThat(fixture.authority().revalidate(request, allowed.evidence(), actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
        }
    }

    @Test
    void localProjectReferenceRequiresSeparateExactSourceReadAndProjectWriteAndRevalidatesRevocation()
            throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-project-reference";
            String principal = "principal-a";
            String artifact = "artifact-reference";
            var actor = authenticated(tenant, principal);
            fixture.administration().register(referenceRegister(tenant, principal, artifact), actor);
            var context = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                    "source-workspace-a", "project-workspace-a", "project-a", "revision-head",
                    "revision-source", "timeline-a", "timeline-v3");
            var request = referenceRequest(tenant, principal, artifact, context);

            var resolved = fixture.authority().resolve(request, actor);
            assertThat(resolved.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            var evidence = resolved.evidence();
            assertThat(evidence.useMode())
                    .isEqualTo(MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE);
            assertThat(evidence.projectReferenceBinding()).isEqualTo(context);
            assertThat(evidence.providerId()).isEmpty();
            assertThat(evidence.providerVersion()).isEmpty();
            assertThat(evidence.processingBoundary()).isEqualTo(ProcessingBoundary.LOCAL);
            assertThat(evidence.providerRetention()).isEqualTo(ProviderDataRetention.NONE);
            assertThat(evidence.projectPolicyDecisionId()).isNotBlank()
                    .isNotEqualTo(evidence.policyDecisionId());
            assertThat(fixture.engine().requests()).hasSize(2);
            assertThat(fixture.engine().requests()).anySatisfy(policy -> {
                assertThat(policy.actionClass()).isEqualTo("READ");
                assertThat(policy.targetType()).isEqualTo("MEDIA_SOURCE_ARTIFACT");
                assertThat(policy.targetId()).isEqualTo(artifact);
                assertThat(policy.attributes()).containsEntry("sourceVersion", versionId(DIGEST))
                        .containsEntry("sourceSha256", DIGEST)
                        .containsEntry("workspaceId", context.sourceWorkspaceId())
                        .containsEntry("sourceWorkspaceId", context.sourceWorkspaceId())
                        .containsEntry("projectWorkspaceId", context.workspaceId())
                        .containsEntry("projectId", context.projectId())
                        .containsEntry("expectedHeadRevisionId", context.expectedHeadRevisionId())
                        .containsEntry("projectRevisionId", context.projectRevisionId())
                        .containsEntry("timelineId", context.timelineId())
                        .containsEntry("timelineSemanticVersionId", context.timelineSemanticVersionId())
                        .doesNotContainKeys("providerId", "providerVersion");
            });
            assertThat(fixture.engine().requests()).anySatisfy(policy -> {
                assertThat(policy.actionClass()).isEqualTo("WRITE_REVERSIBLE");
                assertThat(policy.targetType()).isEqualTo("MEDIA_PROJECT");
                assertThat(policy.targetId()).isEqualTo(context.projectId());
                assertThat(policy.attributes()).containsEntry("policyTargetType", "MEDIA_PROJECT")
                        .containsEntry("policyTargetId", context.projectId())
                        .containsEntry("workspaceId", context.workspaceId())
                        .containsEntry("sourceWorkspaceId", context.sourceWorkspaceId())
                        .containsEntry("sourceVersion", versionId(DIGEST))
                        .containsEntry("sourceSha256", DIGEST)
                        .doesNotContainKeys("providerId", "providerVersion");
            });
            assertThat(fixture.authority().revalidate(request, evidence, actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            var otherWorkspace = new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                    "source-workspace-b", "project-workspace-a", "project-a", "revision-head",
                    "revision-source", "timeline-a", "timeline-v3");
            assertThat(fixture.authority().revalidate(
                    referenceRequest(tenant, principal, artifact, otherWorkspace), evidence, actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

            assertThat(fixture.administration().revoke(tenant, artifact, versionId(DIGEST), actor,
                    "revoke-project-reference")).isPresent();
            assertThat(fixture.authority().revalidate(request, evidence, actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
        }
    }

    @Test
    void workspaceBoundProjectProcessingRequiresOwnerWorkspaceAndRevalidatesExactProjectContext()
            throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-project-processing";
            String principal = "principal-a";
            String artifact = "artifact-project-processing";
            var actor = authenticated(tenant, principal);
            fixture.administration().register(
                    workspaceProcessingRegister(tenant, principal, artifact, "source-workspace-a"), actor);
            var context = new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                    "source-workspace-a", "project-workspace-a", "project-a", "revision-head",
                    "revision-source", "timeline-a", "timeline-v3");
            var request = workspaceProcessingRequest(tenant, principal, artifact, context);

            var resolved = fixture.authority().resolve(request, actor);
            assertThat(resolved.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            var evidence = resolved.evidence();
            assertThat(evidence.useMode())
                    .isEqualTo(MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING);
            assertThat(evidence.workspaceProcessingBinding()).isEqualTo(context);
            assertThat(evidence.projectPolicyDecisionId()).isNotBlank()
                    .isNotEqualTo(evidence.policyDecisionId());
            assertThat(fixture.engine().requests()).hasSize(2).anySatisfy(policy -> {
                assertThat(policy.actionClass()).isEqualTo("READ");
                assertThat(policy.targetType()).isEqualTo("MEDIA_SOURCE_ARTIFACT");
                assertThat(policy.attributes()).containsEntry("sourceWorkspaceId", context.sourceWorkspaceId())
                        .containsEntry("projectWorkspaceId", context.workspaceId())
                        .containsEntry("projectRevisionId", context.projectRevisionId())
                        .containsEntry("timelineSemanticVersionId", context.timelineSemanticVersionId());
            }).anySatisfy(policy -> {
                assertThat(policy.actionClass()).isEqualTo("WRITE_IRREVERSIBLE");
                assertThat(policy.targetType()).isEqualTo("MEDIA_PROJECT");
                assertThat(policy.targetId()).isEqualTo(context.projectId());
                assertThat(policy.attributes()).containsEntry("workspaceId", context.workspaceId())
                        .containsEntry("sourceWorkspaceId", context.sourceWorkspaceId())
                        .containsEntry("operation", MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION)
                        .containsEntry("purpose", MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);
            });
            assertThat(fixture.authority().revalidate(request, evidence, actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            var changedTimeline = new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                    context.sourceWorkspaceId(), context.workspaceId(), context.projectId(),
                    context.expectedHeadRevisionId(), context.projectRevisionId(), "timeline-other",
                    context.timelineSemanticVersionId());
            assertThat(fixture.authority().revalidate(
                    workspaceProcessingRequest(tenant, principal, artifact, changedTimeline), evidence, actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

            var wrongSourceWorkspace = new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                    "source-workspace-b", context.workspaceId(), context.projectId(),
                    context.expectedHeadRevisionId(), context.projectRevisionId(), context.timelineId(),
                    context.timelineSemanticVersionId());
            assertThat(fixture.authority().resolve(
                    workspaceProcessingRequest(tenant, principal, artifact, wrongSourceWorkspace), actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        }
    }

    @Test
    void missingEngineAndMismatchedPolicySnapshotCannotIssueRightsEvidence() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-policy-pin", "principal-a", "artifact-a"),
                    authenticated("tenant-policy-pin", "principal-a"));

            var unconfigured = new PostgresqlMediaSourceAuthorizationAuthority(fixture.state(), null);
            assertThat(unconfigured.ready()).isFalse();
            assertThat(unconfigured.resolve(request("tenant-policy-pin", "principal-a", "artifact-a"),
                    authenticated("tenant-policy-pin", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);

            var wrongVersion = new PostgresqlMediaSourceAuthorizationAuthority(
                    fixture.state(), fixture.engine(), "policy-v2");
            var decision = wrongVersion.resolve(request("tenant-policy-pin", "principal-a", "artifact-a"),
                    authenticated("tenant-policy-pin", "principal-a"));
            assertThat(fixture.engine().lastRequest().policyVersion()).isEqualTo("policy-v2");
            assertThat(decision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.STALE);
            assertThat(decision.evidence()).isNull();
        }
    }

    @Test
    void policySnapshotAdvanceMakesPreviouslyIssuedSourceEvidenceStale() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-policy-advance";
            String principal = "principal-a";
            String artifact = "artifact-policy-advance";
            var actor = authenticated(tenant, principal);
            fixture.administration().register(register(tenant, principal, artifact), actor);
            var request = request(tenant, principal, artifact);
            var allowed = fixture.authority().resolve(request, actor);
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            fixture.engine().currentPolicyVersion.set("policy-v2");
            var stale = fixture.authority().revalidate(request, allowed.evidence(), actor);

            assertThat(stale.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.STALE);
            assertThat(stale.evidence()).isNull();
            assertThat(decisionCount(fixture.state(), tenant)).isEqualTo(1);
        }
    }

    @Test
    void mismatchedPolicyVersionContextCannotBeReportedAsStale() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-policy-mismatch-context";
            String principal = "principal-a";
            String artifact = "artifact-policy-mismatch-context";
            var actor = authenticated(tenant, principal);
            fixture.administration().register(register(tenant, principal, artifact), actor);

            fixture.engine().currentPolicyVersion.set("policy-v2");
            fixture.engine().targetIdOverride.set("different-artifact");
            var denied = fixture.authority().resolve(request(tenant, principal, artifact), actor);

            assertThat(denied.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(denied.evidence()).isNull();
            assertThat(decisionCount(fixture.state(), tenant)).isZero();
        }
    }

    @Test
    void runtimeBoundSourcePolicyDoesNotRequireUndeclaredWorkspaceMembership() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-source-scope";
            var principal = authenticated(tenant, "principal-a");
            var request = request(tenant, "principal-a", "artifact-a");
            fixture.administration().register(register(tenant, "principal-a", "artifact-a"), principal);
            try (var bound = new PostgresqlMediaSourceAuthorizationAuthority(fixture.engine(), "policy-v1")) {
                assertThat(bound.ready()).isTrue();
                var decision = bound.resolve(request, principal);
                assertThat(decision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
                assertThat(decision.evidence()).isNotNull();
                assertThat(fixture.engine().lastRequest().attributes()).doesNotContainKey("workspaceId");
                assertThat(bound.revalidate(request, decision.evidence(), principal).status())
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            }
            try (var legacy = new PostgresqlMediaSourceAuthorizationAuthority(fixture.engine())) {
                assertThat(legacy.ready()).isFalse();
                assertThat(legacy.resolve(request, principal).status())
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            }
        }
    }

    @Test
    void j18SourceAuthorizationBundleRejectsCrossedOperationPurposePairs() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-j18-source-pairs";
            String principal = "principal-a";
            String artifact = "artifact-j18-pairs";
            var actor = authenticated(tenant, principal);
            String attachOperation = MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION;
            String attachPurpose = MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE;
            String renderOperation = RenderSubmissionSnapshot.OPERATION_REF;
            String renderPurpose = "media.recording.render";
            Set<String> operations = Set.of(attachOperation, renderOperation);
            Set<String> purposes = Set.of(attachPurpose, renderPurpose);
            Set<MediaSourceRightsAdministration.OperationPurposePair> pairs = Set.of(
                    new MediaSourceRightsAdministration.OperationPurposePair(attachOperation, attachPurpose),
                    new MediaSourceRightsAdministration.OperationPurposePair(renderOperation, renderPurpose));
            fixture.administration().register(new RegisterRequest(
                    tenant, principal, artifact, versionId(DIGEST), DIGEST, principal,
                    MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                    "", operations, purposes, pairs, Set.of("local"), Set.of(ProviderDataRetention.NONE),
                    "source-clock-j18-pairs", "provenance://j18/pairs", Instant.now().plus(Duration.ofHours(1)),
                    "corr-j18-pairs", ""), actor);

            assertThat(fixture.authority().resolve(
                    operationPurposeRequest(tenant, principal, artifact, attachOperation, attachPurpose), actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(fixture.authority().resolve(
                    operationPurposeRequest(tenant, principal, artifact, renderOperation, renderPurpose), actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(fixture.authority().resolve(
                    operationPurposeRequest(tenant, principal, artifact, renderOperation, attachPurpose), actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(fixture.authority().resolve(
                    operationPurposeRequest(tenant, principal, artifact, attachOperation, renderPurpose), actor).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        }
    }

    @Test
    void v086LegacyCartesianRowPreservesLongCanonicalOperationAuthorization() throws Exception {
        String schema = "source_pairs_legacy_" + UUID.randomUUID().toString().replace("-", "");
        String jdbcUrl = scopedJdbcUrl(schema);
        createSchema(schema);
        Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(MediaRuntimeMigrations.locations(MediaRuntimeMigrations.POSTGRESQL))
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .target("85")
                .validateMigrationNaming(true)
                .load()
                .migrate();

        String longOperation =
                "media.operation.capability.media-quality-video-video-assess-qualified-physical-plausibility";
        assertThat(longOperation).hasSizeGreaterThan(64);
        String tenant = "tenant-v086-legacy-pairs";
        String principal = "principal-v086-legacy-pairs";
        String artifact = "artifact-v086-legacy-pairs";
        String sourceVersion = versionId(DIGEST);
        try (Connection connection = DriverManager.getConnection(
                jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())) {
            insertLegacySourceRecord(connection, tenant, artifact, sourceVersion, principal,
                    Set.of(longOperation, "speech_to_text"), Set.of("dev.quality-review", "transcription"));
        }

        MigrateResult pairsApplied = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(MediaRuntimeMigrations.locations(MediaRuntimeMigrations.POSTGRESQL))
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .target("86")
                .validateMigrationNaming(true)
                .load()
                .migrate();
        assertThat(pairsApplied.migrationsExecuted).isEqualTo(1);

        String historicalDecisionId = "decision-before-v087-width";
        String historicalOperation = "speech_to_text";
        String historicalPurpose = "transcription";
        long historicalDecidedAt = Instant.now().minus(Duration.ofMinutes(1)).toEpochMilli();
        long historicalExpiresAt = Instant.now().plus(Duration.ofDays(7)).toEpochMilli();
        try (Connection connection = DriverManager.getConnection(
                jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement insert = connection.prepareStatement("""
                     INSERT INTO media_source_rights_decisions
                       (tenant_id,decision_id,artifact_id,source_version,principal_id,source_owner_id,
                        operation,purpose,provider_id,provider_version,processing_boundary,processing_region,
                        provider_retention,policy_decision_id,policy_version,revocation_epoch,decided_at,
                        expires_at,revoked_at)
                     VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)
                     """)) {
            insert.setString(1, tenant);
            insert.setString(2, historicalDecisionId);
            insert.setString(3, artifact);
            insert.setString(4, sourceVersion);
            insert.setString(5, principal);
            insert.setString(6, principal);
            insert.setString(7, historicalOperation);
            insert.setString(8, historicalPurpose);
            insert.setString(9, "provider-a");
            insert.setString(10, "v1");
            insert.setString(11, "LOCAL");
            insert.setString(12, "local");
            insert.setString(13, "NONE");
            insert.setString(14, "historical-policy-decision");
            insert.setString(15, "policy-v1");
            insert.setLong(16, 0L);
            insert.setLong(17, historicalDecidedAt);
            insert.setLong(18, historicalExpiresAt);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }

        MigrateResult upgraded = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(MediaRuntimeMigrations.locations(MediaRuntimeMigrations.POSTGRESQL))
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .target("87")
                .validateMigrationNaming(true)
                .load()
                .migrate();
        assertThat(upgraded.migrationsExecuted).isEqualTo(1);
        try (Connection connection = DriverManager.getConnection(
                     jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement("""
                     SELECT tenant_id,decision_id,artifact_id,source_version,principal_id,source_owner_id,
                            operation,purpose,provider_id,provider_version,processing_boundary,processing_region,
                            provider_retention,policy_decision_id,policy_version,revocation_epoch,decided_at,
                            expires_at,revoked_at
                       FROM media_source_rights_decisions
                      WHERE tenant_id=? AND decision_id=?
                     """)) {
            query.setString(1, tenant);
            query.setString(2, historicalDecisionId);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("tenant_id")).isEqualTo(tenant);
                assertThat(row.getString("decision_id")).isEqualTo(historicalDecisionId);
                assertThat(row.getString("artifact_id")).isEqualTo(artifact);
                assertThat(row.getString("source_version")).isEqualTo(sourceVersion);
                assertThat(row.getString("principal_id")).isEqualTo(principal);
                assertThat(row.getString("source_owner_id")).isEqualTo(principal);
                assertThat(row.getString("operation")).isEqualTo(historicalOperation);
                assertThat(row.getString("purpose")).isEqualTo(historicalPurpose);
                assertThat(row.getString("provider_id")).isEqualTo("provider-a");
                assertThat(row.getString("provider_version")).isEqualTo("v1");
                assertThat(row.getString("processing_boundary")).isEqualTo("LOCAL");
                assertThat(row.getString("processing_region")).isEqualTo("local");
                assertThat(row.getString("provider_retention")).isEqualTo("NONE");
                assertThat(row.getString("policy_decision_id")).isEqualTo("historical-policy-decision");
                assertThat(row.getString("policy_version")).isEqualTo("policy-v1");
                assertThat(row.getLong("revocation_epoch")).isZero();
                assertThat(row.getLong("decided_at")).isEqualTo(historicalDecidedAt);
                assertThat(row.getLong("expires_at")).isEqualTo(historicalExpiresAt);
                row.getLong("revoked_at");
                assertThat(row.wasNull()).isTrue();
                assertThat(row.next()).isFalse();
            }
        }
        try (Connection connection = DriverManager.getConnection(
                jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement query = connection.prepareStatement(
                     "SELECT allowed_operation_purpose_pairs_csv FROM media_source_records "
                             + "WHERE tenant_id=? AND artifact_id=? AND source_version=?")) {
            query.setString(1, tenant);
            query.setString(2, artifact);
            query.setString(3, sourceVersion);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("LEGACY_CARTESIAN_V1");
                assertThat(row.next()).isFalse();
            }
        }

        String bucket = "media-rights-legacy-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        try (S3Client client = S3Client.builder().endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        Map<String, String> environment = environment(bucket);
        environment.put("MEDIA_POSTGRES_JDBC_URL", jdbcUrl);
        try (AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment);
             MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
             PostgresqlMediaSourceRightsAdministration administration =
                     new PostgresqlMediaSourceRightsAdministration(state);
             PostgresqlMediaSourceAuthorizationAuthority authority =
                     new PostgresqlMediaSourceAuthorizationAuthority(state, new FakePolicyEngine(), "policy-v1")) {
            var legacyRecord = administration.record(tenant, artifact, sourceVersion).orElseThrow();
            assertThat(legacyRecord.allowedOperationPurposePairs()).containsExactlyInAnyOrder(
                    new MediaSourceRightsAdministration.OperationPurposePair(longOperation, "dev.quality-review"),
                    new MediaSourceRightsAdministration.OperationPurposePair(longOperation, "transcription"),
                    new MediaSourceRightsAdministration.OperationPurposePair("speech_to_text", "dev.quality-review"),
                    new MediaSourceRightsAdministration.OperationPurposePair("speech_to_text", "transcription"));

            // Old records authorized independent operation and purpose membership; keep that exact legacy behavior.
            var request = new MediaSourceAuthorizationContracts.Request(
                    tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                    longOperation, "transcription", "provider-a", "v1", ProcessingBoundary.LOCAL,
                    "local", ProviderDataRetention.NONE, sourceVersion);
            var decision = authority.resolve(request, authenticated(tenant, principal));
            assertThat(decision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            try (Connection connection = DriverManager.getConnection(
                         jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
                 PreparedStatement query = connection.prepareStatement(
                         "SELECT operation FROM media_source_rights_decisions "
                             + "WHERE tenant_id=? AND artifact_id=? AND source_version=? AND operation=?")) {
                query.setString(1, tenant);
                query.setString(2, artifact);
                query.setString(3, sourceVersion);
                query.setString(4, longOperation);
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo(longOperation);
                    assertThat(row.next()).isFalse();
                }
            }
        }
    }

    @Test
    void persistedRightsReferenceRevalidatesAgainstTheCurrentAuthority() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-persisted-rights-current";
            String principal = "principal-a";
            String artifact = "artifact-a";
            var authenticated = authenticated(tenant, principal);
            fixture.administration().register(renderRegister(tenant, principal, artifact), authenticated);
            var allowed = fixture.authority().resolve(renderRequest(tenant, principal, artifact), authenticated);
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            SourceRightsDecisionRef reference = rightsReference(allowed.evidence());
            var fresh = fixture.authority().revalidatePersistedDecision(reference, authenticated);

            assertThat(fresh.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(rightsReference(fresh.evidence())).isEqualTo(reference);
        }
    }

    @Test
    void persistedRightsReferenceRechecksRevocationAndSourceEpochAdvance() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-persisted-rights-revocation";
            String principal = "principal-a";
            var authenticated = authenticated(tenant, principal);
            fixture.administration().register(
                    renderRegister(tenant, principal, "artifact-revoked"), authenticated);
            fixture.administration().register(
                    renderRegister(tenant, principal, "artifact-epoch"), authenticated);
            var revokedDecision = fixture.authority().resolve(
                    renderRequest(tenant, principal, "artifact-revoked"), authenticated);
            var epochDecision = fixture.authority().resolve(
                    renderRequest(tenant, principal, "artifact-epoch"), authenticated);
            assertThat(revokedDecision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(epochDecision.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            SourceRightsDecisionRef revokedReference = rightsReference(revokedDecision.evidence());
            SourceRightsDecisionRef epochReference = rightsReference(epochDecision.evidence());
            fixture.administration().revoke(
                    tenant, "artifact-revoked", versionId(DIGEST), authenticated, "corr-persisted-revoke");
            advanceRevocationEpoch(fixture.state(), tenant, "artifact-epoch", versionId(DIGEST));

            assertThat(fixture.authority().revalidatePersistedDecision(revokedReference, authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
            assertThat(fixture.authority().revalidatePersistedDecision(epochReference, authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
        }
    }

    @Test
    void persistedRightsReferenceRejectsPrincipalSourceAndReferenceMismatches() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-persisted-rights-mismatch";
            String principal = "principal-a";
            var authenticated = authenticated(tenant, principal);
            fixture.administration().register(renderRegister(tenant, principal, "artifact-a"), authenticated);
            var allowed = fixture.authority().resolve(renderRequest(tenant, principal, "artifact-a"), authenticated);
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            SourceRightsDecisionRef reference = rightsReference(allowed.evidence());
            var authority = fixture.authority();

            var otherOperation = authority.resolve(
                    speechRequestForRenderPurpose(tenant, principal, "artifact-a"), authenticated);
            assertThat(otherOperation.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(authority.revalidatePersistedDecision(
                    rightsReference(otherOperation.evidence()), authenticated).status())
                    .as("a source-rights decision for another operation cannot authorize recorder rendering")
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

            assertThat(authority.revalidatePersistedDecision(
                    reference, authenticated(tenant, "other-principal")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(authority.revalidatePersistedDecision(
                    reference, authenticated("other-tenant", principal)).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

            List<SourceRightsDecisionRef> mismatches = List.of(
                    new SourceRightsDecisionRef("different-authority", reference.decisionId(),
                            reference.exactSourceArtifactVersionRef(), reference.purpose(), reference.verifiedAt(),
                            reference.expiresAt(), reference.revocationEpoch()),
                    new SourceRightsDecisionRef(reference.authorityId(), "missing-decision",
                            reference.exactSourceArtifactVersionRef(), reference.purpose(), reference.verifiedAt(),
                            reference.expiresAt(), reference.revocationEpoch()),
                    new SourceRightsDecisionRef(reference.authorityId(), reference.decisionId(),
                            new RenderSourceArtifactVersionRef(tenant, "other-artifact", versionId(DIGEST)),
                            reference.purpose(), reference.verifiedAt(), reference.expiresAt(),
                            reference.revocationEpoch()),
                    new SourceRightsDecisionRef(reference.authorityId(), reference.decisionId(),
                            reference.exactSourceArtifactVersionRef(), "dubbing", reference.verifiedAt(),
                            reference.expiresAt(), reference.revocationEpoch()),
                    new SourceRightsDecisionRef(reference.authorityId(), reference.decisionId(),
                            reference.exactSourceArtifactVersionRef(), reference.purpose(),
                            reference.verifiedAt().plusMillis(1), reference.expiresAt(), reference.revocationEpoch()),
                    new SourceRightsDecisionRef(reference.authorityId(), reference.decisionId(),
                            reference.exactSourceArtifactVersionRef(), reference.purpose(), reference.verifiedAt(),
                            reference.expiresAt().plusMillis(1), reference.revocationEpoch()),
                    new SourceRightsDecisionRef(reference.authorityId(), reference.decisionId(),
                            reference.exactSourceArtifactVersionRef(), reference.purpose(), reference.verifiedAt(),
                            reference.expiresAt(), reference.revocationEpoch() + 1));
            for (SourceRightsDecisionRef mismatch : mismatches) {
                assertThat(authority.revalidatePersistedDecision(mismatch, authenticated).status())
                        .as("mismatched persisted rights reference %s", mismatch)
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            }
        }
    }

    @Test
    void persistedRightsReferenceReturnsUnavailableWhenAuthorityIsUnavailable() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-persisted-rights-unavailable";
            String principal = "principal-a";
            var authenticated = authenticated(tenant, principal);
            fixture.administration().register(renderRegister(tenant, principal, "artifact-a"), authenticated);
            var allowed = fixture.authority().resolve(renderRequest(tenant, principal, "artifact-a"), authenticated);
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            SourceRightsDecisionRef reference = rightsReference(allowed.evidence());

            fixture.authority().close();

            assertThat(fixture.authority().revalidatePersistedDecision(reference, authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    @Test
    void revalidationRejectsCallerAlteredEvidenceAttribution() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-forged", "principal-a", "artifact-a"),
                    authenticated("tenant-forged", "principal-a"));
            var allowed = fixture.authority().resolve(
                    request("tenant-forged", "principal-a", "artifact-a"),
                    authenticated("tenant-forged", "principal-a"));
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            var original = allowed.evidence();
            for (EvidenceTampering tampering : EvidenceTampering.values()) {
                var revalidated = fixture.authority().revalidate(
                        request("tenant-forged", "principal-a", "artifact-a"),
                        tamper(original, tampering), authenticated("tenant-forged", "principal-a"));
                assertThat(revalidated.status())
                        .as("tampered %s must not revalidate", tampering)
                        .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
                assertThat(revalidated.evidence()).as("tampered %s evidence", tampering).isNull();
            }
            assertThat(decisionCount(fixture.state(), "tenant-forged")).isEqualTo(1);
        }
    }

    private static MediaSourceAuthorizationContracts.Evidence tamper(
            MediaSourceAuthorizationContracts.Evidence source, EvidenceTampering tampering) {
        String sourceOwnerId = source.sourceOwnerId();
        Set<String> allowedOperations = source.allowedOperations();
        Set<String> allowedRegions = source.allowedRegions();
        Set<ProviderDataRetention> allowedRetentions = source.allowedProviderRetentions();
        String policyDecisionId = source.policyDecisionId();
        String policyVersion = source.policyVersion();
        MediaSourceAuthorizationContracts.SourceKind sourceKind = source.sourceKind();
        MediaSourceAuthorizationContracts.HumanConsentDisposition consentDisposition =
                source.humanConsentDisposition();
        String consentDecisionId = source.consentDecisionId();
        String sourceClockEvidenceRef = source.sourceClockEvidenceRef();
        Instant verifiedAt = source.verifiedAt();
        Instant expiresAt = source.expiresAt();
        switch (tampering) {
            case SOURCE_OWNER -> sourceOwnerId = "unregistered-source-owner";
            case SCOPE -> {
                allowedOperations = Set.of("speech_to_text", "vision");
                allowedRegions = Set.of("local", "*");
                allowedRetentions = Set.of(ProviderDataRetention.NONE, ProviderDataRetention.PERSISTENT);
            }
            case POLICY_DECISION -> policyDecisionId = "fabricated-policy-decision";
            case POLICY_VERSION -> policyVersion = "fabricated-policy-version";
            case HUMAN_CONSENT -> {
                sourceKind = MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING;
                consentDisposition = MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED;
                consentDecisionId = "fabricated-consent-decision";
            }
            case SOURCE_CLOCK -> sourceClockEvidenceRef = "fabricated-source-clock";
            case VERIFIED_AT -> verifiedAt = verifiedAt.plusMillis(1);
            case EXPIRES_AT -> expiresAt = expiresAt.plusMillis(1);
        }
        return new MediaSourceAuthorizationContracts.Evidence(
                source.authorityId(), source.decisionId(), source.tenantId(), source.principalId(),
                sourceOwnerId, source.artifactId(), source.sourceVersion(), source.sourceSha256(),
                source.operation(), source.purpose(), source.providerId(), source.providerVersion(),
                source.processingBoundary(), source.processingRegion(), source.providerRetention(),
                allowedOperations, allowedRegions, allowedRetentions, source.rightsDecisionId(),
                policyDecisionId, policyVersion, sourceKind, consentDisposition, consentDecisionId,
                sourceClockEvidenceRef, source.revocationEpoch(), verifiedAt, expiresAt,
                source.sourceVersionId());
    }

    @Test
    void unregisteredOrOutOfScopeSourcesFailClosedWithoutDecisions() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-scope", "principal-a", "artifact-a"),
                    authenticated("tenant-scope", "principal-a"));
            assertThat(fixture.authority().resolve(
                    request("tenant-scope", "principal-a", "missing-artifact"),
                    authenticated("tenant-scope", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            // A different authenticated principal hits the registered record's scope and is denied.
            assertThat(fixture.authority().resolve(
                    request("tenant-scope", "another-principal", "artifact-a"),
                    authenticated("tenant-scope", "another-principal")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(fixture.authority().resolve(
                    request("tenant-scope", "principal-a", "artifact-a", "UNKNOWN_PURPOSE",
                            "denied-region", ProviderDataRetention.NONE),
                    authenticated("tenant-scope", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(fixture.authority().resolve(
                    new MediaSourceAuthorizationContracts.Request(
                            "tenant-scope", "principal-a", "artifact-a",
                            new ArtifactVersion("sha256:" + "b".repeat(64)), "b".repeat(64),
                            "SPEECH_TO_TEXT", "transcription", "provider-a", "v1",
                            ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE,
                            versionId("b".repeat(64))),
                    authenticated("tenant-scope", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(decisionCount(fixture.state(), "tenant-scope")).isZero();
        }
    }

    @Test
    void requestIdentityMismatchedToAuthenticatedCredentialIsDeniedWithoutEffects() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-mix", "principal-a", "artifact-a"),
                    authenticated("tenant-mix", "principal-a"));
            // A caller authenticated as one principal cannot resolve rights under another
            // principal's request identity, even for a record it legitimately owns.
            assertThat(fixture.authority().resolve(
                    request("tenant-mix", "principal-a", "artifact-a"),
                    authenticated("tenant-mix", "impostor-principal")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(fixture.authority().resolve(
                    request("tenant-mix", "principal-a", "artifact-a"),
                    authenticated("other-tenant", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            var allowed = fixture.authority().resolve(
                    request("tenant-mix", "principal-a", "artifact-a"),
                    authenticated("tenant-mix", "principal-a"));
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            // The same credential mismatch fails closed on revalidation of valid evidence.
            assertThat(fixture.authority().revalidate(
                    request("tenant-mix", "principal-a", "artifact-a"), allowed.evidence(),
                    authenticated("tenant-mix", "impostor-principal")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            // Only the single legitimately issued decision exists; denials wrote no durable row.
            assertThat(decisionCount(fixture.state(), "tenant-mix")).isEqualTo(1);
        }
    }

    @Test
    void registrationAndRevocationAreLockedToTheAuthenticatedSourceHolder() throws Exception {
        try (Fixture fixture = openFixture()) {
            assertThatThrownBy(() -> fixture.administration().register(
                    register("tenant-hold", "principal-a", "artifact-a"),
                    authenticated("tenant-hold", "impostor-principal")))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> fixture.administration().register(
                    register("tenant-hold", "principal-a", "artifact-a"),
                    authenticated("other-tenant", "principal-a")))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> fixture.administration().register(
                    register("tenant-hold", "principal-a", "artifact-a", DIGEST,
                            "not-the-authenticated-holder"),
                    authenticated("tenant-hold", "principal-a")))
                    .isInstanceOf(SecurityException.class);
            fixture.administration().register(register("tenant-hold", "principal-a", "artifact-a"),
                    authenticated("tenant-hold", "principal-a"));
            assertThatThrownBy(() -> fixture.administration().revoke(
                    "tenant-hold", "artifact-a", versionId(DIGEST),
                    authenticated("tenant-hold", "impostor-principal"), "corr-x"))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> fixture.administration().revoke(
                    "tenant-hold", "artifact-a", versionId(DIGEST),
                    authenticated("other-tenant", "principal-a"), "corr-x"))
                    .isInstanceOf(SecurityException.class);
            assertThat(fixture.administration().record(
                    "tenant-hold", "artifact-a", versionId(DIGEST)))
                    .hasValueSatisfying(record -> assertThat(record.revoked()).isFalse());
        }
    }

    @Test
    void revokedSourceFailsResolveAndRevalidateClosed() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-rev", "principal-a", "artifact-a"),
                    authenticated("tenant-rev", "principal-a"));
            var allowed = fixture.authority().resolve(request("tenant-rev", "principal-a", "artifact-a"),
                    authenticated("tenant-rev", "principal-a"));
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            var scope = request("tenant-rev", "principal-a", "artifact-a");
            try (Connection connection = fixture.state().connection()) {
                connection.setAutoCommit(false);
                assertThat(fixture.authority().lockCurrentEvidence(connection, scope, allowed.evidence()))
                        .isEqualTo(allowed.evidence().expiresAt());
                connection.rollback();
            }
            var revoked = fixture.administration().revoke(
                    "tenant-rev", "artifact-a", versionId(DIGEST),
                    authenticated("tenant-rev", "principal-a"), "corr-1");
            assertThat(revoked).isPresent();
            assertThat(revoked.get().revocationEpoch()).isEqualTo(1);
            try (Connection connection = fixture.state().connection()) {
                connection.setAutoCommit(false);
                assertThatThrownBy(() -> fixture.authority().lockCurrentEvidence(connection, scope, allowed.evidence()))
                        .isInstanceOf(SecurityException.class);
                connection.rollback();
            }
            assertThat(fixture.authority().resolve(
                    request("tenant-rev", "principal-a", "artifact-a"),
                    authenticated("tenant-rev", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
            assertThat(fixture.authority().revalidate(
                    request("tenant-rev", "principal-a", "artifact-a"), allowed.evidence(),
                    authenticated("tenant-rev", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);

            var foreign = fixture.authority().revalidate(request("tenant-rev", "principal-b", "artifact-a"),
                    allowed.evidence(), authenticated("tenant-rev", "principal-b"));
            assertThat(foreign.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(foreign.evidence()).isNull();
            var altered = fixture.authority().revalidate(scope, tamper(allowed.evidence(), EvidenceTampering.EXPIRES_AT),
                    authenticated("tenant-rev", "principal-a"));
            assertThat(altered.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(altered.evidence()).isNull();
        }
    }

    @Test
    void revocationCommittedWhileSharedPolicyEvaluatesWithholdsRevalidatedEvidence() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-revoke-during-policy";
            String principal = "principal-a";
            String artifact = "artifact-a";
            var actor = authenticated(tenant, principal);
            var exact = request(tenant, principal, artifact);
            fixture.administration().register(register(tenant, principal, artifact), actor);
            var original = fixture.authority().resolve(exact, actor);
            assertThat(original.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            fixture.engine().beforeNextDecision.set(() -> {
                var revoked = fixture.administration().revoke(tenant, artifact, versionId(DIGEST),
                        actor, "revoked-during-policy-evaluation");
                assertThat(revoked).isPresent();
            });
            var checked = fixture.authority().revalidate(exact, original.evidence(), actor);

            assertThat(fixture.engine().beforeNextDecision.get()).isNull();
            assertThat(checked.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
            assertThat(checked.evidence()).isNull();
            assertThat(decisionCount(fixture.state(), tenant)).isEqualTo(1);
        }
    }

    @Test
    void humanSourceUsesCanonicalGrantedConsentScope() throws Exception {
        try (Fixture fixture = openFixture(); var administration = new PostgresqlMediaConsentAdministration()) {
            String tenant = "tenant-canonical-consent";
            String principal = "principal-a";
            var consent = administration.grant(new com.ghatana.media.runtime.MediaConsentAdministration.GrantRequest(
                    tenant, principal, "grant-canonical", "trace", "test-policy", Set.of("transcription"),
                    Set.of("local"), true, false, null)).record();
            fixture.administration().register(humanRegister(tenant, principal, "artifact-a", consent.consentId()),
                    authenticated(tenant, principal));
            assertThat(fixture.authority().resolve(request(tenant, principal, "artifact-a"),
                    authenticated(tenant, principal)).status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            var commaScope = administration.grant(new com.ghatana.media.runtime.MediaConsentAdministration.GrantRequest(
                    tenant, principal, "grant-comma", "trace", "test-policy", Set.of("captioning,transcription"),
                    Set.of("local"), true, false, null)).record();
            fixture.administration().register(humanRegister(tenant, principal, "artifact-b", commaScope.consentId()),
                    authenticated(tenant, principal));
            assertThat(fixture.authority().resolve(request(tenant, principal, "artifact-b"),
                    authenticated(tenant, principal)).status()).isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        }
    }

    @Test
    void humanSourceRequiresLiveConsentAtAdmissionAndRevalidation() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(humanRegister("tenant-human", "principal-a", "artifact-human", "consent-human"),
                    authenticated("tenant-human", "principal-a"));
            var request = request("tenant-human", "principal-a", "artifact-human");

            // The source record's consent ID is only a lookup reference. It is not consent evidence.
            assertThat(fixture.authority().resolve(request, authenticated("tenant-human", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(decisionCount(fixture.state(), "tenant-human")).isZero();

            seedConsent(fixture.state(), "tenant-human", "consent-human", "principal-a",
                    "transcription", "local", Instant.now().minusSeconds(10).toEpochMilli(),
                    Instant.now().plusSeconds(300).toEpochMilli(), null, true, false);
            var allowed = fixture.authority().resolve(request, authenticated("tenant-human", "principal-a"));
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);

            // A live consent under another purpose cannot authorize this source operation.
            replaceConsentPurpose(fixture.state(), "tenant-human", "consent-human", "dubbing");
            assertThat(fixture.authority().revalidate(request, allowed.evidence(),
                    authenticated("tenant-human", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

            replaceConsentPurpose(fixture.state(), "tenant-human", "consent-human", "transcription");
            expireConsent(fixture.state(), "tenant-human", "consent-human");
            assertThat(fixture.authority().revalidate(request, allowed.evidence(),
                    authenticated("tenant-human", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.STALE);
            restoreConsentExpiry(fixture.state(), "tenant-human", "consent-human");
            var refreshed = fixture.authority().resolve(request, authenticated("tenant-human", "principal-a"));
            assertThat(refreshed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            revokeConsent(fixture.state(), "tenant-human", "consent-human");
            assertThat(fixture.authority().revalidate(request, refreshed.evidence(),
                    authenticated("tenant-human", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
        }
    }

    @Test
    void humanConsentMustMatchTenantPrincipalAndRegionWithoutCreatingDecisionOnDenial() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(humanRegister("tenant-consent-scope", "principal-a", "artifact-a", "consent-a"),
                    authenticated("tenant-consent-scope", "principal-a"));
            seedConsent(fixture.state(), "tenant-consent-scope", "consent-a", "another-principal",
                    "transcription", "local", Instant.now().minusSeconds(10).toEpochMilli(),
                    Instant.now().plusSeconds(300).toEpochMilli(), null, true, false);
            assertThat(fixture.authority().resolve(
                    request("tenant-consent-scope", "principal-a", "artifact-a"),
                    authenticated("tenant-consent-scope", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);

            seedConsent(fixture.state(), "tenant-consent-scope", "consent-a", "principal-a",
                    "transcription", "eu", Instant.now().minusSeconds(10).toEpochMilli(),
                    Instant.now().plusSeconds(300).toEpochMilli(), null, true, false);
            assertThat(fixture.authority().resolve(
                    request("tenant-consent-scope", "principal-a", "artifact-a"),
                    authenticated("tenant-consent-scope", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(decisionCount(fixture.state(), "tenant-consent-scope")).isZero();
        }
    }

    @Test
    void humanConsentWithoutExternalPermissionCannotAuthorizeExternalProviderDisclosure() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(humanRegister(
                    "tenant-external-consent", "principal-a", "artifact-a", "consent-a"),
                    authenticated("tenant-external-consent", "principal-a"));
            seedConsent(fixture.state(), "tenant-external-consent", "consent-a", "principal-a",
                    "transcription", "local", Instant.now().minusSeconds(10).toEpochMilli(),
                    Instant.now().plusSeconds(300).toEpochMilli(), null, false, false);
            var request = new MediaSourceAuthorizationContracts.Request(
                    "tenant-external-consent", "principal-a", "artifact-a",
                    new ArtifactVersion("sha256:" + DIGEST), DIGEST, "SPEECH_TO_TEXT", "transcription",
                    "provider-a", "v1", ProcessingBoundary.EXTERNAL, "local", ProviderDataRetention.NONE,
                    versionId(DIGEST));

            assertThat(fixture.authority().resolve(request,
                    authenticated("tenant-external-consent", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(decisionCount(fixture.state(), "tenant-external-consent")).isZero();
        }
    }

    @Test
    void expiredAndPolicyDeniedSourcesNeverProduceEvidence() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-exp", "principal-a", "artifact-a"),
                    authenticated("tenant-exp", "principal-a"));
            fixture.engine().outcome.set(PolicyDecisionOutcome.DENY);
            assertThat(fixture.authority().resolve(
                    request("tenant-exp", "principal-a", "artifact-a"),
                    authenticated("tenant-exp", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            fixture.engine().outcome.set(null);
            fixture.engine().throwOnEvaluate.set(true);
            assertThat(fixture.authority().resolve(
                    request("tenant-exp", "principal-a", "artifact-a"),
                    authenticated("tenant-exp", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            expireRecord(fixture.state(), "tenant-exp", "artifact-a");
            fixture.engine().throwOnEvaluate.set(false);
            assertThat(fixture.authority().resolve(
                    request("tenant-exp", "principal-a", "artifact-a"),
                    authenticated("tenant-exp", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.STALE);
            assertThat(decisionCount(fixture.state(), "tenant-exp")).isZero();
        }
    }

    @Test
    void mismatchedSharedPolicyTargetCannotIssueSourceRightsEvidence() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-policy-binding", "principal-a", "artifact-a"),
                    authenticated("tenant-policy-binding", "principal-a"));
            fixture.engine().targetIdOverride.set("different-artifact");

            var decision = fixture.authority().resolve(
                    request("tenant-policy-binding", "principal-a", "artifact-a"),
                    authenticated("tenant-policy-binding", "principal-a"));

            assertThat(decision.status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            assertThat(decision.evidence()).isNull();
            assertThat(decisionCount(fixture.state(), "tenant-policy-binding")).isZero();
        }
    }

    @Test
    void revalidationDetectsMismatchedOrExpiredDecisions() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-mis", "principal-a", "artifact-a"),
                    authenticated("tenant-mis", "principal-a"));
            fixture.administration().register(register("tenant-mis", "principal-a", "artifact-b",
                    "b".repeat(64)), authenticated("tenant-mis", "principal-a"));
            var allowed = fixture.authority().resolve(request("tenant-mis", "principal-a", "artifact-a"),
                    authenticated("tenant-mis", "principal-a"));
            assertThat(allowed.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(fixture.authority().revalidate(
                    request("tenant-mis", "principal-a", "artifact-b", "b".repeat(64)),
                    allowed.evidence(), authenticated("tenant-mis", "principal-a")).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
        }
    }

    @Test
    void currentRecordsReturnsEveryArtifactVersionIncludingRevokedForStatusMapping() throws Exception {
        try (Fixture fixture = openFixture()) {
            fixture.administration().register(register("tenant-list", "principal-a", "artifact-a"),
                    authenticated("tenant-list", "principal-a"));
            fixture.administration().register(register("tenant-list", "principal-a", "artifact-a",
                    "c".repeat(64)), authenticated("tenant-list", "principal-a"));
            fixture.administration().register(register("tenant-list", "principal-a", "artifact-b",
                    "d".repeat(64)), authenticated("tenant-list", "principal-a"));

            var listed = fixture.administration().currentRecords("tenant-list", "artifact-a");
            assertThat(listed).hasSize(2);
            assertThat(listed.get(0).registeredAt())
                    .isAfterOrEqualTo(listed.get(1).registeredAt());
            assertThat(listed.stream().map(MediaSourceRightsAdministration.SourceRecord::sourceVersion))
                    .containsExactlyInAnyOrder(versionId(DIGEST), versionId("c".repeat(64)));

            // Revoked rows stay visible so a resolver can distinguish REVOKED from DENIED.
            fixture.administration().revoke("tenant-list", "artifact-a",
                    versionId("c".repeat(64)), authenticated("tenant-list", "principal-a"), "corr-l1");
            var afterRevoke = fixture.administration().currentRecords("tenant-list", "artifact-a");
            assertThat(afterRevoke).hasSize(2);
            assertThat(afterRevoke.stream()
                    .filter(r -> r.sourceVersion().equals(versionId("c".repeat(64))))
                    .findFirst().orElseThrow().revoked()).isTrue();
            assertThat(afterRevoke.stream()
                    .filter(r -> r.sourceVersion().equals(versionId(DIGEST)))
                    .findFirst().orElseThrow().revoked()).isFalse();

            assertThat(fixture.administration().currentRecords("tenant-list", "missing")).isEmpty();
            assertThat(fixture.administration().currentRecords("other-tenant", "artifact-a")).isEmpty();
        }
    }

    @Test
    void sameDigestOpaqueVersionsCoexistAndResolveAndRevokeIndependently() throws Exception {
        try (Fixture fixture = openFixture()) {
            var authenticated = authenticated("tenant-version-identity", "principal-a");
            fixture.administration().register(
                    register("tenant-version-identity", "principal-a", "artifact-a", VERSION_A, DIGEST,
                            "principal-a"),
                    authenticated);
            fixture.administration().register(
                    register("tenant-version-identity", "principal-a", "artifact-a", VERSION_B, DIGEST,
                            "principal-a"),
                    authenticated);

            assertThat(fixture.administration().currentRecords("tenant-version-identity", "artifact-a"))
                    .extracting(MediaSourceRightsAdministration.SourceRecord::sourceVersion)
                    .containsExactlyInAnyOrder(VERSION_A, VERSION_B);

            var requestA = request("tenant-version-identity", "principal-a", "artifact-a", VERSION_A, DIGEST);
            var requestB = request("tenant-version-identity", "principal-a", "artifact-a", VERSION_B, DIGEST);
            var allowedA = fixture.authority().resolve(requestA, authenticated);
            var allowedB = fixture.authority().resolve(requestB, authenticated);
            assertThat(allowedA.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(allowedB.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(allowedA.evidence().sourceVersionId()).isEqualTo(VERSION_A);
            assertThat(allowedB.evidence().sourceVersionId()).isEqualTo(VERSION_B);

            assertThat(fixture.administration().revoke(
                    "tenant-version-identity", "artifact-a", VERSION_A, authenticated, "corr-version-a"))
                    .hasValueSatisfying(record -> assertThat(record.revocationEpoch()).isEqualTo(1));
            assertThat(fixture.authority().resolve(requestA, authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
            assertThat(fixture.authority().resolve(requestB, authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(fixture.authority().revalidate(requestB, allowedB.evidence(), authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(fixture.authority().revalidate(requestA, allowedA.evidence(), authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.REVOKED);
        }
    }

    @Test
    void maximumLengthOpaqueVersionPersistsSeparatelyFromDigestInSourceAndDecisionRows() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-source-version-max";
            String principal = "principal-a";
            String artifact = "artifact-max-version";
            String versionId = "v" + "x".repeat(127);
            var actor = authenticated(tenant, principal);
            fixture.administration().register(
                    register(tenant, principal, artifact, versionId, DIGEST, principal), actor);

            assertThat(fixture.administration().record(tenant, artifact, versionId))
                    .hasValueSatisfying(record -> {
                        assertThat(record.sourceVersion()).isEqualTo(versionId);
                        assertThat(record.sourceSha256()).isEqualTo(DIGEST);
                    });
            var resolved = fixture.authority().resolve(
                    request(tenant, principal, artifact, versionId, DIGEST), actor);
            assertThat(resolved.status()).isEqualTo(MediaSourceAuthorizationContracts.Status.ALLOWED);
            assertThat(sourceVersionForDecision(fixture.state(), tenant, resolved.evidence().decisionId()))
                    .isEqualTo(versionId);
        }
    }

    @Test
    void historicalDigestRowsRemainUnmappedAndFailClosedForOpaqueVersionIds() throws Exception {
        try (Fixture fixture = openFixture()) {
            String tenant = "tenant-legacy-source-version";
            String artifact = "artifact-a";
            String legacyVersion = "sha256:" + DIGEST;
            String legacyDecisionId = "legacy-digest-decision";
            insertLegacySourceRecord(fixture.state(), tenant, artifact, legacyVersion);
            insertLegacyDecision(fixture.state(), tenant, artifact, legacyVersion, legacyDecisionId);

            assertThat(fixture.administration().record(tenant, artifact, legacyVersion))
                    .hasValueSatisfying(record -> assertThat(record.legacyDigestOnly()).isTrue());
            assertThat(fixture.administration().record(tenant, artifact, VERSION_A)).isEmpty();
            assertThat(fixture.administration().currentRecords(tenant, artifact))
                    .singleElement()
                    .satisfies(record -> {
                        assertThat(record.sourceVersion()).isEqualTo(legacyVersion);
                        assertThat(record.sourceSha256()).isEqualTo(DIGEST);
                        assertThat(record.legacyDigestOnly()).isTrue();
                    });

            var request = request(tenant, "principal-a", artifact, VERSION_A, DIGEST);
            var authenticated = authenticated(tenant, "principal-a");
            assertThat(fixture.authority().resolve(request, authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.DENIED);
            assertThat(fixture.authority().revalidate(request,
                    historicalEvidence(request, legacyDecisionId), authenticated).status())
                    .isEqualTo(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            assertThat(sourceVersionForDecision(fixture.state(), tenant, legacyDecisionId))
                    .isEqualTo(legacyVersion);
        }
    }

    private static MediaSourceAuthorizationContracts.Request request(
            String tenant, String principal, String artifact) {
        return request(tenant, principal, artifact, "transcription", "local", ProviderDataRetention.NONE);
    }

    private static MediaSourceAuthorizationContracts.Request operationPurposeRequest(
            String tenant, String principal, String artifact, String operation, String purpose) {
        return new MediaSourceAuthorizationContracts.Request(
                tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                operation, purpose, "provider-a", "v1", ProcessingBoundary.LOCAL,
                "local", ProviderDataRetention.NONE, versionId(DIGEST));
    }

    private static MediaSourceAuthorizationContracts.Request renderRequest(
            String tenant, String principal, String artifact) {
        return new MediaSourceAuthorizationContracts.Request(
                tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                RenderSubmissionSnapshot.OPERATION_REF, "recorder-final-render", "provider-a", "v1",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, versionId(DIGEST));
    }

    private static MediaSourceAuthorizationContracts.Request speechRequestForRenderPurpose(
            String tenant, String principal, String artifact) {
        return new MediaSourceAuthorizationContracts.Request(
                tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                "SPEECH_TO_TEXT", "recorder-final-render", "provider-a", "v1",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, versionId(DIGEST));
    }

    private static MediaSourceAuthorizationContracts.Request request(
            String tenant, String principal, String artifact,
            String purpose, String region, ProviderDataRetention retention) {
        return new MediaSourceAuthorizationContracts.Request(
                tenant, principal, artifact, new ArtifactVersion("sha256:" + DIGEST), DIGEST,
                "SPEECH_TO_TEXT", purpose, "provider-a", "v1",
                ProcessingBoundary.LOCAL, region, retention, versionId(DIGEST));
    }

    private static MediaSourceAuthorizationContracts.Request request(
            String tenant, String principal, String artifact, String digest) {
        return request(tenant, principal, artifact, versionId(digest), digest);
    }

    private static MediaSourceAuthorizationContracts.Request request(
            String tenant, String principal, String artifact, String sourceVersionId, String digest) {
        return new MediaSourceAuthorizationContracts.Request(
                tenant, principal, artifact, new ArtifactVersion("sha256:" + digest), digest,
                "SPEECH_TO_TEXT", "transcription", "provider-a", "v1",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, sourceVersionId);
    }

    private static MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated(
            String tenant, String principal) {
        return new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                tenant, principal, Instant.now());
    }

    private static SourceRightsDecisionRef rightsReference(MediaSourceAuthorizationContracts.Evidence evidence) {
        return new SourceRightsDecisionRef(
                evidence.authorityId(), evidence.decisionId(),
                new RenderSourceArtifactVersionRef(
                        evidence.tenantId(), evidence.artifactId(), evidence.sourceVersionId()),
                evidence.purpose(), evidence.verifiedAt(), evidence.expiresAt(), evidence.revocationEpoch());
    }

    private static void advanceRevocationEpoch(
            MediaAwsPostgresqlRuntimeState state, String tenant, String artifact, String sourceVersion)
            throws Exception {
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE media_source_records SET revocation_epoch=revocation_epoch+1 "
                             + "WHERE tenant_id=? AND artifact_id=? AND source_version=?")) {
            statement.setString(1, tenant);
            statement.setString(2, artifact);
            statement.setString(3, sourceVersion);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static RegisterRequest register(String tenant, String principal, String artifact) {
        return register(tenant, principal, artifact, DIGEST);
    }

    private static RegisterRequest renderRegister(String tenant, String principal, String artifact) {
        return new RegisterRequest(
                tenant, principal, artifact, versionId(DIGEST), DIGEST, principal,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of(RenderSubmissionSnapshot.OPERATION_REF, "speech_to_text"),
                Set.of("recorder-final-render"), Set.of("local"), Set.of(ProviderDataRetention.NONE),
                "source-clock-ref-render", "provenance://record/render", Instant.now().plus(Duration.ofHours(1)),
                "corr-render-register");
    }

    private static RegisterRequest referenceRegister(String tenant, String principal, String artifact) {
        return new RegisterRequest(
                tenant, principal, artifact, versionId(DIGEST), DIGEST, principal,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of(MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION),
                Set.of(MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "source-clock-ref-reference", "provenance://reference/1",
                Instant.now().plus(Duration.ofHours(1)), "corr-reference-register", "source-workspace-a");
    }

    private static RegisterRequest workspaceProcessingRegister(
            String tenant, String principal, String artifact, String sourceWorkspaceId) {
        return new RegisterRequest(
                tenant, principal, artifact, versionId(DIGEST), DIGEST, principal,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of(MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION),
                Set.of(MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "source-clock-ref-project-processing",
                "provenance://project-processing/1", Instant.now().plus(Duration.ofHours(1)),
                "corr-project-processing-register", sourceWorkspaceId);
    }

    private static MediaSourceAuthorizationContracts.Request workspaceProcessingRequest(
            String tenant, String principal, String artifact,
            MediaSourceAuthorizationContracts.WorkspaceProcessingBinding context) {
        return new MediaSourceAuthorizationContracts.Request(
                tenant, principal, artifact, ArtifactVersion.fromSha256(DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PROVIDER_VERSION,
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, versionId(DIGEST),
                MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING, null, context);
    }

    private static MediaSourceAuthorizationContracts.Request referenceRequest(
            String tenant, String principal, String artifact,
            MediaSourceAuthorizationContracts.ProjectReferenceBinding context) {
        return new MediaSourceAuthorizationContracts.Request(
                tenant, principal, artifact, ArtifactVersion.fromSha256(DIGEST), DIGEST,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE, "", "",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, versionId(DIGEST),
                MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE, context);
    }

    private static RegisterRequest register(String tenant, String principal, String artifact, String digest) {
        return register(tenant, principal, artifact, digest, principal);
    }

    private static RegisterRequest register(
            String tenant, String principal, String artifact, String digest, String sourceOwnerId) {
        return register(tenant, principal, artifact, versionId(digest), digest, sourceOwnerId);
    }

    private static RegisterRequest register(
            String tenant, String principal, String artifact,
            String sourceVersionId, String digest, String sourceOwnerId) {
        return new RegisterRequest(
                tenant, principal, artifact, sourceVersionId, digest, sourceOwnerId,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "source-clock-ref-1", "provenance://record/1",
                Instant.now().plus(Duration.ofHours(1)), "corr-register");
    }

    private static RegisterRequest humanRegister(String tenant, String principal, String artifact, String consentId) {
        return new RegisterRequest(tenant, principal, artifact, versionId(DIGEST), DIGEST, principal,
                MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED, consentId,
                Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "source-clock-ref-1", "provenance://human/1",
                Instant.now().plus(Duration.ofHours(1)), "corr-human-register");
    }

    private static String versionId(String digest) {
        return "av1_source_" + digest.substring(0, 16);
    }

    private static String scopedJdbcUrl(String schema) {
        String base = POSTGRES.getJdbcUrl();
        return base + (base.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static void createSchema(String schema) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                     POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
    }

    private static MediaSourceAuthorizationContracts.Evidence historicalEvidence(
            MediaSourceAuthorizationContracts.Request request, String decisionId) {
        Instant verifiedAt = Instant.now();
        return new MediaSourceAuthorizationContracts.Evidence(
                "postgresql-media-source-authorization", decisionId, request.tenantId(),
                request.principalId(), request.principalId(), request.artifactId(),
                request.sourceVersion(), request.sourceSha256(), request.operation(), request.purpose(),
                request.providerId(), request.providerVersion(), request.processingBoundary(),
                request.processingRegion(), request.providerRetention(), Set.of("speech_to_text"),
                Set.of("local"), Set.of(ProviderDataRetention.NONE), decisionId,
                "policy-decision-legacy", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "source-clock-ref-legacy", 0, verifiedAt, verifiedAt.plus(Duration.ofHours(1)),
                request.sourceVersionId());
    }

    private static void insertLegacySourceRecord(
            MediaAwsPostgresqlRuntimeState state, String tenant, String artifact, String legacyVersion)
            throws Exception {
        insertLegacySourceRecord(state, tenant, artifact, legacyVersion,
                Set.of("speech_to_text"), Set.of("transcription"));
    }

    private static void insertLegacySourceRecord(
            MediaAwsPostgresqlRuntimeState state, String tenant, String artifact, String legacyVersion,
            Set<String> operations, Set<String> purposes) throws Exception {
        try (Connection connection = state.connection()) {
            insertLegacySourceRecord(connection, tenant, artifact, legacyVersion, "principal-a", operations, purposes);
        }
    }

    private static void insertLegacySourceRecord(
            Connection connection, String tenant, String artifact, String legacyVersion, String principal,
            Set<String> operations, Set<String> purposes) throws Exception {
        long now = System.currentTimeMillis();
        try (PreparedStatement s = connection.prepareStatement("""
                INSERT INTO media_source_records
                  (tenant_id,artifact_id,source_version,source_sha256,principal_id,source_owner_id,
                   source_kind,human_consent_disposition,consent_decision_id,allowed_operations_csv,
                   allowed_purposes_csv,allowed_regions_csv,allowed_provider_retentions_csv,
                   source_clock_evidence_ref,provenance_ref,registered_by,registered_at,expires_at,
                   revocation_epoch,revoked_at)
                VALUES (?,?,?,?,?,?,'ORIGINAL_NONHUMAN','NOT_APPLICABLE_HUMAN_CONSENT','',
                        ?,?,'local','NONE','legacy-clock','provenance://legacy',?,?,?,0,NULL)
                """)) {
            s.setString(1, tenant);
            s.setString(2, artifact);
            s.setString(3, legacyVersion);
            s.setString(4, DIGEST);
            s.setString(5, principal);
            s.setString(6, principal);
            s.setString(7, String.join(",", operations));
            s.setString(8, String.join(",", purposes));
            s.setString(9, principal);
            s.setLong(10, now);
            s.setLong(11, now + Duration.ofHours(1).toMillis());
            s.executeUpdate();
        }
    }

    private static void insertLegacyDecision(
            MediaAwsPostgresqlRuntimeState state, String tenant, String artifact,
            String legacyVersion, String decisionId) throws Exception {
        long now = System.currentTimeMillis();
        try (Connection c = state.connection(); PreparedStatement s = c.prepareStatement("""
                INSERT INTO media_source_rights_decisions
                  (tenant_id,decision_id,artifact_id,source_version,principal_id,source_owner_id,
                   operation,purpose,provider_id,provider_version,processing_boundary,processing_region,
                   provider_retention,policy_decision_id,policy_version,revocation_epoch,decided_at,
                   expires_at,revoked_at)
                VALUES (?,?,?,?,?,?,'SPEECH_TO_TEXT','transcription','provider-a','v1','LOCAL','local',
                        'NONE','policy-decision-legacy','policy-v1',0,?,?,NULL)
                """)) {
            s.setString(1, tenant);
            s.setString(2, decisionId);
            s.setString(3, artifact);
            s.setString(4, legacyVersion);
            s.setString(5, "principal-a");
            s.setString(6, "principal-a");
            s.setLong(7, now);
            s.setLong(8, now + Duration.ofHours(1).toMillis());
            s.executeUpdate();
        }
    }

    private static String sourceVersionForDecision(
            MediaAwsPostgresqlRuntimeState state, String tenant, String decisionId) throws Exception {
        try (Connection c = state.connection(); PreparedStatement s = c.prepareStatement(
                "SELECT source_version FROM media_source_rights_decisions WHERE tenant_id=? AND decision_id=?")) {
            s.setString(1, tenant);
            s.setString(2, decisionId);
            try (var row = s.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getString(1);
            }
        }
    }

    private static void seedConsent(MediaAwsPostgresqlRuntimeState state, String tenant, String consentId,
            String principal, String purpose, String region, long grantedAt, long expiresAt,
            Long revokedAt, boolean externalAllowed, boolean biometricAllowed) throws Exception {
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO media_consents
                  (tenant_id,consent_id,principal_id,purposes_csv,allowed_regions_csv,
                   external_processing_allowed,biometric_processing_allowed,granted_at,expires_at,revoked_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,1)
                ON CONFLICT (tenant_id,consent_id) DO UPDATE SET
                  principal_id=EXCLUDED.principal_id,purposes_csv=EXCLUDED.purposes_csv,
                  allowed_regions_csv=EXCLUDED.allowed_regions_csv,
                  external_processing_allowed=EXCLUDED.external_processing_allowed,
                  biometric_processing_allowed=EXCLUDED.biometric_processing_allowed,
                  granted_at=EXCLUDED.granted_at,expires_at=EXCLUDED.expires_at,revoked_at=EXCLUDED.revoked_at,
                  version=media_consents.version+1
                """)) {
            statement.setString(1, tenant);
            statement.setString(2, consentId);
            statement.setString(3, principal);
            statement.setString(4, purpose);
            statement.setString(5, region);
            statement.setBoolean(6, externalAllowed);
            statement.setBoolean(7, biometricAllowed);
            statement.setLong(8, grantedAt);
            statement.setLong(9, expiresAt);
            if (revokedAt == null) statement.setNull(10, java.sql.Types.BIGINT);
            else statement.setLong(10, revokedAt);
            statement.executeUpdate();
        }
    }

    private static void replaceConsentPurpose(MediaAwsPostgresqlRuntimeState state, String tenant,
            String consentId, String purpose) throws Exception {
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE media_consents SET purposes_csv=? WHERE tenant_id=? AND consent_id=?")) {
            statement.setString(1, purpose);
            statement.setString(2, tenant);
            statement.setString(3, consentId);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static void revokeConsent(MediaAwsPostgresqlRuntimeState state, String tenant, String consentId)
            throws Exception {
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE media_consents SET revoked_at=? WHERE tenant_id=? AND consent_id=?")) {
            statement.setLong(1, Instant.now().toEpochMilli());
            statement.setString(2, tenant);
            statement.setString(3, consentId);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static void expireConsent(MediaAwsPostgresqlRuntimeState state, String tenant, String consentId)
            throws Exception {
        setConsentExpiry(state, tenant, consentId, Instant.now().minusSeconds(1).toEpochMilli());
    }

    private static void restoreConsentExpiry(MediaAwsPostgresqlRuntimeState state, String tenant, String consentId)
            throws Exception {
        setConsentExpiry(state, tenant, consentId, Instant.now().plusSeconds(300).toEpochMilli());
    }

    private static void setConsentExpiry(MediaAwsPostgresqlRuntimeState state, String tenant,
            String consentId, long expiresAt) throws Exception {
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE media_consents SET expires_at=? WHERE tenant_id=? AND consent_id=?")) {
            statement.setLong(1, expiresAt);
            statement.setString(2, tenant);
            statement.setString(3, consentId);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static void setSourceRecordCsv(MediaAwsPostgresqlRuntimeState state, String tenant,
            String artifact, String column, String value) throws Exception {
        if (!Set.of("allowed_operations_csv", "allowed_purposes_csv").contains(column)) {
            throw new IllegalArgumentException("unsupported source record column");
        }
        try (Connection connection = state.connection(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE media_source_records SET " + column + "=? WHERE tenant_id=? AND artifact_id=?")) {
            statement.setString(1, value);
            statement.setString(2, tenant);
            statement.setString(3, artifact);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static long decisionCount(MediaAwsPostgresqlRuntimeState state, String tenant)
            throws Exception {
        try (Connection c = state.connection(); PreparedStatement s = c.prepareStatement(
                "SELECT COUNT(*) FROM media_source_rights_decisions WHERE tenant_id=?")) {
            s.setString(1, tenant);
            try (var row = s.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        }
    }

    private static void expireRecord(MediaAwsPostgresqlRuntimeState state, String tenant, String artifact)
            throws Exception {
        try (Connection c = state.connection(); PreparedStatement s = c.prepareStatement(
                "UPDATE media_source_records SET expires_at=? WHERE tenant_id=? AND artifact_id=?")) {
            s.setLong(1, System.currentTimeMillis() - 1000);
            s.setString(2, tenant);
            s.setString(3, artifact);
            assertThat(s.executeUpdate()).isEqualTo(1);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final AutoCloseable installed;
        private final MediaAwsPostgresqlRuntimeState state;
        private final FakePolicyEngine engine;
        private final PostgresqlMediaSourceRightsAdministration administration;
        private final PostgresqlMediaSourceAuthorizationAuthority authority;

        Fixture(AutoCloseable installed, MediaAwsPostgresqlRuntimeState state, FakePolicyEngine engine,
                PostgresqlMediaSourceRightsAdministration administration,
                PostgresqlMediaSourceAuthorizationAuthority authority) {
            this.installed = installed;
            this.state = state;
            this.engine = engine;
            this.administration = administration;
            this.authority = authority;
        }

        MediaAwsPostgresqlRuntimeState state() { return state; }
        FakePolicyEngine engine() { return engine; }
        PostgresqlMediaSourceRightsAdministration administration() { return administration; }
        PostgresqlMediaSourceAuthorizationAuthority authority() { return authority; }

        @Override public void close() throws Exception {
            authority.close();
            administration.close();
            state.release();
            installed.close();
        }
    }

    private static Fixture openFixture() throws Exception {
        String bucket = "media-source-rights-" + UUID.randomUUID().toString().replace("-", "");
        try (S3Client client = S3Client.builder().endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        AutoCloseable installed = MediaAwsPostgresqlRuntimeState.installForTesting(environment(bucket));
        MediaAwsPostgresqlRuntimeState state = MediaAwsPostgresqlRuntimeState.acquire();
        FakePolicyEngine engine = new FakePolicyEngine();
        return new Fixture(installed, state, engine,
                new PostgresqlMediaSourceRightsAdministration(state),
                new PostgresqlMediaSourceAuthorizationAuthority(state, engine, "policy-v1"));
    }

    private static Map<String, String> environment(String bucket) {
        Map<String, String> env = new HashMap<>();
        env.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        env.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        env.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        env.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_SOURCE_DB_PASSWORD");
        env.put("MEDIA_SOURCE_DB_PASSWORD", POSTGRES.getPassword());
        env.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        env.put("MEDIA_S3_BUCKET", bucket);
        env.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        env.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpoint().toString());
        env.put("MEDIA_S3_PATH_STYLE", "true");
        env.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_ACCESS");
        env.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_SECRET");
        env.put("MEDIA_ACCESS", LOCALSTACK.getAccessKey());
        env.put("MEDIA_SECRET", LOCALSTACK.getSecretKey());
        return env;
    }

    private static final class FakePolicyEngine implements PolicyEngine {
        private final AtomicReference<PolicyDecisionOutcome> outcome = new AtomicReference<>(PolicyDecisionOutcome.ALLOW);
        private final AtomicReference<Boolean> throwOnEvaluate = new AtomicReference<>(false);
        private final AtomicReference<String> targetIdOverride = new AtomicReference<>();
        private final AtomicReference<Map.Entry<String, String>> attributeOverride = new AtomicReference<>();
        private final AtomicReference<String> currentPolicyVersion = new AtomicReference<>("policy-v1");
        private final AtomicReference<Runnable> beforeNextDecision = new AtomicReference<>();
        private final AtomicReference<PolicyEvaluationRequest> lastRequest = new AtomicReference<>();
        private final List<PolicyEvaluationRequest> requests = new CopyOnWriteArrayList<>();

        @Override public CompletionStage<PolicyDecisionRecord> evaluate(PolicyEvaluationRequest request) {
            lastRequest.set(request);
            requests.add(request);
            if (throwOnEvaluate.get()) throw new IllegalStateException("policy engine unavailable");
            Map<String, String> attributes = new HashMap<>(request.attributes());
            Map.Entry<String, String> overriddenAttribute = attributeOverride.get();
            if (overriddenAttribute != null) attributes.put(overriddenAttribute.getKey(), overriddenAttribute.getValue());
            PolicyEvaluationContext context = new PolicyEvaluationContext(
                    request.principalId(), request.tenantId(), request.actionClass(), request.targetType(),
                    targetIdOverride.get() == null ? request.targetId() : targetIdOverride.get(),
                    request.toolId(), request.criticality(), request.reversibility(),
                    attributes, Instant.now(), request.correlationId(), request.verifiedContext());
            String policyVersion = currentPolicyVersion.get();
            boolean versionMismatch = request.policyVersion() != null
                    && !request.policyVersion().equals(policyVersion);
            PolicyDecisionOutcome actual = versionMismatch ? PolicyDecisionOutcome.DENY : outcome.get();
            PolicyDecisionRecord decision = new PolicyDecisionRecord(
                    "CALL_EXTERNAL".equals(request.actionClass()) ? "policy-decision-fixture"
                            : "policy-decision-fixture-" + request.actionClass().toLowerCase(java.util.Locale.ROOT), actual,
                    versionMismatch ? List.of() : List.of(policyVersion + ":rule-allow-media"),
                    versionMismatch ? List.of() : List.of("rule-allow-media"),
                    List.of("fixture policy evaluation"), context, Instant.now(), null, policyVersion,
                    List.of(versionMismatch ? PolicyReasonCode.POLICY_VERSION_MISMATCH
                            : actual == PolicyDecisionOutcome.ALLOW
                                    ? PolicyReasonCode.POLICY_ALLOWED : PolicyReasonCode.POLICY_DENIED));
            Runnable beforeDecision = beforeNextDecision.getAndSet(null);
            if (beforeDecision != null) beforeDecision.run();
            return CompletableFuture.completedFuture(decision);
        }

        PolicyEvaluationRequest lastRequest() { return lastRequest.get(); }
        List<PolicyEvaluationRequest> requests() { return List.copyOf(requests); }

        @Override public CompletionStage<Boolean> policyExists(String policyId) {
            return CompletableFuture.completedFuture("policy-v1".equals(policyId));
        }

        @Override public CompletionStage<Boolean> policyExists(String policyId, String policyVersion) {
            return policyExists(policyId);
        }

        @Override public boolean isOpen() { return true; }

        @Override public void close() { }

        @Override public PolicyEngineLifecycle.State lifecycleState() {
            return PolicyEngineLifecycle.State.OPEN;
        }

        @Override public long inFlightEvaluations() { return 0; }

        @Override public PolicyEngineLifecycle.Result drain(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.DRAINED, 0);
        }

        @Override public PolicyEngineLifecycle.Result close(Duration timeout) {
            return new PolicyEngineLifecycle.Result(PolicyEngineLifecycle.State.CLOSED, 0);
        }
    }
}
