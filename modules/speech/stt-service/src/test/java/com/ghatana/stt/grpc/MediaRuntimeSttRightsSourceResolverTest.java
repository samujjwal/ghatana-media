package com.ghatana.stt.grpc;

import com.ghatana.audio.video.common.security.JwtServerInterceptor;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.stt.core.grpc.proto.TranscribeRequest;
import com.ghatana.stt.core.grpc.proto.TranscribeResponse;
import com.ghatana.stt.grpc.SharedPolicySttRequestAuthorization.MediaRightsSourceResolver.Request;
import com.ghatana.stt.grpc.SharedPolicySttRequestAuthorization.MediaRightsSourceResolver.Resolution;
import com.ghatana.stt.grpc.SharedPolicySttRequestAuthorization.MediaRightsSourceResolver.SourceFacts;
import com.ghatana.stt.grpc.SharedPolicySttRequestAuthorization.MediaRightsSourceResolver.Status;
import com.ghatana.stt.testutil.VerifiedJwtContext;
import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** In-memory source-rights records prove the production resolver's identity and scope binding. */
class MediaRuntimeSttRightsSourceResolverTest {
    private static final String TENANT = "tenant-a";
    private static final String PRINCIPAL = "11111111-2222-3333-4444-555555555555";
    private static final JwtServerInterceptor.VerifiedIdentity IDENTITY =
            new JwtServerInterceptor.VerifiedIdentity(PRINCIPAL, TENANT);
    private static final String ARTIFACT = "artifact-1";
    private static final Clock NOW =
            Clock.fixed(Instant.parse("2026-10-29T12:00:00Z"), ZoneOffset.UTC);

    private final FakeAdministration administration = new FakeAdministration();
    private final MediaRuntimeSttRightsSourceResolver resolver =
            new MediaRuntimeSttRightsSourceResolver(administration, NOW);

    @Test
    void admitsOnlyTheVerifiedSourcePrincipalInsideRegisteredScope() throws Exception {
        Instant expiresAt = NOW.instant().plusSeconds(600);
        administration.add(record(expiresAt, null));
        Resolution resolution = await(resolver.resolve(request(IDENTITY)));
        assertThat(resolution.status()).isEqualTo(Status.ADMITTED);
        SourceFacts facts = resolution.facts();
        assertThat(facts.canonicalArtifactId()).isEqualTo(ARTIFACT);
        assertThat(facts.immutableVersion()).isEqualTo(recordVersion());
        assertThat(facts.purpose()).isEqualTo("transcription");
        assertThat(facts.rightsReference()).isEqualTo("provenance://test/1");
        assertThat(facts.consentReference()).isEqualTo("not-applicable:no-human-consent-decision");
        assertThat(facts.consentExpiresAt()).isEqualTo(expiresAt);
        assertThat(facts.revocationScope()).isEqualTo("epoch:0");
    }

    @Test
    void transcriptionRequiresExactCanonicalSourceBytesAndFailsClosedWithoutDigest() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), null));

        Request missingDigest = new Request(IDENTITY, SttRequestAuthorization.Operation.TRANSCRIBE, ARTIFACT);
        Request alteredBytes = new Request(IDENTITY, SttRequestAuthorization.Operation.TRANSCRIBE,
                ARTIFACT, "b".repeat(64));
        Request exactBytes = new Request(IDENTITY, SttRequestAuthorization.Operation.TRANSCRIBE,
                ARTIFACT, "a".repeat(64));

        assertThat(await(resolver.resolve(missingDigest)).status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(await(resolver.resolve(alteredBytes)).status()).isEqualTo(Status.DENIED);
        assertThat(await(resolver.resolve(exactBytes)).status()).isEqualTo(Status.ADMITTED);
    }

    @Test
    void streamingRequiresTheSameExactCanonicalSourceDigest() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), null));
        var operation = SttRequestAuthorization.Operation.STREAM_TRANSCRIBE;
        assertThat(await(resolver.resolve(new Request(IDENTITY, operation, ARTIFACT))).status())
                .isEqualTo(Status.UNAVAILABLE);
        assertThat(await(resolver.resolve(new Request(IDENTITY, operation, ARTIFACT, "b".repeat(64)))).status())
                .isEqualTo(Status.DENIED);
        assertThat(await(resolver.resolve(new Request(IDENTITY, operation, ARTIFACT, "a".repeat(64)))).status())
                .isEqualTo(Status.ADMITTED);
    }

    @Test
    void historicalDigestOnlyRowsNeverStandInForAnOwnerVersion() throws Exception {
        administration.add(recordWithVersion("sha256:" + "a".repeat(64), "a".repeat(64),
                NOW.instant().plusSeconds(60), null));
        assertThat(await(resolver.resolve(request(IDENTITY))).status()).isEqualTo(Status.UNAVAILABLE);
    }

    @Test
    void wrongAuthorityPartitionOrFutureRegistrationFailsClosed() throws Exception {
        var source = record(NOW.instant().plusSeconds(60), null);
        var store = mock(MediaSourceRightsAdministration.class);
        when(store.ready()).thenReturn(true);
        when(store.currentRecords("other-tenant", ARTIFACT)).thenReturn(List.of(source));
        when(store.currentRecords(TENANT, "other-artifact")).thenReturn(List.of(source));
        var scoped = new MediaRuntimeSttRightsSourceResolver(store, NOW);
        assertThat(await(scoped.resolve(request(new JwtServerInterceptor.VerifiedIdentity(PRINCIPAL,
                "other-tenant")))).status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(await(scoped.resolve(new Request(IDENTITY, SttRequestAuthorization.Operation.TRANSCRIBE,
                "other-artifact", "a".repeat(64)))).status()).isEqualTo(Status.UNAVAILABLE);
        administration.add(source);
        var earlier = new MediaRuntimeSttRightsSourceResolver(administration,
                Clock.fixed(NOW.instant().minusSeconds(1), ZoneOffset.UTC));
        assertThat(await(earlier.resolve(request(IDENTITY))).status()).isEqualTo(Status.UNAVAILABLE);
    }

    @Test
    void theExactTranscriptionPairGovernsBothReadsAndOnlyItsPurposeReachesPolicy() throws Exception {
        administration.add(pairedRecord("transcription", "quality-review"));
        Resolution admitted = await(resolver.resolve(request(IDENTITY)));
        assertThat(admitted.status()).isEqualTo(Status.ADMITTED);
        assertThat(admitted.facts().purpose()).isEqualTo("transcription");
        administration.replace(pairedRecord("quality-review", "transcription"));
        assertThat(await(resolver.revalidate(request(IDENTITY), admitted.facts())).status()).isEqualTo(Status.DENIED);
        assertThat(await(resolver.resolve(request(IDENTITY))).status()).isEqualTo(Status.DENIED);
    }

    @Test
    void correctionNeedsItsOwnScopeAndExactRegisteredSourceDigest() throws Exception {
        var operation = SttRequestAuthorization.Operation.SUBMIT_CORRECTION;
        var request = new Request(IDENTITY, operation, ARTIFACT, "a".repeat(64));
        administration.add(record(NOW.instant().plusSeconds(60), null));
        assertThat(await(resolver.resolve(request)).status()).isEqualTo(Status.DENIED);
        administration.replace(new MediaSourceRightsAdministration.SourceRecord(
                TENANT, ARTIFACT, recordVersion(), "a".repeat(64), PRINCIPAL, PRINCIPAL,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("submit_correction"), Set.of("transcription"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "clock-evidence", "provenance://test/1",
                PRINCIPAL, NOW.instant(), NOW.instant().plusSeconds(60), 0, null));
        assertThat(await(resolver.resolve(request)).status()).isEqualTo(Status.ADMITTED);
        assertThat(await(resolver.resolve(new Request(IDENTITY, operation, ARTIFACT, "b".repeat(64))))
                .status()).isEqualTo(Status.DENIED);
        assertThat(await(resolver.resolve(new Request(IDENTITY, operation, ARTIFACT))).status())
                .isEqualTo(Status.UNAVAILABLE);
    }

    private static MediaSourceRightsAdministration.SourceRecord pairedRecord(String speechPurpose, String otherPurpose) {
        return new MediaSourceRightsAdministration.SourceRecord(
                TENANT, ARTIFACT, recordVersion(), "a".repeat(64), PRINCIPAL, PRINCIPAL,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("speech_to_text", "other"), Set.of(speechPurpose, otherPurpose),
                Set.of(new OperationPurposePair("speech_to_text", speechPurpose),
                        new OperationPurposePair("other", otherPurpose)), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "clock-evidence", "provenance://test/1",
                PRINCIPAL, NOW.instant(), NOW.instant().plusSeconds(60), 0, null, "");
    }

    @Test
    void malformedHumanConsentProjectionIsUnavailableRatherThanNonhuman() throws Exception {
        // The contract constructor already rejects this shape. Exercise an invalid provider projection.
        var row = mock(MediaSourceRightsAdministration.SourceRecord.class);
        when(row.tenantId()).thenReturn(TENANT);
        when(row.artifactId()).thenReturn(ARTIFACT);
        when(row.registeredAt()).thenReturn(NOW.instant());
        when(row.sourceKind()).thenReturn(MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING);
        when(row.humanConsentDisposition()).thenReturn(MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED);
        when(row.consentDecisionId()).thenReturn("");
        administration.add(row);

        Resolution resolution = await(resolver.resolve(request(IDENTITY)));

        assertThat(resolution.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(resolution.facts()).isNull();
    }

    @Test
    void humanSourceIsUnavailableWithoutCurrentMediaConsentAuthority() throws Exception {
        administration.add(recordWithConsent(
                MediaSourceAuthorizationContracts.SourceKind.HUMAN_RECORDING,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED,
                "consent-decision-fixture"));

        Resolution resolution = await(resolver.resolve(request(IDENTITY)));

        assertThat(resolution.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(resolution.facts()).isNull();
    }

    @Test
    void licensedSourceIsUnavailableWithoutVerifiedLicenseResolution() throws Exception {
        administration.add(licensedRecord());

        Resolution resolution = await(resolver.resolve(request(IDENTITY)));

        assertThat(resolution.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(resolution.facts()).isNull();
    }

    @Test
    void wrongPrincipalIsDeniedBeforeAnyEffect() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), null));
        var foreign = new JwtServerInterceptor.VerifiedIdentity(
                "99999999-8888-7777-6666-555555555555", TENANT);
        assertThat(await(resolver.resolve(request(foreign))).status())
                .isEqualTo(Status.DENIED);
    }

    @Test
    void wrongTenantFindsNoRecordAndIsDenied() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), null));
        var otherTenant = new JwtServerInterceptor.VerifiedIdentity(PRINCIPAL, "tenant-b");
        assertThat(await(resolver.resolve(request(otherTenant))).status())
                .isEqualTo(Status.DENIED);
    }

    @Test
    void unregisteredArtifactIsDenied() throws Exception {
        assertThat(await(resolver.resolve(request(IDENTITY))).status())
                .isEqualTo(Status.DENIED);
    }

    @Test
    void missingSourceRightsRecordStopsBeforePolicyAndProviderDispatch() {
        PolicyEngine policyEngine = mock(PolicyEngine.class);
        AudioVideoLibrary library = mock(AudioVideoLibrary.class);
        var rightsResolver = new MediaRuntimeSttRightsSourceResolver(administration, NOW);
        var authorization = new SharedPolicySttRequestAuthorization(
                policyEngine, rightsResolver, java.time.Duration.ofSeconds(1));

        try (SttGrpcService service = new SttGrpcService(
                library, new SimpleMeterRegistry(), authorization)) {
            CapturingObserver observer = new CapturingObserver();
            Context previous = VerifiedJwtContext.create(IDENTITY.tenantId(), IDENTITY.subject()).attach();
            try {
                service.transcribe(TranscribeRequest.newBuilder()
                        .setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4}))
                        .setSampleRate(16_000)
                        .setArtifactId(ARTIFACT)
                        .build(), observer);
            } finally {
                Context.current().detach(previous);
            }

            assertThat(observer.error).isNotNull();
            assertThat(io.grpc.Status.fromThrowable(observer.error).getCode())
                    .isEqualTo(io.grpc.Status.Code.PERMISSION_DENIED);
            assertThat(observer.value).isNull();
            verifyNoInteractions(policyEngine, library);
        }
    }

    @Test
    void revokedRecordIsReportedRevoked() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), NOW.instant()));
        assertThat(await(resolver.resolve(request(IDENTITY))).status())
                .isEqualTo(Status.REVOKED);
    }

    @Test
    void expiredRecordIsReportedStale() throws Exception {
        administration.add(record(NOW.instant().minusSeconds(1), null));
        assertThat(await(resolver.resolve(request(IDENTITY))).status())
                .isEqualTo(Status.STALE);
    }

    @Test
    void operationOutsideRegisteredScopeIsDenied() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), null));
        var speakerRead = new Request(
                IDENTITY, SttRequestAuthorization.Operation.READ_SPEAKER_IDENTITY, ARTIFACT);
        assertThat(await(resolver.resolve(speakerRead)).status())
                .isEqualTo(Status.DENIED);
    }

    @Test
    void developmentDefaultRejectsTranscribeWhenSourcePurposeIsNotTranscription() throws Exception {
        administration.add(recordWithPurpose("quality-review"));

        Resolution resolution = await(resolver.resolve(request(IDENTITY)));

        assertThat(resolution.status()).isEqualTo(Status.DENIED);
        assertThat(resolution.facts()).isNull();
    }

    @Test
    void multipleLiveVersionsFailClosedAsUnavailable() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), null));
        administration.add(recordWithVersion(
                "av1_second_source", "b".repeat(64),
                NOW.instant().plusSeconds(600), null));
        assertThat(await(resolver.resolve(request(IDENTITY))).status())
                .isEqualTo(Status.UNAVAILABLE);
    }

    @Test
    void unreadyAuthorityIsUnavailable() throws Exception {
        administration.ready = false;
        administration.add(record(NOW.instant().plusSeconds(600), null));
        assertThat(await(resolver.resolve(request(IDENTITY))).status())
                .isEqualTo(Status.UNAVAILABLE);
    }

    @Test
    void blankIdentityPartsAreUnavailable() throws Exception {
        var blankSubject = new JwtServerInterceptor.VerifiedIdentity(" ", TENANT);
        assertThat(await(resolver.resolve(request(blankSubject))).status())
                .isEqualTo(Status.UNAVAILABLE);
        var blankTenant = new JwtServerInterceptor.VerifiedIdentity(PRINCIPAL, "");
        assertThat(await(resolver.resolve(request(blankTenant))).status())
                .isEqualTo(Status.UNAVAILABLE);
        var noResource = new Request(
                IDENTITY, SttRequestAuthorization.Operation.TRANSCRIBE, null);
        assertThat(await(resolver.resolve(noResource)).status())
                .isEqualTo(Status.UNAVAILABLE);
    }

    @Test
    void revalidationReflectsRevocationBetweenResolveAndAdmit() throws Exception {
        var record = record(NOW.instant().plusSeconds(600), null);
        administration.add(record);
        Resolution admitted = await(resolver.resolve(request(IDENTITY)));
        assertThat(admitted.status()).isEqualTo(Status.ADMITTED);

        administration.replace(record(NOW.instant().plusSeconds(600), NOW.instant()));
        Resolution revalidated = await(resolver
                .revalidate(request(IDENTITY), admitted.facts()));
        assertThat(revalidated.status()).isEqualTo(Status.REVOKED);
        assertThat(revalidated.facts()).isNull();
    }

    @Test
    void revalidationReflectsEpochAdvanceOnReRegistration() throws Exception {
        administration.add(record(NOW.instant().plusSeconds(600), null));
        Resolution admitted = await(resolver.resolve(request(IDENTITY)));
        assertThat(admitted.facts().revocationScope()).isEqualTo("epoch:0");

        administration.replace(recordWithEpoch(1));
        Resolution revalidated = await(resolver
                .revalidate(request(IDENTITY), admitted.facts()));
        assertThat(revalidated.status()).isEqualTo(Status.ADMITTED);
        assertThat(revalidated.facts().revocationScope()).isEqualTo("epoch:1");
        assertThat(revalidated.facts()).isNotEqualTo(admitted.facts());
    }

    @Test
    void wrongPrincipalTenantAndRevokedSourceStopBeforePolicyOrProviderDispatch() {
        assertDeniedBeforeEffects(new JwtServerInterceptor.VerifiedIdentity(
                "99999999-8888-7777-6666-555555555555", TENANT),
                record(NOW.instant().plusSeconds(600), null));
        assertDeniedBeforeEffects(new JwtServerInterceptor.VerifiedIdentity(PRINCIPAL, "tenant-b"),
                record(NOW.instant().plusSeconds(600), null));
        assertDeniedBeforeEffects(IDENTITY, record(NOW.instant().plusSeconds(600), NOW.instant()));
    }

    private void assertDeniedBeforeEffects(
            JwtServerInterceptor.VerifiedIdentity caller,
            MediaSourceRightsAdministration.SourceRecord sourceRecord) {
        administration.records.clear();
        administration.add(sourceRecord);
        PolicyEngine policyEngine = mock(PolicyEngine.class);
        AudioVideoLibrary library = mock(AudioVideoLibrary.class);
        var rightsResolver = new MediaRuntimeSttRightsSourceResolver(administration, NOW);
        var authorization = new SharedPolicySttRequestAuthorization(
                policyEngine, rightsResolver, java.time.Duration.ofSeconds(1));
        try (SttGrpcService service = new SttGrpcService(
                library, new SimpleMeterRegistry(), authorization)) {
            CapturingObserver observer = new CapturingObserver();
            Context previous = VerifiedJwtContext.create(caller.tenantId(), caller.subject()).attach();
            try {
                service.transcribe(TranscribeRequest.newBuilder()
                        .setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4}))
                        .setSampleRate(16_000)
                        .setArtifactId(ARTIFACT)
                        .build(), observer);
            } finally {
                Context.current().detach(previous);
            }
            assertThat(observer.error).isNotNull();
            assertThat(io.grpc.Status.fromThrowable(observer.error).getCode())
                    .isEqualTo(io.grpc.Status.Code.PERMISSION_DENIED);
            assertThat(observer.value).isNull();
            verifyNoInteractions(policyEngine, library);
        }
    }

    private static final class CapturingObserver implements StreamObserver<TranscribeResponse> {
        private TranscribeResponse value;
        private Throwable error;
        @Override public void onNext(TranscribeResponse response) { value = response; }
        @Override public void onError(Throwable failure) { error = failure; }
        @Override public void onCompleted() { }
    }

    private static Resolution await(CompletionStage<Resolution> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Request request(JwtServerInterceptor.VerifiedIdentity identity) {
        return new Request(identity, SttRequestAuthorization.Operation.TRANSCRIBE, ARTIFACT, "a".repeat(64));
    }

    private static String recordVersion() {
        return "av1_exact_source";
    }

    private static MediaSourceRightsAdministration.SourceRecord record(
            Instant expiresAt, Instant revokedAt) {
        return recordWithVersion(recordVersion(), "a".repeat(64), expiresAt, revokedAt);
    }

    private static MediaSourceRightsAdministration.SourceRecord recordWithEpoch(long epoch) {
        return new MediaSourceRightsAdministration.SourceRecord(
                TENANT, ARTIFACT, recordVersion(), "a".repeat(64), PRINCIPAL, PRINCIPAL,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "clock-evidence", "provenance://test/1",
                PRINCIPAL, NOW.instant(), NOW.instant().plusSeconds(600), epoch, null);
    }

    private static MediaSourceRightsAdministration.SourceRecord recordWithPurpose(String purpose) {
        return new MediaSourceRightsAdministration.SourceRecord(
                TENANT, ARTIFACT, recordVersion(), "a".repeat(64), PRINCIPAL, PRINCIPAL,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("speech_to_text"), Set.of(purpose), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "clock-evidence", "provenance://test/1",
                PRINCIPAL, NOW.instant(), NOW.instant().plusSeconds(600), 0, null);
    }

    private static MediaSourceRightsAdministration.SourceRecord recordWithVersion(
            String version, String sha256, Instant expiresAt, Instant revokedAt) {
        return new MediaSourceRightsAdministration.SourceRecord(
                TENANT, ARTIFACT, version, sha256, PRINCIPAL, PRINCIPAL,
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("speech_to_text"), Set.of("transcription"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "clock-evidence", "provenance://test/1",
                PRINCIPAL, NOW.instant(), expiresAt, 0, revokedAt);
    }

    private static MediaSourceRightsAdministration.SourceRecord recordWithConsent(
            MediaSourceAuthorizationContracts.SourceKind kind,
            MediaSourceAuthorizationContracts.HumanConsentDisposition disposition,
            String consentDecisionId) {
        return new MediaSourceRightsAdministration.SourceRecord(
                TENANT, ARTIFACT, recordVersion(), "a".repeat(64), PRINCIPAL, PRINCIPAL,
                kind, disposition, consentDecisionId, Set.of("speech_to_text"),
                Set.of("transcription"), Set.of("local"), Set.of(ProviderDataRetention.NONE),
                "clock-evidence", "provenance://test/1", PRINCIPAL, NOW.instant(),
                NOW.instant().plusSeconds(600), 0, null);
    }

    private static MediaSourceRightsAdministration.SourceRecord licensedRecord() {
        String licenseId = "att-license-" + "c".repeat(64);
        OperationPurposePair pair = new OperationPurposePair("speech_to_text", "transcription");
        return new MediaSourceRightsAdministration.SourceRecord(
                TENANT, ARTIFACT, recordVersion(), "a".repeat(64), PRINCIPAL, "Licensed Publisher",
                MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", Set.of("speech_to_text"), Set.of("transcription"), Set.of(pair), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "clock-evidence", "verified-license:" + licenseId,
                "license-registrar", NOW.instant(), NOW.instant().plusSeconds(600), 0, null,
                "workspace-a", licenseId);
    }

    /** Minimal in-memory administration: every record read is fresh so revocation is visible. */
    private static final class FakeAdministration implements MediaSourceRightsAdministration {
        private final List<SourceRecord> records = new ArrayList<>();
        private boolean ready = true;

        void add(SourceRecord record) { records.add(record); }

        void replace(SourceRecord record) {
            records.removeIf(existing -> existing.sourceVersion().equals(record.sourceVersion()));
            records.add(record);
        }

        @Override public String administrationId() { return "fake-test-administration"; }
        @Override public boolean ready() { return ready; }
        @Override public boolean productionEligible() { return false; }

        @Override
        public SourceRecord register(
                RegisterRequest request,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<SourceRecord> record(String tenantId, String artifactId, String sourceVersion) {
            return records.stream()
                    .filter(row -> row.tenantId().equals(tenantId)
                            && row.artifactId().equals(artifactId)
                            && row.sourceVersion().equals(sourceVersion))
                    .findFirst();
        }

        @Override
        public List<SourceRecord> currentRecords(String tenantId, String artifactId) {
            return records.stream()
                    .filter(row -> row.tenantId().equals(tenantId) && row.artifactId().equals(artifactId))
                    .toList();
        }

        @Override
        public Optional<SourceRecord> revoke(
                String tenantId, String artifactId, String sourceVersion,
                MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
                String correlationId) {
            throw new UnsupportedOperationException();
        }
    }
}
