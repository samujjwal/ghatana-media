package com.ghatana.multimodal.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaProductionAdmissionBinding.ProviderQualification;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Port-boundary tests only. An abstention contains no fabricated claims or model evidence. */
class SourceGroundedCrossModalResultPublisherTest {
    private static final String SHA = "a".repeat(64);
    private static final String OP = SourceGroundedCrossModalResultPublisher.OPERATION;
    private static final Instant NOW = Instant.now();
    private static final AuthenticatedPrincipal ACTOR = new AuthenticatedPrincipal("tenant", "owner", NOW);
    private static final MediaArtifact SOURCE = new MediaArtifact("tenant", "owner", "src", "src-v1",
            "test.mp4", "video/mp4", 4, SHA, "store", "CONFIDENTIAL", NOW, NOW.plusSeconds(3600),
            Map.of("sourceClockId", "clock", "sourceClockMappingEvidenceRef", "clock.v1",
                    "sourceClockTicksPerSecond", 1000, "sourceDurationTicks", 1000));
    private static final MediaArtifactVersionReference REF = MediaArtifactVersionReference.from(SOURCE);
    private static final ProviderAttemptContext ATTEMPT = new ProviderAttemptContext("tenant", "job", "req", 1, 1, SHA);
    private static final Set<String> DIMENSIONS = Set.of("speech", "vision");
    private static final String JSON = """
            {"resultDisposition":"ABSTAINED","sourceRefs":["%s"],"claims":[],"reasonRefs":["unresolved.v1"]}
            """.formatted(REF.canonicalRef());
    private final MediaProcessingRuntimePort port = mock(MediaProcessingRuntimePort.class);
    private final SourceGroundedCrossModalResultPublisher.Authority authority =
            mock(SourceGroundedCrossModalResultPublisher.Authority.class);
    private final SourceGroundedCrossModalResultPublisher publisher = new SourceGroundedCrossModalResultPublisher(
            port, authority, 1024, 64, Duration.ofMinutes(5));
    private final MediaChildJobDispatcher dispatcher = mock(MediaChildJobDispatcher.class);
    private final MediaChildJobDispatcher.CrossModalUpload registration = mock(MediaChildJobDispatcher.CrossModalUpload.class);
    private final ProcessingContext context = context();
    private final List<ProcessingJob> children = List.of(child(JobType.SPEECH_TO_TEXT, "speech"),
            child(JobType.VISION, "vision"));
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private UploadRequest upload;
    private Runnable profileCheck;
    private MediaArtifact stored;
    private ProcessingJob parent = parent(JobStatus.RUNNING, Map.of());

    @Test
    void explicitlyWiredProviderReturnsOnlyTheReadBackPointerForAResolvedAbstention() throws Exception {
        configure(JSON);
        when(dispatcher.submitChild(any())).thenAnswer(call -> {
            ProcessingJobRequest submitted = call.getArgument(0);
            return children.stream().filter(child -> child.requestId().equals(submitted.requestId()))
                    .findFirst().orElseThrow();
        });
        for (var job : children) when(dispatcher.findJob(job.jobId())).thenReturn(Optional.of(job));
        var input = new ProcessingContext(context.request(), SOURCE, new Cancellation(), null, null, sourceEvidence("clock.v1"), dispatcher);
        try (var provider = new DelegatingMultimodalProvider(publisher)) {
            var submission = provider.processAttempt(input, ATTEMPT).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(submission.result()).containsOnlyKeys("outputVersionRefs", "outputs");
            assertThat(submission.result().get("outputVersionRefs"))
                    .isEqualTo(List.of(MediaArtifactVersionReference.from(stored).canonicalRef()));
            assertThat(provider.productionEligible()).isFalse();
        }
    }

    @Test
    void orchestrationRefusesMismatchedChildClockBeforeAnySubmission() throws Exception {
        configure(JSON);
        var original = childArtifact("vision");
        var metadata = new java.util.HashMap<>(original.metadata());
        metadata.put("sourceClockId", "other-clock");
        var changed = new MediaArtifact(original.tenantId(), original.principalId(), original.artifactId(),
                original.versionId(), original.fileName(), original.contentType(), original.sizeBytes(), original.sha256(),
                original.objectReference(), original.classification(), original.createdAt(), original.expiresAt(), metadata);
        when(port.artifact("tenant", "owner", MediaArtifactVersionReference.from(original)))
                .thenReturn(Optional.of(changed));
        try (var provider = new DelegatingMultimodalProvider(publisher)) {
            var submission = provider.processAttempt(context, ATTEMPT).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(submission.finality()).isEqualTo(AttemptFinality.UNKNOWN);
        }
        verify(dispatcher, never()).submitChild(any());
    }

    @Test
    void publicationRequiresTheParentSourceClockDecisionBeforeRegistration() throws Exception {
        configure(JSON);
        for (var evidence : java.util.Arrays.asList(null, sourceEvidence("other-clock"))) {
            var unbound = new ProcessingContext(context.request(), SOURCE, new Cancellation(), null, null, evidence, dispatcher);
            assertThat(publisher.publish(unbound, ATTEMPT, children, unbound.deadlineBudget())).isEmpty();
        }
        verify(dispatcher, never()).beginCrossModalResult(any(), anyString(), any(), any(), any());
    }

    @Test
    void admissionRejectsUnpinnedChildrenAndMismatchedSourceClocksBeforeAuthorityResolution() {
        var spec = MultimodalOperationSpec.from(context.request());
        var child = spec.children().getFirst();
        var unpinned = new MultimodalOperationSpec.ChildOperationSpec(child.childKey(), child.jobType(),
                child.artifactId(), child.artifactVersion(), child.artifactSha256(), child.providerHint(), "",
                child.parameters());
        var children = new java.util.ArrayList<>(spec.children());
        children.set(0, unpinned);
        var invalid = new MultimodalOperationSpec(spec.specVersion(), spec.capabilityRef(), spec.operationRef(),
                spec.operationVersion(), spec.sourceArtifactId(), spec.sourceVersion(), spec.sourceSha256(),
                children, spec.sourceClock(), spec.plan());
        var request = new ProcessingJobRequest("req", "tenant", "owner", "corr", "src", SOURCE.version().value(),
                JobType.MULTIMODAL, "", Map.of(MultimodalOperationSpec.PARAMETERS_KEY, invalid.toParametersValue()),
                MediaGovernanceContext.compatibilityDefault(), OP, 1L);
        var changedMetadata = new java.util.HashMap<>(SOURCE.metadata());
        changedMetadata.put("sourceClockMappingEvidenceRef", "other-clock");
        var altered = new MediaArtifact(SOURCE.tenantId(), SOURCE.principalId(), SOURCE.artifactId(), SOURCE.versionId(),
                SOURCE.fileName(), SOURCE.contentType(), SOURCE.sizeBytes(), SOURCE.sha256(), SOURCE.objectReference(),
                SOURCE.classification(), SOURCE.createdAt(), SOURCE.expiresAt(), changedMetadata);
        String provider = MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID;
        assertThat(publisher.admits(request, SOURCE, provider, "multimodal-delegating-v1", ACTOR, NOW)).isFalse();
        assertThat(publisher.admits(context.request(), altered, provider, "multimodal-delegating-v1", ACTOR, NOW)).isFalse();
        verify(authority, never()).resolveAdmission(any(), any(), anyString(), anyString(), any());
    }

    @Test
    void admissionRequiresCurrentExactQualifiedOwnerDecision() throws Exception {
        String provider = MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID;
        String version = "multimodal-delegating-v1";
        assertThat(publisher.admits(context.request(), SOURCE, provider, version, ACTOR, NOW)).isFalse();
        configure(JSON);
        assertThat(publisher.admits(context.request(), SOURCE, provider, version, ACTOR, NOW)).isTrue();
        assertThat(publisher.admits(context.request(), SOURCE, provider, version, ACTOR, NOW.plusSeconds(300))).isFalse();
        assertThat(publisher.admits(context.request(), SOURCE, "other", version, ACTOR, NOW)).isFalse();
        var spec = MultimodalOperationSpec.from(context.request());
        var unqualified = new SourceGroundedCrossModalResultPublisher.Admission("tenant", "owner", "req",
                provider, version, spec, new ProviderQualification(provider, "qualification.v1", "rights.v1",
                        "sha256:" + SHA, false), "policy.v1", NOW.minusSeconds(1), NOW.plusSeconds(300));
        when(authority.resolveAdmission(any(), any(), anyString(), anyString(), any()))
                .thenReturn(Optional.of(unqualified));
        assertThat(publisher.admits(context.request(), SOURCE, provider, version, ACTOR, NOW)).isFalse();
    }

    @Test
    void resumesPartialUploadAndReopensOnlyTheExactTerminalArtifact() throws Exception {
        configure(JSON);
        bytes.write(JSON.getBytes(StandardCharsets.UTF_8), 0, 64);
        var result = publish().orElseThrow();
        assertThat(bytes.toByteArray()).isEqualTo(JSON.getBytes(StandardCharsets.UTF_8));
        verify(registration, never()).append(eq(0), any());
        assertThat(result.get("outputVersionRefs")).isEqualTo(List.of(MediaArtifactVersionReference.from(stored).canonicalRef()));
        assertThat(publish()).contains(result);
        parent = parent(JobStatus.COMPLETED, result);
        var reopened = new SourceGroundedCrossModalResultReader(port, 1024);
        assertThat(reopened.readCompleted(ACTOR, "job", REF, DIMENSIONS).orElseThrow()
                .content().resultDisposition()).isEqualTo(SourceGroundedCrossModalResultValidator.ResultDisposition.ABSTAINED);
        assertThat(reopened.readCompleted(ACTOR, "job", REF, Set.of("other", "vision"))).isEmpty();
        parent = parent(JobStatus.COMPLETED, Map.of("outputs", result.get("outputs"),
                "outputVersionRefs", List.of(REF.canonicalRef())));
        assertThat(reopened.readCompleted(ACTOR, "job", REF, DIMENSIONS)).isEmpty();
    }

    @Test
    void publicationReadsBoundVersionsWhenArtifactHeadsAreUnavailable() throws Exception {
        configure(JSON);
        when(port.artifact("tenant", "owner", "speech")).thenReturn(Optional.empty());
        when(port.artifact("tenant", "owner", "vision")).thenReturn(Optional.empty());

        assertThat(publish()).isPresent();
        verify(port, atLeastOnce()).artifact("tenant", "owner", REF);
        verify(port, atLeastOnce()).artifact("tenant", "owner", MediaArtifactVersionReference.from(childArtifact("speech")));
        verify(port, atLeastOnce()).artifact("tenant", "owner", MediaArtifactVersionReference.from(childArtifact("vision")));
        verify(port, never()).artifact("tenant", "owner", "src");
        verify(port, never()).artifact("tenant", "owner", "speech");
        verify(port, never()).artifact("tenant", "owner", "vision");
    }

    @Test
    void refusesUnadmittedIncompleteAndMalformedResultsBeforeUpload() throws Exception {
        assertThat(publish()).isEmpty();
        configure(JSON.replace(REF.canonicalRef(), "other-source"));
        assertThat(publish()).isEmpty();
        configure(JSON.replace("\"claims\":[]", "\"claims\":[],\"claims\":[]"));
        assertThat(publish()).isEmpty();
        configure(JSON);
        assertThat(publisher.publish(context, ATTEMPT, List.of(children.getFirst()), context.deadlineBudget())).isEmpty();
        parent = parent(JobStatus.CANCELLED, Map.of());
        assertThat(publish()).isEmpty();
        verify(dispatcher, never()).beginCrossModalResult(any(), anyString(), any(), any(), any());
    }

    @Test
    void refusesMissingChangedOrUnmatchedGroundingBeforePublication() throws Exception {
        configure(JSON);
        when(authority.resolveGrounding(any(), eq(ATTEMPT), eq(children), eq(ACTOR)))
                .thenReturn(Optional.empty());
        assertThat(publish()).isEmpty();
        verify(dispatcher, never()).beginCrossModalResult(any(), anyString(), any(), any(), any());

        configure(JSON.replace("unresolved.v1", "unmatched.v1"));
        assertThat(publish()).isEmpty();
        verify(dispatcher, never()).beginCrossModalResult(any(), anyString(), any(), any(), any());

        configure(JSON);
        var grounding = grounding(MultimodalOperationSpec.from(context.request()));
        when(authority.resolveGrounding(any(), eq(ATTEMPT), eq(children), eq(ACTOR)))
                .thenReturn(Optional.of(grounding), Optional.of(grounding), Optional.empty());
        assertThat(publish()).isEmpty();
        verify(registration, never()).complete();
    }

    @Test
    void refusesResolvedActorWithDifferentAuthenticationEvenForSamePrincipal() throws Exception {
        configure(JSON);
        var differentTime = new AuthenticatedPrincipal("tenant", "owner", NOW.minusSeconds(1));
        var differentAssurance = new AuthenticatedPrincipal("tenant", "owner", NOW,
                com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource.OIDC_VERIFIED);
        for (var differentAuthentication : List.of(differentTime, differentAssurance)) {
            when(authority.resolve(any(), any(), any(), anyInt())).thenReturn(Optional.of(
                    new SourceGroundedCrossModalResultPublisher.Resolved(differentAuthentication,
                            JSON.getBytes(StandardCharsets.UTF_8))));
            assertThat(publish()).isEmpty();
        }
        verify(dispatcher, never()).beginCrossModalResult(any(), anyString(), any(), any(), any());
    }

    @Test
    void changedOrMissingDurableChildWithholdsPublication() throws Exception {
        configure(JSON);
        var speech = children.getFirst();
        when(port.job("tenant", "owner", speech.jobId())).thenReturn(Optional.empty());
        assertThat(publish()).isEmpty();
        verify(dispatcher, never()).beginCrossModalResult(any(), anyString(), any(), any(), any());

        configure(JSON);
        when(port.job("tenant", "owner", speech.jobId()))
                .thenReturn(Optional.of(speech), Optional.of(speech), Optional.empty());
        assertThat(publish()).isEmpty();
        verify(registration, never()).complete();
    }

    @Test
    void revokedFenceWhileStagingWithholdsCompletion() throws Exception {
        configure(JSON);
        when(authority.current(any(), any(), any(), any())).thenReturn(true, true, false);
        assertThat(publish()).isEmpty();
        assertThat(bytes.size()).isEqualTo(64);
        verify(registration, never()).complete();
    }

    @Test
    void revocationAtTheHostRegistrationBoundaryPreventsCommit() throws Exception {
        configure(JSON);
        doAnswer(call -> {
            when(authority.current(any(), any(), any(), any())).thenReturn(false);
            profileCheck.run();
            throw new AssertionError("revoked analysis was eligible for registration");
        }).when(registration).complete();
        assertThat(publish()).isEmpty();
        verify(registration).complete();
        verify(port, never()).completeUpload(any(), anyString());
        assertThat(stored).isNull();
    }

    @Test
    void unavailableWorkspaceCapabilityNeverFallsBackToPublicUpload() throws Exception {
        configure(JSON);
        doThrow(new SecurityException("workspace missing")).when(dispatcher)
                .beginCrossModalResult(any(), anyString(), any(), any(), any());
        assertThat(publish()).isEmpty();
        verify(port, never()).beginUpload(any(), anyString(), any());
        verifyNoInteractions(registration);
    }

    @Test
    void refusesAChangedReceiptAfterRegistration() throws Exception {
        configure(JSON);
        doAnswer(call -> {
            byte[] changed = bytes.toByteArray();
            changed[0] ^= 1;
            call.getArgument(4, OutputStream.class).write(changed);
            return Optional.of(new ArtifactContentReadReceipt(stored.version(), stored.sha256(), changed.length));
        }).when(port).copyArtifactContent(anyString(), anyString(), anyString(), any(), any(), anyLong());
        assertThat(publish()).isEmpty();
        verify(registration).complete();
    }

    private Optional<Map<String, Object>> publish() {
        return publisher.publish(context, ATTEMPT, children, context.deadlineBudget());
    }

    private void configure(String json) throws Exception {
        var spec = MultimodalOperationSpec.from(context.request());
        var admission = new SourceGroundedCrossModalResultPublisher.Admission("tenant", "owner", "req",
                MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID, "multimodal-delegating-v1", spec,
                new ProviderQualification(MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID,
                        "qualification.v1", "rights.v1", "sha256:" + SHA, true),
                "policy.v1", NOW.minusSeconds(1), NOW.plusSeconds(300));
        when(dispatcher.authenticatedPrincipal()).thenReturn(Optional.of(ACTOR));
        when(authority.resolveAdmission(eq(context.request()), eq(SOURCE), anyString(), anyString(), eq(ACTOR)))
                .thenReturn(Optional.of(admission));
        when(authority.resolveGrounding(any(), eq(ATTEMPT), eq(children), eq(ACTOR)))
                .thenReturn(Optional.of(grounding(spec)));
        when(authority.resolve(any(), any(), any(), anyInt())).thenReturn(Optional.of(
                new SourceGroundedCrossModalResultPublisher.Resolved(ACTOR, json.getBytes(StandardCharsets.UTF_8))));
        when(authority.current(any(), any(), any(), any())).thenReturn(true);
        when(port.job("tenant", "owner", "job")).thenAnswer(call -> Optional.of(parent));
        for (var child : children) {
            when(port.job("tenant", "owner", child.jobId())).thenReturn(Optional.of(child));
        }
        when(port.artifact("tenant", "owner", "src")).thenReturn(Optional.of(SOURCE));
        when(port.artifact("tenant", "owner", "speech")).thenReturn(Optional.of(childArtifact("speech")));
        when(port.artifact("tenant", "owner", "vision")).thenReturn(Optional.of(childArtifact("vision")));
        when(port.artifact("tenant", "owner", com.ghatana.media.runtime.MediaArtifactVersionReference.from(SOURCE)))
                .thenReturn(Optional.of(SOURCE));
        when(port.artifact("tenant", "owner", com.ghatana.media.runtime.MediaArtifactVersionReference.from(childArtifact("speech"))))
                .thenReturn(Optional.of(childArtifact("speech")));
        when(port.artifact("tenant", "owner", com.ghatana.media.runtime.MediaArtifactVersionReference.from(childArtifact("vision"))))
                .thenReturn(Optional.of(childArtifact("vision")));
        when(port.artifact("tenant", "owner", new com.ghatana.media.runtime.MediaArtifactVersionReference("result", "v1")))
                .thenAnswer(call -> Optional.ofNullable(stored));
        doAnswer(call -> {
            upload = call.getArgument(0);
            profileCheck = call.getArgument(4);
            return registration;
        }).when(dispatcher).beginCrossModalResult(any(), startsWith("mm-result:"), eq(ATTEMPT), eq(ACTOR), any());
        doAnswer(call -> session(stored == null ? UploadStatus.OPEN : UploadStatus.COMPLETED)).when(registration).session();
        doAnswer(call -> {
            bytes.write(call.getArgument(1, byte[].class));
            return session(UploadStatus.OPEN);
        }).when(registration).append(anyInt(), any());
        doAnswer(call -> {
            stored = new MediaArtifact("tenant", "owner", "result", "v1", upload.fileName(), upload.contentType(),
                    bytes.size(), SourceGroundedCrossModalResultReader.sha256(bytes.toByteArray()), "store-result",
                    upload.classification(), NOW, NOW.plusSeconds(300), upload.metadata());
            return stored;
        }).when(registration).complete();
        doAnswer(call -> {
            bytes.writeTo(call.getArgument(4, OutputStream.class));
            return Optional.of(new ArtifactContentReadReceipt(stored.version(), stored.sha256(), bytes.size()));
        }).when(port).copyArtifactContent(anyString(), anyString(), anyString(), any(), any(), anyLong());
    }

    private SourceGroundedCrossModalResultMapper.Grounding grounding(MultimodalOperationSpec spec) {
        var fused = MultimodalOperationSpec.fusedResult(spec, children);
        var entries = (List<?>) fused.get("observations");
        var dimensions = new java.util.LinkedHashMap<String, SourceGroundedCrossModalResultMapper.Dimension>();
        for (int i = 0; i < spec.children().size(); i++) {
            var child = spec.children().get(i);
            var entry = (Map<?, ?>) entries.get(i);
            String ref = MediaArtifactVersionReference.from(childArtifact(child.childKey())).canonicalRef();
            dimensions.put(child.childKey(), new SourceGroundedCrossModalResultMapper.Dimension(child.childKey(),
                    child.jobType(), ref, child.artifactSha256(), spec.sourceClock().evidenceRef(),
                    (String) entry.get("childResultDigest")));
        }
        return new SourceGroundedCrossModalResultMapper.Grounding(spec.specDigest(), "test-profile", "test-method",
                "sha256:" + SHA, REF.canonicalRef(), spec.sourceClock(), dimensions,
                SourceGroundedCrossModalResultValidator.ResultDisposition.ABSTAINED, List.of(), List.of("unresolved.v1"));
    }

    private static MediaArtifact childArtifact(String key) {
        return new MediaArtifact("tenant", "owner", key, key + "-v1", key, "application/octet-stream", 4, SHA,
                "store-" + key, "CONFIDENTIAL", NOW, NOW.plusSeconds(3600), SOURCE.metadata());
    }

    private UploadSession session(UploadStatus status) {
        return new UploadSession("upload", "tenant", "owner", upload.fileName(), upload.contentType(),
                upload.expectedSizeBytes(), upload.expectedSha256(), upload.classification(), upload.retention(),
                NOW, NOW.plusSeconds(300), bytes.size(), (bytes.size() + 63) / 64, status, upload.metadata());
    }

    private static ProcessingJob parent(JobStatus status, Map<String, Object> result) {
        return new ProcessingJob("job", "req", "tenant", "owner", "src", JobType.MULTIMODAL,
                MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID, status, NOW, NOW,
                status == JobStatus.RUNNING ? null : NOW, result, "", 1, "sha256:" + SHA, "sha256:" + SHA, OP, 1L);
    }

    private static ProcessingJob child(JobType type, String key) {
        return new ProcessingJob("job-" + key, "req:" + key, "tenant", "owner", key, type, "provider",
                JobStatus.COMPLETED, NOW, NOW, NOW, Map.of(), "", 1, "sha256:" + SHA, "sha256:" + SHA);
    }

    private ProcessingContext context() {
        var spec = new MultimodalOperationSpec(MultimodalOperationSpec.SPEC_VERSION,
                "media.multimodal.analyze.cross-modal", OP, 1, "src", SOURCE.version().value(), SHA,
                List.of(new MultimodalOperationSpec.ChildOperationSpec("speech", JobType.SPEECH_TO_TEXT,
                                "speech", "sha256:" + SHA, SHA, "provider", "v1", Map.of()),
                        new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                                "vision", "sha256:" + SHA, SHA, "provider", "v1", Map.of())),
                new MultimodalOperationSpec.SourceClockBinding("clock.v1", 1000, 0, "clock", 1000),
                Map.of("sourceVersionId", SOURCE.versionId(), "childVersionIds", Map.of("speech", "speech-v1", "vision", "vision-v1"),
                        "analysisRequest", Map.of("dimensions", List.copyOf(DIMENSIONS),
                        "criteria", Map.of("profileRef", "test-profile", "analysisMethodRef", "test-method",
                                "subjectRefs", List.of("subject.v1"), "configurationDigest", "sha256:" + SHA,
                                "purposeRef", "purpose.v1"))));
        return new ProcessingContext(new ProcessingJobRequest("req", "tenant", "owner", "corr", "src",
                SOURCE.version().value(), JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                MediaGovernanceContext.compatibilityDefault(), OP, 1L), SOURCE, new Cancellation(), null, null, sourceEvidence("clock.v1"), dispatcher);
    }

    private static MediaSourceAuthorizationContracts.Evidence sourceEvidence(String clockRef) {
        return new MediaSourceAuthorizationContracts.Evidence("test-authority", "decision", "tenant", "owner", "owner",
                SOURCE.artifactId(), SOURCE.version(), SOURCE.sha256(), "MULTIMODAL", "analysis",
                MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID, "multimodal-delegating-v1",
                ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE, Set.of("MULTIMODAL"),
                Set.of("local"), Set.of(ProviderDataRetention.NONE), "rights", "policy", "", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", clockRef, 0, NOW.minusSeconds(1), NOW.plusSeconds(300), SOURCE.versionId(),
                MediaSourceAuthorizationContracts.UseMode.PROCESSING, null, null);
    }
}
