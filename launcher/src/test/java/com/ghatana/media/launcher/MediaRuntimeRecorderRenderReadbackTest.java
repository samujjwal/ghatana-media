package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRecorderRenderContracts;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RecorderRenderResult;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RenderPurposeBinding;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.UploadReceiptIdentity;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderPlanVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderProfileVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.JobRevisionRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.PlanIdentityRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.RegistrationReceiptRef;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.ResultAuthorityRef;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Status;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaRuntimeRecorderRenderReadbackTest {
    private static final String TENANT = "tenant-render-readback";
    private static final String PRINCIPAL = "principal-render-readback";
    private static final String JOB_ID = "render-readback-job";
    private static final String REQUEST_ID = "render-readback-request";
    private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String AUTHORITY_ID = "fixture-rights-authority";
    private static final String PURPOSE = "final-render";
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final AuthenticatedPrincipal OWNER =
            new AuthenticatedPrincipal(TENANT, PRINCIPAL, NOW);

    @Test
    void producingRevisionRequiresExactRegisteredOutputOutcomeAndAcceptedPlan() throws Exception {
        var rights = rightsReferences();
        var sources = rights.stream().map(SourceRightsDecisionRef::exactSourceArtifactVersionRef).toList();
        var typedInputs = sources.stream().map(RenderSourceArtifactVersionRef::toJsonValue).toList();
        var revision = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(TENANT, "project-a", "revision-a");
        var revisionValue = Map.of("objectType", "media.domain.project-revision", "identity",
                Map.of("tenantId", TENANT, "projectId", revision.projectId(), "revisionId", revision.revisionId()));
        String snapshotId = "snapshot-1";
        String sourceMaterial = MediaJobRequestFingerprint.canonicalJson(Map.of(
                "snapshotId", snapshotId, "artifactVersionRefs", typedInputs,
                "projectBacked", true, "projectRevisionRef", revisionValue));
        String sourceDigest = "sha256:" + java.util.HexFormat.of().formatHex(java.security.MessageDigest
                .getInstance("SHA-256").digest(sourceMaterial.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        RecorderRenderResult result = result(rights, sourceDigest);
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        for (SourceRightsDecisionRef right : rights) {
            when(authority.revalidatePersistedDecision(right, OWNER)).thenReturn(
                    new MediaSourceAuthorizationContracts.Decision(Status.ALLOWED, evidence(right, OWNER)));
        }
        var artifacts = mock(MediaArtifactStore.class);
        var output = result.artifactVersionRef();
        try (RuntimeFixture fixture = runtime(renderJob(), Optional.of(result), authority, CLOCK, artifacts)) {
            when(artifacts.artifact(TENANT, output)).thenReturn(Optional.of(
                    registeredOutput(output, result.contentDigest(), "revision-a")));
            assertThat(fixture.runtime().readRecorderOutputProducingRevision(output, OWNER)).isEmpty();

            var accepted = new RenderSubmissionSnapshot(RenderSubmissionSnapshot.VERSION, REQUEST_ID, FINGERPRINT,
                    RenderSubmissionSnapshot.OPERATION_REF, 1, result.resolvedPlanVersionRef(),
                    new RenderSourceSnapshot(snapshotId, sources, sourceDigest, true,
                            MediaJobRequestFingerprint.canonicalJson(revisionValue)),
                    Map.of("confirmed", true), result.renderProfileVersionRef(), typedInputs, List.of(),
                    Map.of("purpose", PURPOSE), result.expectedOutputSlotRef(), List.of());
            org.mockito.Mockito.doReturn(Optional.of(accepted)).when(fixture.jobStore())
                    .findRenderSubmissionSnapshot(TENANT, JOB_ID);
            assertThat(fixture.runtime().readRecorderOutputProducingRevision(output, OWNER)).contains(revision);
            var reviewer = new AuthenticatedPrincipal(TENANT, "different-reviewer", NOW);
            assertThat(fixture.runtime().readRecorderOutputProducingRevision(output, reviewer)).isEmpty();

            when(artifacts.artifact(TENANT, output)).thenReturn(Optional.of(
                    registeredOutput(output, result.contentDigest(), "unrelated-revision")));
            assertThat(fixture.runtime().readRecorderOutputProducingRevision(output, OWNER)).isEmpty();
            var otherVersion = new MediaArtifactVersionReference(output.artifactId(), "other-version");
            when(artifacts.artifact(TENANT, otherVersion)).thenReturn(Optional.of(
                    registeredOutput(otherVersion, result.contentDigest(), "revision-a")));
            assertThat(fixture.runtime().readRecorderOutputProducingRevision(otherVersion, OWNER)).isEmpty();
        }
    }

    private static MediaArtifact registeredOutput(MediaArtifactVersionReference output, String sha256, String revision) {
        return new MediaArtifact(TENANT, PRINCIPAL, output.artifactId(), output.versionId(), "recording.mp4",
                "video/mp4", 100, sha256, "object-ref", "INTERNAL", NOW.minusSeconds(1), NOW.plusSeconds(300),
                Map.of("renderSchema", "media.recorder.canonical-render-output.v1", "jobId", JOB_ID,
                        "projectId", "project-a", "revisionId", revision));
    }

    @Test
    void publishesOnlyAfterEveryOrderedPersistedSourceDecisionIsExactlyRevalidated() throws Exception {
        List<SourceRightsDecisionRef> references = rightsReferences();
        RecorderRenderResult result = result(references);
        ProcessingJob job = renderJob();
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        for (SourceRightsDecisionRef reference : references) {
            when(authority.revalidatePersistedDecision(reference, OWNER))
                    .thenReturn(new MediaSourceAuthorizationContracts.Decision(
                            Status.ALLOWED, evidence(reference, OWNER)));
        }

        try (RuntimeFixture fixture = runtime(job, Optional.of(result), authority)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(JOB_ID, OWNER);

            assertThat(readback.disposition()).isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.PUBLISHED);
            assertThat(readback.result()).contains(result);
            assertThat(readback.observedAt()).isEqualTo(NOW);
            var order = inOrder(authority);
            references.forEach(reference ->
                    order.verify(authority).revalidatePersistedDecision(reference, OWNER));
            verify(fixture.jobStore()).findRecorderRenderResult(TENANT, JOB_ID);
        }
    }

    @Test
    void directRecorderContentRequiresCurrentRightsForTheExactPublishedMember() throws Exception {
        var rights = rightsReferences();
        RecorderRenderResult result = result(rights);
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        for (SourceRightsDecisionRef reference : rights) {
            when(authority.revalidatePersistedDecision(reference, OWNER)).thenReturn(
                    new MediaSourceAuthorizationContracts.Decision(Status.ALLOWED, evidence(reference, OWNER)));
        }
        var exact = registeredOutput(result.artifactVersionRef(), result.contentDigest(), "revision-a");
        try (RuntimeFixture fixture = runtime(renderJob(), Optional.of(result), authority)) {
            assertThat(fixture.runtime().recorderOutputReadable(exact, OWNER)).isTrue();
            assertThat(fixture.runtime().recorderOutputReadable(exact, null)).isFalse();
            assertThat(fixture.runtime().recorderOutputReadable(
                    registeredOutput(result.artifactVersionRef(), "0".repeat(64), "revision-a"), OWNER)).isFalse();
            var wrongVersion = new MediaArtifactVersionReference(exact.artifactId(), "unregistered-version");
            assertThat(fixture.runtime().recorderOutputReadable(
                    registeredOutput(wrongVersion, result.contentDigest(), "revision-a"), OWNER)).isFalse();

            when(authority.revalidatePersistedDecision(rights.getLast(), OWNER)).thenReturn(
                    new MediaSourceAuthorizationContracts.Decision(Status.DENIED, null));
            assertThat(fixture.runtime().recorderOutputReadable(exact, OWNER)).isFalse();
        }
    }

    @Test
    void readObservationTimeIsCapturedAfterSequentialRightsRevalidation() throws Exception {
        List<SourceRightsDecisionRef> references = rightsReferences();
        RecorderRenderResult result = result(references);
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        AtomicReference<Instant> currentTime = new AtomicReference<>(NOW);
        Clock advancingClock = mock(Clock.class);
        when(advancingClock.instant()).thenAnswer(ignored -> currentTime.get());
        for (SourceRightsDecisionRef reference : references) {
            when(authority.revalidatePersistedDecision(reference, OWNER)).thenAnswer(ignored -> {
                currentTime.updateAndGet(value -> value.plusSeconds(1));
                return new MediaSourceAuthorizationContracts.Decision(
                        Status.ALLOWED, evidence(reference, OWNER));
            });
        }

        try (RuntimeFixture fixture = runtime(
                renderJob(), Optional.of(result), authority, advancingClock)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(JOB_ID, OWNER);

            assertThat(readback.disposition()).isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.PUBLISHED);
            assertThat(readback.observedAt()).isEqualTo(NOW.plusSeconds(references.size()));
            assertThat(currentTime.get()).isEqualTo(NOW.plusSeconds(references.size()));
        }
    }

    @Test
    void missingDeniedAndUnavailableReadbacksNeverReturnTheTypedResult() throws Exception {
        List<SourceRightsDecisionRef> references = rightsReferences();
        RecorderRenderResult result = result(references);

        var missingAuthority = mock(MediaSourceAuthorizationContracts.Authority.class);
        try (RuntimeFixture fixture = runtime(renderJob(), Optional.empty(), missingAuthority)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(JOB_ID, OWNER);
            assertThat(readback.disposition())
                    .isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED);
            assertThat(readback.result()).isEmpty();
            verify(missingAuthority, never()).revalidatePersistedDecision(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        }

        var deniedAuthority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(deniedAuthority.ready()).thenReturn(true);
        when(deniedAuthority.revalidatePersistedDecision(references.get(0), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.ALLOWED,
                        evidence(references.get(0), OWNER)));
        when(deniedAuthority.revalidatePersistedDecision(references.get(1), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.DENIED, null));
        try (RuntimeFixture fixture = runtime(renderJob(), Optional.of(result), deniedAuthority)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(JOB_ID, OWNER);
            assertThat(readback.disposition())
                    .isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED);
            assertThat(readback.result()).isEmpty();
            verify(deniedAuthority).revalidatePersistedDecision(references.get(0), OWNER);
            verify(deniedAuthority).revalidatePersistedDecision(references.get(1), OWNER);
        }

        var unavailableAuthority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(unavailableAuthority.ready()).thenReturn(true);
        when(unavailableAuthority.revalidatePersistedDecision(references.get(0), OWNER))
                .thenThrow(new IllegalStateException("authority unavailable"));
        when(unavailableAuthority.revalidatePersistedDecision(references.get(1), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(Status.ALLOWED,
                        evidence(references.get(1), OWNER)));
        try (RuntimeFixture fixture = runtime(renderJob(), Optional.of(result), unavailableAuthority)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(JOB_ID, OWNER);
            assertThat(readback.disposition()).isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.UNKNOWN);
            assertThat(readback.result()).isEmpty();
            verify(unavailableAuthority).revalidatePersistedDecision(references.get(0), OWNER);
            verify(unavailableAuthority).revalidatePersistedDecision(references.get(1), OWNER);
        }
    }

    @Test
    void allowedButMismatchedRightsEvidenceNeverPublishesTheTypedResult() throws Exception {
        List<SourceRightsDecisionRef> references = rightsReferences();
        RecorderRenderResult result = result(references);
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        when(authority.revalidatePersistedDecision(references.get(0), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(
                        Status.ALLOWED, evidence(references.get(0), OWNER,
                                references.get(0).revocationEpoch() + 1)));
        when(authority.revalidatePersistedDecision(references.get(1), OWNER))
                .thenReturn(new MediaSourceAuthorizationContracts.Decision(
                        Status.ALLOWED, evidence(references.get(1), OWNER)));

        try (RuntimeFixture fixture = runtime(renderJob(), Optional.of(result), authority)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(JOB_ID, OWNER);

            assertThat(readback.disposition())
                    .isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED);
            assertThat(readback.result()).isEmpty();
        }
    }

    @Test
    void nonRenderAndWrongPrincipalCannotReadRecorderOutput() throws Exception {
        var authority = mock(MediaSourceAuthorizationContracts.Authority.class);
        when(authority.ready()).thenReturn(true);
        List<SourceRightsDecisionRef> references = rightsReferences();
        RecorderRenderResult result = result(references);
        ProcessingJob vision = new ProcessingJob(
                "vision-job", "vision-request", TENANT, PRINCIPAL, "source-1", JobType.VISION,
                "vision-provider", JobStatus.COMPLETED, NOW.minusSeconds(30), NOW.minusSeconds(20), NOW,
                Map.of("providerOutcome", "SUCCEEDED"), "", 2);
        try (RuntimeFixture fixture = runtime(vision, Optional.of(result), authority)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(vision.jobId(), OWNER);
            assertThat(readback.result()).isEmpty();
            assertThat(readback.disposition())
                    .isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED);
            verify(fixture.jobStore(), never()).findRecorderRenderResult(TENANT, vision.jobId());
        }

        AuthenticatedPrincipal other = new AuthenticatedPrincipal(TENANT, "other-principal", NOW);
        try (RuntimeFixture fixture = runtime(renderJob(), Optional.of(result), authority)) {
            MediaRuntime.RecorderRenderReadback readback =
                    fixture.runtime().readRecorderRenderResult(JOB_ID, other);
            assertThat(readback.result()).isEmpty();
            assertThat(readback.disposition())
                    .isEqualTo(MediaRuntime.RecorderRenderReadbackDisposition.OUTPUT_REGISTRATION_UNVERIFIED);
            verify(fixture.jobStore(), never()).findRecorderRenderResult(TENANT, JOB_ID);
            verify(authority, never()).revalidatePersistedDecision(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        }
    }

    private static RuntimeFixture runtime(
            ProcessingJob job,
            Optional<RecorderRenderResult> result,
            MediaSourceAuthorizationContracts.Authority authority) throws Exception {
        return runtime(job, result, authority, CLOCK);
    }

    private static RuntimeFixture runtime(
            ProcessingJob job,
            Optional<RecorderRenderResult> result,
            MediaSourceAuthorizationContracts.Authority authority,
            Clock clock) throws Exception {
        return runtime(job, result, authority, clock, null);
    }

    private static RuntimeFixture runtime(
            ProcessingJob job,
            Optional<RecorderRenderResult> result,
            MediaSourceAuthorizationContracts.Authority authority,
            Clock clock,
            MediaArtifactStore artifactStore) throws Exception {
        var root = Files.createTempDirectory("media-recorder-result-readback-");
        var jobStore = org.mockito.Mockito.spy(new LocalMediaRuntimeSupport.JobStore());
        jobStore.create(job, FINGERPRINT);
        org.mockito.Mockito.doReturn(result).when(jobStore).findRecorderRenderResult(TENANT, job.jobId());
        var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(2), 2, "", "", true, false, root),
                artifactStore == null ? new LocalMediaRuntimeSupport.FileArtifactStore(root) : artifactStore, jobStore,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(2)),
                MediaLifecyclePublisher.disabled(), List.of(), List.of(), List.of(), authority, null, clock);
        return new RuntimeFixture(runtime, jobStore);
    }

    private static ProcessingJob renderJob() {
        return new ProcessingJob(JOB_ID, REQUEST_ID, TENANT, PRINCIPAL, "", JobType.RENDER, "",
                JobStatus.COMPLETED, NOW.minusSeconds(60), NOW.minusSeconds(45), NOW.minusSeconds(1),
                Map.of(), "", 2, "", FINGERPRINT, RenderSubmissionSnapshot.OPERATION_REF, 1L);
    }

    private static List<SourceRightsDecisionRef> rightsReferences() {
        Instant verifiedAt = NOW.minusSeconds(30);
        Instant expiresAt = NOW.plusSeconds(300);
        var first = new RenderSourceArtifactVersionRef(TENANT, "source-a", "version-a");
        var second = new RenderSourceArtifactVersionRef(TENANT, "source-b", "version-b");
        return List.of(
                new SourceRightsDecisionRef(AUTHORITY_ID, "decision-a", first, PURPOSE,
                        verifiedAt, expiresAt, 4),
                new SourceRightsDecisionRef(AUTHORITY_ID, "decision-b", second, PURPOSE,
                        verifiedAt, expiresAt, 7));
    }

    private static Evidence evidence(SourceRightsDecisionRef reference, AuthenticatedPrincipal owner) {
        return evidence(reference, owner, reference.revocationEpoch());
    }

    private static Evidence evidence(
            SourceRightsDecisionRef reference, AuthenticatedPrincipal owner, long revocationEpoch) {
        var source = reference.exactSourceArtifactVersionRef();
        String digest = "a".repeat(64);
        String operation = RenderSubmissionSnapshot.OPERATION_REF;
        return new Evidence(reference.authorityId(), reference.decisionId(), owner.tenantId(), owner.principalId(),
                "source-owner", source.artifactId(), new ArtifactVersion("sha256:" + digest), digest,
                operation, reference.purpose(), "local-renderer", "test-v1", ProcessingBoundary.LOCAL,
                "local", ProviderDataRetention.NONE, Set.of(operation), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), reference.decisionId(), "policy-decision", "policy-v1",
                SourceKind.ORIGINAL_NONHUMAN, HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "source-clock-evidence", revocationEpoch, reference.verifiedAt(),
                reference.expiresAt(), source.versionId());
    }

    private static RecorderRenderResult result(List<SourceRightsDecisionRef> rightsReferences) {
        return result(rightsReferences, "sha256:" + "1".repeat(64));
    }

    private static RecorderRenderResult result(List<SourceRightsDecisionRef> rightsReferences, String sourceDigest) {
        var sources = rightsReferences.stream()
                .map(SourceRightsDecisionRef::exactSourceArtifactVersionRef).toList();
        var outputRef = new MediaArtifactVersionReference("render-output", "output-version-1");
        var purpose = new RenderPurposeBinding(PURPOSE, "purpose-ref");
        return new RecorderRenderResult(
                MediaRecorderRenderContracts.RECORDER_RENDER_RESULT_VERSION,
                REQUEST_ID, FINGERPRINT, JOB_ID,
                new JobRevisionRef(TENANT, JOB_ID, 2),
                "snapshot-1", sourceDigest, sources,
                new PlanIdentityRef(TENANT, "plan-1"),
                new RenderPlanVersionRef(TENANT, "plan-1", "sha256:" + "2".repeat(64)),
                "profile-1",
                new RenderProfileVersionRef("profile-1", "v1", "profile-version-1",
                        "sha256:" + "3".repeat(64)),
                "output-slot-1", outputRef, "4".repeat(64),
                new RegistrationReceiptRef("media_processing_attempt_outputs", TENANT, JOB_ID, 1, outputRef),
                new UploadReceiptIdentity("upload-session-1",
                        MediaRecorderRenderContracts.renderOutputUploadIdempotencyKey(
                                TENANT, JOB_ID, REQUEST_ID, FINGERPRINT, 1, 9, "output-slot-1"),
                        "sha256:" + "5".repeat(64)),
                "decoder-probe-1", purpose, rightsReferences,
                new ResultAuthorityRef("media_processing_jobs", TENANT, JOB_ID, 2, 1, 9));
    }

    private record RuntimeFixture(
            MediaRuntime runtime, LocalMediaRuntimeSupport.JobStore jobStore) implements AutoCloseable {
        @Override public void close() { runtime.close(); }
    }
}
