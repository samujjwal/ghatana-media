package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaCapabilityNotAdmittedException;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaChildJobDispatcher;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaGovernanceContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave-2 multimodal/vision admission boundaries, durable spec binding and authenticated
 * child-dispatch rejection coverage over the canonical runtime path.
 */
class MediaRuntimeMultimodalAdmissionTest {

    private static final String TARGET_OPERATION_REF =
            "media.operation.capability.media-multimodal-observe-source-grounded";
    private static final String TARGET_CAPABILITY_REF = "media.multimodal.observe.source-grounded";

    @Test
    void pinnedParentProviderVersionRejectsReplacement() {
        var provider = mmProvider(new AtomicInteger());
        String digest = "a".repeat(64);
        var spec = new MultimodalOperationSpec(MultimodalOperationSpec.SPEC_VERSION, TARGET_CAPABILITY_REF,
                TARGET_OPERATION_REF, 1, "source", "sha256:" + digest, digest,
                List.of(new MultimodalOperationSpec.ChildOperationSpec(
                        "stt", JobType.SPEECH_TO_TEXT, "source", "sha256:" + digest, digest, "", Map.of())),
                null, Map.of());
        MediaRuntime.requireParentProviderVersion(spec, provider);
        MediaRuntime.requireParentProviderVersion(spec.withParentProvider(
                new MultimodalOperationSpec.ProviderBinding(provider.providerId(), "v1")), provider);
        for (var pin : List.of(new MultimodalOperationSpec.ProviderBinding(provider.providerId(), "v2"),
                new MultimodalOperationSpec.ProviderBinding("other-provider", "v1"))) {
            assertThatThrownBy(() -> MediaRuntime.requireParentProviderVersion(spec.withParentProvider(pin), provider))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE));
        }
    }

    @Test
    void pinnedChildProviderVersionRejectsReplacementAndDisablesFallback() {
        var provider = sttProvider();
        assertThat(MediaRuntime.requireChildProviderVersion(List.of(provider), "v1", JobType.SPEECH_TO_TEXT))
                .containsExactly(provider);
        assertThat(MediaRuntime.requireChildProviderVersion(List.of(provider), "", JobType.SPEECH_TO_TEXT))
                .containsExactly(provider);
        assertThatThrownBy(() -> MediaRuntime.requireChildProviderVersion(
                List.of(provider), "v2", JobType.SPEECH_TO_TEXT))
                .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                        .isEqualTo(MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE));
    }

    @Test
    void jobByRequestIdUsesTheAuthenticatedTenantAndPrincipalScope() throws Exception {
        var root = Files.createTempDirectory("media-mm-request-readback-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        Instant createdAt = Instant.parse("2026-11-25T12:00:00Z");
        jobStore.create(new ProcessingJob("job-request-readback", "request-readback", "tenant-a", "principal-a",
                "artifact-a", JobType.VISION, "provider-a", JobStatus.ACCEPTED, createdAt, null, null,
                Map.of(), "", 1, "", "a".repeat(64)));
        var runtime = runtime(root, jobStore, List.of(), null);
        var owner = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-a", createdAt);
        var otherPrincipal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-a", "principal-b", createdAt);
        var otherTenant = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                "tenant-b", "principal-a", createdAt);
        try {
            assertThat(runtime.jobByRequestId("request-readback", owner))
                    .contains(jobStore.find("tenant-a", "job-request-readback").orElseThrow());
            assertThat(runtime.jobByRequestId("request-readback", otherPrincipal)).isEmpty();
            assertThat(runtime.jobByRequestId("request-readback", otherTenant)).isEmpty();
            assertThat(runtime.jobByRequestId("other-request", owner)).isEmpty();
            assertThat(runtime.jobByRequestId("request-readback", null)).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @FunctionalInterface
    interface QualifiedHostProbe {
        void verify(MediaRuntime runtime, MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
                    com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source, java.nio.file.Path root,
                    Map<String, Object> sttParameters, AtomicInteger resolutions, AtomicInteger checks,
                    com.ghatana.media.runtime.MediaSourceRightsAdministration rights) throws Exception;
    }

    static void explicitlyQualifiedCrossModalRunsThroughCanonicalRuntimeAndReadsTypedResult(
            java.nio.file.Path root) throws Exception {
        var actor = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal("tenant-a", "principal-a", Instant.now());
        explicitlyQualifiedCrossModalRunsThroughCanonicalRuntimeAndReadsTypedResult(root, actor,
                (runtime, principal, source, directory, parameters, resolutions, checks, rights) ->
                        new MediaJ25QualifiedHostProbe().verify(runtime, principal, source, directory, parameters,
                                resolutions, checks, rights));
    }

    static void explicitlyQualifiedCrossModalRunsThroughCanonicalRuntimeAndReadsTypedResult(
            java.nio.file.Path root, MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
            QualifiedHostProbe hostProbe) throws Exception {
        String principalId = actor.principalId();
        // The authority and child providers are test fixtures. This exercises the real
        // runtime, orchestration, upload and typed readback without asserting model qualification.
        var store = new com.ghatana.media.provider.aws.PostgresqlMediaJobStore();
        var artifacts = com.ghatana.media.provider.aws.SignedFixtureArtifactStore.create();
        var target = new java.util.concurrent.atomic.AtomicReference<MediaRuntime>();
        var publicationResolutions = new AtomicInteger();
        var publicationChecks = new AtomicInteger();
        var port = (com.ghatana.media.runtime.MediaProcessingRuntimePort) Proxy.newProxyInstance(
                com.ghatana.media.runtime.MediaProcessingRuntimePort.class.getClassLoader(),
                new Class<?>[] {com.ghatana.media.runtime.MediaProcessingRuntimePort.class}, (proxy, method, args) -> {
                    try { return method.invoke(target.get(), args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
        var authority = new com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher.Authority() {
            @Override public java.util.Optional<com.ghatana.multimodal.engine.SourceGroundedCrossModalResultMapper.Grounding>
                    resolveGrounding(ProcessingContext context,
                            com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext attempt,
                            List<ProcessingJob> children,
                            MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor) {
                // Test-only abstention: bind both actual durable child results and the exact
                // admitted source clock. No semantic claim or production qualification is asserted.
                if (!"tenant-a".equals(actor.tenantId()) || !principalId.equals(actor.principalId())) {
                    return java.util.Optional.empty();
                }
                var spec = MultimodalOperationSpec.from(context.request());
                var entries = (List<?>) MultimodalOperationSpec.fusedResult(spec, children).get("observations");
                var dims = new java.util.LinkedHashMap<String,
                        com.ghatana.multimodal.engine.SourceGroundedCrossModalResultMapper.Dimension>();
                for (int i = 0; i < spec.children().size(); i++) {
                    var child = spec.children().get(i);
                    String dimension = child.jobType() == JobType.SPEECH_TO_TEXT ? "speech" : "vision";
                    dims.put(dimension, new com.ghatana.multimodal.engine.SourceGroundedCrossModalResultMapper.Dimension(
                            child.childKey(), child.jobType(), new com.ghatana.media.runtime.MediaArtifactVersionReference(
                                    child.artifactId(), context.artifact().versionId()).canonicalRef(), child.artifactSha256(),
                            spec.sourceClock().evidenceRef(), (String) ((Map<?, ?>) entries.get(i)).get("childResultDigest")));
                }
                return java.util.Optional.of(new com.ghatana.multimodal.engine.SourceGroundedCrossModalResultMapper.Grounding(
                        spec.specDigest(), "fixture-profile", "fixture-method", "sha256:" + "a".repeat(64),
                        com.ghatana.media.runtime.MediaArtifactVersionReference.from(context.artifact()).canonicalRef(),
                        spec.sourceClock(), dims,
                        com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ResultDisposition.ABSTAINED,
                        List.of(), List.of("fixture.no-semantic-claims")));
            }
            @Override public java.util.Optional<com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher.Resolved>
                    resolve(com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext context,
                    com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext attempt,
                    List<ProcessingJob> children, int limit) {
                publicationResolutions.incrementAndGet();
                var actor = context.requireChildDispatcher().authenticatedPrincipal().orElse(null);
                if (actor == null) return java.util.Optional.empty();
                String source = com.ghatana.media.runtime.MediaArtifactVersionReference.from(context.artifact()).canonicalRef();
                String json = """
                        {"resultDisposition":"ABSTAINED","sourceRefs":["%s"],"claims":[],"reasonRefs":["fixture.no-semantic-claims"]}
                        """.formatted(source);
                return java.util.Optional.of(new com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher.Resolved(
                        actor, json.getBytes(StandardCharsets.UTF_8)));
            }
            @Override public boolean current(com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext context,
                    com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext attempt,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
                    com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ResultContent content) {
                publicationChecks.incrementAndGet();
                return actor.tenantId().equals("tenant-a") && actor.principalId().equals(principalId);
            }
            @Override public java.util.Optional<com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher.Admission>
                    resolveAdmission(ProcessingJobRequest request,
                    com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source, String provider, String version,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor) {
                var now = Instant.now();
                return java.util.Optional.of(new com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher.Admission(
                        actor.tenantId(), actor.principalId(), request.requestId(), provider, version,
                        MultimodalOperationSpec.from(request),
                        new com.ghatana.media.runtime.MediaProductionAdmissionBinding.ProviderQualification(provider,
                                "fixture.qualification", "fixture.rights", "sha256:" + "a".repeat(64), true),
                        "fixture.policy", now.minusSeconds(1), now.plusSeconds(60)));
            }
        };
        var publisher = new com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher(
                port, authority, 4096, 32, Duration.ofMinutes(2));
        var provider = new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider(publisher);
        try (var rights = new com.ghatana.media.provider.aws.PostgresqlMediaSourceRightsAdministration();
             var sourceAuthority = new com.ghatana.media.provider.aws.PostgresqlMediaSourceAuthorizationAuthority(
                     new FixtureAllowPolicy(), "policy-v1");
             var runtime = new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_048_576, 4096, 1_048_576,
                        Duration.ofSeconds(20), 8, "", "", false, false, root),
                artifacts, store,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(20)), MediaLifecyclePublisher.disabled(),
                List.of(provider, qualifiedFixtureChild(sttProvider()), qualifiedFixtureChild(visionProvider(Map.of("caption", "fixture")))),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(), sourceAuthority,
                new com.ghatana.media.provider.aws.PostgresqlMediaTranscriptStore(),
                MediaSttFixtureQualifications.profileA(), Clock.systemUTC())) {
            target.set(runtime);
            // A real PCM WAV container with a one-second silent test signal.
            var wav = java.nio.ByteBuffer.allocate(44 + 32_000).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + 32_000)
                    .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                    .putShort((short) 1).putShort((short) 1).putInt(16_000).putInt(32_000)
                    .putShort((short) 2).putShort((short) 16)
                    .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(32_000);
            byte[] bytes = wav.array();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                    "tenant-a", principalId, "source.wav", "audio/wav", bytes.length, sha,
                    "CONFIDENTIAL", Duration.ofMinutes(10), sourceClockMetadata()), "qualified-upload",
                    actor, "qualified-upload-correlation", "workspace-a");
            for (int offset = 0, index = 0; offset < bytes.length; offset += 4096, index++) {
                runtime.appendChunk("tenant-a", principalId, upload.uploadId(), index,
                        java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + 4096)));
            }
            var source = runtime.completeUpload(actor, upload.uploadId());
            var forgedAttempt = new com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext(
                    "tenant-a", "parent-a", "request-a", 1, 1, "a".repeat(64), "operation-a", "receipt-a");
            var ordinary = new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                    "tenant-a", principalId, "cross-modal-result.json", "application/json", 2,
                    "b".repeat(64), "CONFIDENTIAL", Duration.ofMinutes(1), Map.of());
            assertThatThrownBy(() -> artifacts.beginWithLifecycleIntent(ordinary, "mm-result:" + "b".repeat(64),
                    "CONFIDENTIAL", "correlation-a", "workspace-a"))
                    .isInstanceOf(SecurityException.class).hasMessageContaining("private");
            assertThatThrownBy(() -> artifacts.beginCrossModalResult(ordinary, "mm-result:" + "b".repeat(64),
                    "CONFIDENTIAL", "correlation-a", "workspace-a", forgedAttempt))
                    .isInstanceOf(SecurityException.class).hasMessageContaining("exact dispatch");
            assertThatThrownBy(() -> artifacts.completeCrossModalResult("tenant-a", principalId, upload.uploadId(),
                    "CONFIDENTIAL", "workspace-a", forgedAttempt))
                    .isInstanceOf(SecurityException.class).hasMessageContaining("exact dispatch");
            rights.register(new com.ghatana.media.runtime.MediaSourceRightsAdministration.RegisterRequest(
                    "tenant-a", principalId, source.artifactId(), source.versionId(), source.sha256(), principalId,
                    MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                    MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT, "",
                    Set.of("multimodal", "speech_to_text", "vision", "caption_version_write"), Set.of("mm-observe"),
                    Set.of("local"), Set.of(ProviderDataRetention.NONE), "fixture-clock-evidence",
                    "provenance://test/qualified-cross-modal", Instant.now().plusSeconds(3600), "fixture-rights",
                    "workspace-a"), actor);
            var children = List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("speech", JobType.SPEECH_TO_TEXT, source.artifactId(),
                            source.version().value(), source.sha256(), "test-stt", "v1", sttParameters()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION, source.artifactId(),
                            source.version().value(), source.sha256(), "test-vision", "v1", Map.of()));
            var spec = new MultimodalOperationSpec(MultimodalOperationSpec.SPEC_VERSION,
                    "media.multimodal.analyze.cross-modal", "media.operation.capability.media-multimodal-analyze-cross-modal", 1,
                    source.artifactId(), source.version().value(), source.sha256(), children,
                    new MultimodalOperationSpec.SourceClockBinding("fixture-clock-evidence", 1, 0, "fixture-clock", 1),
                    Map.of("sourceVersionId", source.versionId(),
                            "childVersionIds", Map.of("speech", source.versionId(), "vision", source.versionId()),
                            "analysisRequest", Map.of("dimensions", List.of("speech", "vision"),
                            "criteria", Map.of("subjectRefs", List.of("fixture-subject"),
                                    "analysisMethodRef", "fixture-method", "profileRef", "fixture-profile",
                                    "configurationDigest", "sha256:" + "a".repeat(64), "purposeRef", "mm-observe"))));
            var request = new ProcessingJobRequest("req-mm", "tenant-a", principalId, "correlation-mm",
                    source.artifactId(), source.version().value(), JobType.MULTIMODAL, "",
                    Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                    governance(), spec.operationRef(), (long) spec.operationVersion());
            var submitted = runtime.submit(request, actor, "workspace-a");
            ProcessingJob observed = submitted;
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while ((observed.status() == JobStatus.ACCEPTED || observed.status() == JobStatus.RUNNING)
                    && System.nanoTime() < deadline) {
                Thread.sleep(30);
                observed = runtime.job("tenant-a", principalId, submitted.jobId()).orElseThrow();
            }
            assertThat(observed.status()).as("parent result: %s", observed).isEqualTo(JobStatus.COMPLETED);
            var result = new com.ghatana.multimodal.engine.SourceGroundedCrossModalResultReader(port, 4096)
                    .readCompleted(actor, submitted.jobId(), com.ghatana.media.runtime.MediaArtifactVersionReference.from(source),
                            Set.of("speech", "vision")).orElseThrow();
            assertThat(result.content().resultDisposition())
                    .isEqualTo(com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ResultDisposition.ABSTAINED);
            assertThat(runtime.submit(request, actor, "workspace-a").jobId()).isEqualTo(submitted.jobId());
            assertThat(store.list("tenant-a", 100)).hasSize(3);
            // Exercise the actual Tools host against this same isolated typed-result runtime.
            hostProbe.verify(runtime, actor, source, root, sttParameters(),
                    publicationResolutions, publicationChecks, rights);
        }
    }

    /** Explicit policy fixture; real source records and issued decisions are persisted by the authority. */
    private static final class FixtureAllowPolicy implements com.ghatana.governance.PolicyEngine {
        @Override public java.util.concurrent.CompletionStage<com.ghatana.governance.PolicyDecisionRecord> evaluate(
                com.ghatana.governance.PolicyEvaluationRequest request) {
            var now = Instant.now();
            var context = new com.ghatana.governance.PolicyEvaluationContext(
                    request.principalId(), request.tenantId(), request.actionClass(), request.targetType(),
                    request.targetId(), request.toolId(), request.criticality(), request.reversibility(),
                    request.attributes(), now, request.correlationId(), request.verifiedContext());
            return CompletableFuture.completedFuture(new com.ghatana.governance.PolicyDecisionRecord(
                    "fixture-policy-decision", com.ghatana.governance.PolicyDecisionOutcome.ALLOW,
                    List.of("policy-v1:fixture"), List.of("fixture"), List.of("test fixture"), context, now,
                    null, "policy-v1", List.of(com.ghatana.governance.PolicyReasonCode.POLICY_ALLOWED)));
        }
        @Override public java.util.concurrent.CompletionStage<Boolean> policyExists(String id) {
            return CompletableFuture.completedFuture("policy-v1".equals(id));
        }
        @Override public java.util.concurrent.CompletionStage<Boolean> policyExists(String id, String version) {
            return policyExists(id);
        }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
        @Override public com.ghatana.governance.PolicyEngineLifecycle.State lifecycleState() {
            return com.ghatana.governance.PolicyEngineLifecycle.State.OPEN;
        }
        @Override public long inFlightEvaluations() { return 0; }
        @Override public com.ghatana.governance.PolicyEngineLifecycle.Result drain(Duration timeout) {
            return new com.ghatana.governance.PolicyEngineLifecycle.Result(
                    com.ghatana.governance.PolicyEngineLifecycle.State.DRAINED, 0);
        }
        @Override public com.ghatana.governance.PolicyEngineLifecycle.Result close(Duration timeout) {
            return new com.ghatana.governance.PolicyEngineLifecycle.Result(
                    com.ghatana.governance.PolicyEngineLifecycle.State.CLOSED, 0);
        }
    }

    private static MediaProcessingProvider qualifiedFixtureChild(MediaProcessingProvider delegate) {
        return (MediaProcessingProvider) Proxy.newProxyInstance(MediaProcessingProvider.class.getClassLoader(),
                new Class<?>[] {MediaProcessingProvider.class}, (proxy, method, args) -> {
                    if (method.getName().equals("prepareAttemptIdentity")) {
                        var attempt = (com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext) args[2];
                        return java.util.Optional.of(new com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptIdentity(
                                "fixture-operation:" + attempt.jobId(), "fixture-receipt:" + attempt.jobId()));
                    }
                    if (method.getName().equals("processAttempt")) {
                        var context = (ProcessingContext) args[0];
                        var attempt = (com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext) args[1];
                        Map<String, Object> result = context.request().jobType() == JobType.SPEECH_TO_TEXT
                                ? Map.of("text", "fixture", "semanticObservations", Map.of(
                                        "requestFingerprint", attempt.requestFingerprint(),
                                        "glossaryApplication", Map.of("disposition", "NOT_REQUESTED"),
                                        "transcriptResponse", Map.of(
                                                "sourceArtifactVersionRef", context.artifact().version().value(),
                                                "requestFingerprint", attempt.requestFingerprint(),
                                                "transcriptText", "fixture", "glossaryDisposition", "NOT_REQUESTED",
                                                "transcriptVersionRef", "transcript:v1:sha256:" + "b".repeat(64))))
                                : Map.of("caption", "fixture");
                        return CompletableFuture.completedFuture(new com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission(
                                com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality.SUCCEEDED,
                                "fixture-operation:" + attempt.jobId(), "fixture-receipt:" + attempt.jobId(),
                                result, "b".repeat(64), Instant.now()));
                    }
                    try { return method.invoke(delegate, args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
    }

    @Test
    void authenticatedPortSubmitRejectsMismatchedPrincipal() throws Exception {
        var root = Files.createTempDirectory("media-mm-auth-");
        var runtime = runtime(root, List.of(), null);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            ProcessingJobRequest request = mmRequest(source, spec(source, List.of()));
            var wrongPrincipal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "other-principal", Instant.now());
            assertThatThrownBy(() -> runtime.submit(request, wrongPrincipal))
                    .isInstanceOf(SecurityException.class);
        } finally {
            runtime.close();
        }
    }

    @Test
    void multimodalAdmissionRejectsTargetOperationThatDiffersFromValidatedSpec() throws Exception {
        var root = Files.createTempDirectory("media-mm-operation-binding-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtimeWithAuthority(
                root, jobStore, List.of(mmProvider(calls)), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var valid = mmRequest(source, spec(source, List.of()));
            var mismatched = new ProcessingJobRequest(
                    valid.requestId(), valid.tenantId(), valid.principalId(), valid.correlationId(),
                    valid.artifactId(), valid.expectedArtifactVersion(), valid.jobType(), valid.providerHint(),
                    valid.parameters(), valid.governanceContext(),
                    "media.operation.capability.media-multimodal-describe", 1L);
            var missingBinding = new ProcessingJobRequest(
                    valid.requestId(), valid.tenantId(), valid.principalId(), valid.correlationId(),
                    valid.artifactId(), valid.expectedArtifactVersion(), valid.jobType(), valid.providerHint(),
                    valid.parameters(), valid.governanceContext());

            assertThatThrownBy(() -> submitAuthenticated(runtime, mismatched))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .hasMessageContaining("canonical target operation binding");
            assertThatThrownBy(() -> submitAuthenticated(runtime, missingBinding))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .hasMessageContaining("canonical target operation binding");
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void publicUploadCannotImpersonateCrossModalResultRegistration() throws Exception {
        var root = Files.createTempDirectory("media-mm-reserved-upload-");
        try (var runtime = runtimeWithAuthority(root, new LocalMediaRuntimeSupport.JobStore(),
                List.of(sttProvider()), allowAllAuthority())) {
            assertThatThrownBy(() -> artifact(runtime, "tenant-a", "principal-a",
                    Map.of("contentSchemaRef", "media.multimodal.result-content.cross-modal.v1"), "workspace-a"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("parent dispatch");
            var upload = new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest("tenant-a",
                    "principal-a", "result.json", "application/json", 2, "a".repeat(64),
                    "CONFIDENTIAL", Duration.ofMinutes(1), Map.of());
            assertThatThrownBy(() -> runtime.beginUpload(upload, "mm-result:" + "b".repeat(64)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("parent dispatch");
        }
    }

    @Test
    void everyCanonicalMultimodalOperationRemainsNotAdmittedBeforeEffects() throws Exception {
        var root = Files.createTempDirectory("media-mm-canonical-operations-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger providerCalls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, jobStore,
                List.of(countProviderCalls(new com.ghatana.audio.video.multimodal.engine
                        .DelegatingMultimodalProvider(), providerCalls),
                        countProviderCalls(sttProvider(), providerCalls),
                        countProviderCalls(visionProvider(Map.of()), providerCalls)),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var canonicalOperations = Map.of(
                    "media.multimodal.analyze.cross-modal",
                    "media.operation.capability.media-multimodal-analyze-cross-modal",
                    "media.multimodal.describe",
                    "media.operation.capability.media-multimodal-describe",
                    "media.multimodal.summarize",
                    "media.operation.capability.media-multimodal-summarize",
                    "media.multimodal.extract.structured",
                    "media.operation.capability.media-multimodal-extract-structured",
                    "media.multimodal.associate.speaker-face",
                    "media.operation.capability.media-multimodal-associate-speaker-face",
                    "media.multimodal.relate.scene-audio",
                    "media.operation.capability.media-multimodal-relate-scene-audio",
                    "media.multimodal.observe.source-grounded", TARGET_OPERATION_REF);
            var sttChild = new MultimodalOperationSpec.ChildOperationSpec(
                    "stt", JobType.SPEECH_TO_TEXT, source.artifactId(), source.version().value(),
                    source.sha256(), "", sttParameters());
            var visionChild = new MultimodalOperationSpec.ChildOperationSpec(
                    "vision", JobType.VISION, source.artifactId(), source.version().value(),
                    source.sha256(), "", Map.of());

            for (var operation : canonicalOperations.entrySet()) {
                var spec = new MultimodalOperationSpec(
                        MultimodalOperationSpec.SPEC_VERSION,
                        operation.getKey(), operation.getValue(), 1,
                        source.artifactId(), source.version().value(), source.sha256(),
                        List.of(sttChild, visionChild), null, Map.of("purpose", "mm-observe",
                                "sourceVersionId", source.versionId(),
                                "childVersionIds", Map.of("stt", source.versionId(), "vision", source.versionId())));
                assertMappedMultimodalNotAdmitted(
                        () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                        jobStore, providerCalls);
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void visionTargetOperationWithoutTypedAdapterIsRejectedBeforeProviderDispatch() throws Exception {
        var root = Files.createTempDirectory("media-vision-operation-binding-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(visionProvider(Map.of(), calls)), null);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var request = new ProcessingJobRequest(
                    "req-vision-bound-operation", "tenant-a", "principal-a", "correlation-vision-bound-operation",
                    source.artifactId(), source.version().value(), JobType.VISION, "", Map.of(), governance(),
                    "media.operation.capability.media-vision-detect", 1L);

            assertThatThrownBy(() -> submitAuthenticated(runtime, request))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                    .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                            .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED))
                    .hasMessageContaining("canonical VISION operation binding");
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isZero();
        } finally {
            runtime.close();
        }
    }

    @Test
    void multimodalJobWithoutAuthorityIsNotAdmitted() throws Exception {
        var root = Files.createTempDirectory("media-mm-noauth-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtime(root, jobStore, List.of(mmProvider(calls)), null);
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            assertThatThrownBy(() -> runtime.submit(mmRequest(source, spec(source, List.of()))))
                    .isInstanceOf(MediaCapabilityNotAdmittedException.class);
            assertThat(jobStore.list("tenant-a", 100)).isEmpty();
            assertThat(calls.get()).isEqualTo(0);
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalJobIsNotAdmittedBeforeProviderOrChildDispatch() throws Exception {
        var root = Files.createTempDirectory("media-mm-admit-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger providerCalls = new AtomicInteger();
        var mm = countProviderCalls(new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider(),
                providerCalls);
        var stt = countProviderCalls(sttProvider(), providerCalls);
        // The real composition provider is eligible only when both child modalities
        // are bound, even though this operation declares an STT child only.
        var vision = countProviderCalls(visionProvider(Map.of()), providerCalls);
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt, vision), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var child = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            child.artifactId(), child.version().value(), child.sha256(), "",
                            sttParameters())));
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                    jobStore, providerCalls, "req-mm:stt");
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalWorkspaceSubmissionIsNotAdmittedBeforeChildDispatch() throws Exception {
        var root = Files.createTempDirectory("media-mm-child-workspace-match-");
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var workspaceStore = workspaceTrackingJobStore(backingStore);
        AtomicInteger providerCalls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, workspaceStore.store(),
                List.of(countProviderCalls(new com.ghatana.audio.video.multimodal.engine
                        .DelegatingMultimodalProvider(), providerCalls),
                        countProviderCalls(visionProvider(Map.of()), providerCalls)), allowAllAuthority());
        try {
            String workspaceId = "workspace-mm-parent";
            var source = artifact(runtime, "tenant-a", "principal-a", Map.of(), workspaceId);
            var child = artifact(runtime, "tenant-a", "principal-a", Map.of(), workspaceId);
            var spec = spec(source, List.of(new MultimodalOperationSpec.ChildOperationSpec(
                    "vision", JobType.VISION, child.artifactId(), child.version().value(),
                    child.sha256(), "", Map.of())));
            var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());

            assertMappedMultimodalNotAdmitted(
                    () -> runtime.submit(mmRequest(source, spec), authenticated, workspaceId),
                    backingStore, providerCalls, "req-mm:vision");
            assertThat(workspaceStore.workspaceByJob()).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void workspaceBoundMultimodalParentsAreNotAdmittedBeforeWorkspaceChecks() throws Exception {
        assertMultimodalChildWorkspaceRejected("workspace-mm-other");
        assertMultimodalChildWorkspaceRejected(null);
    }

    @Test
    void mappedVisionAndSttChildrenAreNotAdmittedBeforeFusion() throws Exception {
        var root = Files.createTempDirectory("media-mm-vision-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger providerCalls = new AtomicInteger();
        var mm = countProviderCalls(new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider(),
                providerCalls);
        var stt = countProviderCalls(sttProvider(Map.of("text", "grounded transcript",
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "transcript-span", 0, 48_000, "src-clock", 48_000)))), providerCalls);
        var vision = countProviderCalls(visionProvider(Map.of(
                "detections", List.of(Map.of(
                        "label", "synthetic-object",
                        "confidence", 0.9,
                        "boundingBox", Map.of("x", 0.1, "y", 0.1, "w", 0.2, "h", 0.2))),
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "frame-window", 14_400, 43_200, "src-clock", 48_000)))), providerCalls);
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt, vision),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var sttChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var visionChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = clockedSpec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            sttChild.artifactId(), sttChild.version().value(),
                            sttChild.sha256(), "", sttParameters()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            visionChild.artifactId(), visionChild.version().value(),
                            visionChild.sha256(), "", Map.of())));
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                    jobStore, providerCalls, "req-mm:stt", "req-mm:vision");
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalWithUnrelatedChildClockIsNotAdmittedBeforeFusion() throws Exception {
        var root = Files.createTempDirectory("media-mm-wrongclock-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger providerCalls = new AtomicInteger();
        var mm = countProviderCalls(new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider(),
                providerCalls);
        var stt = countProviderCalls(sttProvider(Map.of("text", "grounded transcript",
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "transcript-span", 0, 48_000, "src-clock", 48_000)))), providerCalls);
        var vision = countProviderCalls(visionProvider(Map.of(
                "detections", List.of(Map.of("label", "synthetic-object")),
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation(
                        "frame-window", 14_400, 43_200, "other-clock", 48_000)))), providerCalls);
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt, vision),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var sttChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var visionChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = clockedSpec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            sttChild.artifactId(), sttChild.version().value(),
                            sttChild.sha256(), "", sttParameters()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            visionChild.artifactId(), visionChild.version().value(),
                            visionChild.sha256(), "", Map.of())));
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                    jobStore, providerCalls, "req-mm:stt", "req-mm:vision");
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalOperationIsNotAdmittedBeforeRightsCheck() throws Exception {
        var root = Files.createTempDirectory("media-mm-deny-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mmProvider(calls)),
                denyAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec(source, List.of()))),
                    jobStore, calls, "req-mm:stt");
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalIsNotAdmittedBeforeStaleChildRead() throws Exception {
        var root = Files.createTempDirectory("media-mm-stalechild-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger calls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mmProvider(calls)),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            String fakeSha = "0".repeat(64);
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            "missing-artifact", "sha256:" + fakeSha, fakeSha, "", Map.of())));
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                    jobStore, calls);
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalParentCancellationSubmissionIsNotAdmitted() throws Exception {
        var root = Files.createTempDirectory("media-mm-cancel-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var nativeCancellationEvents = new CopyOnWriteArrayList<CapturedNativeCancellationEvent>();
        MediaJobStore recordingJobStore = recordingNativeCancellationStore(jobStore, nativeCancellationEvents);
        AtomicInteger providerCalls = new AtomicInteger();
        var mm = countProviderCalls(new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider(),
                providerCalls);
        var stt = countProviderCalls(pendingCancellableSttProvider(), providerCalls);
        var runtime = runtimeWithAuthority(root, recordingJobStore, List.of(mm, stt), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var child = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            child.artifactId(), child.version().value(), child.sha256(), "",
                            sttParameters())));
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                    jobStore, providerCalls, "req-mm:stt");
            assertThat(nativeCancellationEvents).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalParentCancellationDoesNotDispatchUnconfirmedChild() throws Exception {
        var root = Files.createTempDirectory("media-mm-cancel-unconfirmed-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        AtomicInteger providerCalls = new AtomicInteger();
        var mm = countProviderCalls(new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider(),
                providerCalls);
        var stt = countProviderCalls(pendingSttProvider(
                com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome.REQUESTED_UNCONFIRMED),
                providerCalls);
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt), allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var child = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            child.artifactId(), child.version().value(), child.sha256(), "",
                            sttParameters())));
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                    jobStore, providerCalls, "req-mm:stt");
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalFanoutIsNotAdmittedBeforeAnyChildSubmission() throws Exception {
        var root = Files.createTempDirectory("media-mm-partial-");
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var nativeCancellationEvents = new CopyOnWriteArrayList<CapturedNativeCancellationEvent>();
        var directLifecycleEvents = new CopyOnWriteArrayList<String>();
        MediaJobStore jobStore = recordingNativeCancellationStore(backingStore, nativeCancellationEvents);
        AtomicInteger providerCalls = new AtomicInteger();
        var mm = countProviderCalls(new com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider(),
                providerCalls);
        var stt = countProviderCalls(pendingCancellableSttProvider(), providerCalls);
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mm, stt),
                denyOperationAuthority(JobType.VISION.name()), recordingLifecyclePublisher(directLifecycleEvents));
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var sttChild = artifact(runtime, "tenant-a", "principal-a", sourceClockMetadata());
            var deniedChild = artifact(runtime, "tenant-a", "principal-a");
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            sttChild.artifactId(), sttChild.version().value(), sttChild.sha256(), "",
                            sttParameters()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            deniedChild.artifactId(), deniedChild.version().value(),
                            deniedChild.sha256(), "", Map.of())));
            assertMappedMultimodalNotAdmitted(
                    () -> submitAuthenticated(runtime, mmRequest(source, spec)),
                    backingStore, providerCalls, "req-mm:stt", "req-mm:vision");
            assertThat(nativeCancellationEvents).isEmpty();
            assertThat(directLifecycleEvents).isEmpty();
        } finally {
            runtime.close();
        }
    }

    @Test
    void mappedMultimodalIsNotAdmittedBeforeForeignChildRead() throws Exception {
        var root = Files.createTempDirectory("media-mm-foreign-");
        var jobStore = new LocalMediaRuntimeSupport.JobStore();
        var calls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, jobStore, List.of(mmProvider(calls)),
                allowAllAuthority());
        try {
            var source = artifact(runtime, "tenant-a", "principal-a");
            var foreign = artifact(runtime, "tenant-a", "principal-b");
            var spec = spec(source, List.of(
                    new MultimodalOperationSpec.ChildOperationSpec("stt", JobType.SPEECH_TO_TEXT,
                            foreign.artifactId(), foreign.version().value(), foreign.sha256(), "",
                            sttParameters())));
            assertMappedMultimodalNotAdmitted(
                    () -> runtime.submit(mmRequest(source, spec), new MediaSourceAuthorizationContracts
                            .AuthenticatedPrincipal("tenant-a", "principal-a", Instant.now())),
                    jobStore, calls);
        } finally {
            runtime.close();
        }
    }

    // ── Fixtures ────────────────────────────────────────────────────────────

    private static void assertMappedMultimodalNotAdmitted(
            Runnable submission, LocalMediaRuntimeSupport.JobStore jobStore,
            AtomicInteger providerCalls, String... childRequestIds) {
        assertThatThrownBy(submission::run)
                .isInstanceOf(MediaCapabilityNotAdmittedException.class)
                .satisfies(failure -> assertThat(((MediaCapabilityNotAdmittedException) failure).reason())
                        .isEqualTo(MediaCapabilityNotAdmittedException.Reason.NOT_ADMITTED));
        assertThat(jobStore.list("tenant-a", 100)).isEmpty();
        assertThat(providerCalls).hasValue(0);
        for (String childRequestId : childRequestIds) {
            assertThat(jobStore.findByRequest("tenant-a", childRequestId)).isEmpty();
        }
    }

    private static MediaProcessingProvider countProviderCalls(
            MediaProcessingProvider delegate, AtomicInteger calls) {
        return (MediaProcessingProvider) Proxy.newProxyInstance(
                MediaProcessingProvider.class.getClassLoader(), new Class<?>[] {MediaProcessingProvider.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("process") || method.getName().equals("processAttempt")) {
                        calls.incrementAndGet();
                    }
                    try {
                        return method.invoke(delegate, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority) {
        return runtimeWithAuthority(root, new LocalMediaRuntimeSupport.JobStore(),
                providers, authority);
    }

    private static MediaRuntime runtime(
            java.nio.file.Path root, LocalMediaRuntimeSupport.JobStore jobStore,
            List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority) {
        return runtimeWithAuthority(root, jobStore, providers, authority);
    }

    private static MediaRuntime runtimeWithAuthority(
            java.nio.file.Path root, MediaJobStore jobStore,
            List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority) {
        return runtimeWithAuthority(root, jobStore, providers, authority, MediaLifecyclePublisher.disabled());
    }

    private static MediaRuntime runtimeWithAuthority(
            java.nio.file.Path root, MediaJobStore jobStore,
            List<MediaProcessingProvider> providers,
            MediaSourceAuthorizationContracts.Authority authority,
            com.ghatana.media.runtime.MediaLifecycleEventPublisher lifecyclePublisher) {
        return new MediaRuntime(
                new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                        Duration.ofSeconds(10), 8, "", "", false, false, root),
                new LocalMediaRuntimeSupport.FileArtifactStore(root),
                jobStore,
                new LocalMediaRuntimeSupport.StreamStore(),
                null,
                com.ghatana.media.launcher.MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)),
                lifecyclePublisher,
                providers,
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()),
                List.of(), authority, transcriptStore(), MediaSttFixtureQualifications.profileA(), Clock.systemUTC());
    }

    private static MediaJobStore recordingNativeCancellationStore(
            LocalMediaRuntimeSupport.JobStore backingStore,
            List<CapturedNativeCancellationEvent> cancellationEvents) {
        return (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(),
                new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("supportsAtomicCancellationRequestLifecycleIntent")) return true;
                    if (method.getName().equals("updateWithCancellationRequestIntent")) {
                        recordCancellationIntent(
                                cancellationEvents, (MediaLifecycleEventIntent) arguments[2]);
                        return backingStore.update(
                                (ProcessingJob) arguments[0], (ProcessingJob) arguments[1]);
                    }
                    if (method.getName().startsWith("commitFinalOutcome")
                            && arguments.length >= 5 && arguments[4] instanceof MediaLifecycleEvent event) {
                        recordCancellationEvent(cancellationEvents, event.eventType(), event.aggregateId(),
                                event.eventId(), event.causationId(), event.correlationId());
                    }
                    try {
                        return method.invoke(backingStore, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static com.ghatana.media.runtime.MediaLifecycleEventPublisher recordingLifecyclePublisher(
            List<String> eventTypes) {
        return new com.ghatana.media.runtime.MediaLifecycleEventPublisher() {
            @Override public String publisherId() { return "test-direct-lifecycle-recorder"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public void publish(MediaLifecycleEvent event) { eventTypes.add(event.eventType()); }
        };
    }

    private static void recordCancellationIntent(
            List<CapturedNativeCancellationEvent> cancellationEvents, MediaLifecycleEventIntent event) {
        recordCancellationEvent(cancellationEvents, event.eventType(), event.aggregateId(),
                event.eventId(), event.causationId(), event.correlationId());
    }

    private static void recordCancellationEvent(
            List<CapturedNativeCancellationEvent> cancellationEvents, String eventType, String aggregateId,
            String eventId, String causationId, String correlationId) {
        if ("media.job.cancel_requested".equals(eventType) || "media.job.cancelled".equals(eventType)) {
            cancellationEvents.add(new CapturedNativeCancellationEvent(
                    eventType, aggregateId, eventId, causationId, correlationId));
        }
    }

    private record CapturedNativeCancellationEvent(
            String eventType, String aggregateId, String eventId, String causationId, String correlationId) { }

    private static com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore
            transcriptStore() {
        return new com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore() {
            @Override public com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevision
                    append(com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft draft) {
                throw new UnsupportedOperationException("test store does not write transcripts");
            }
            @Override public java.util.List<com.ghatana.media.runtime.MediaTranscriptContracts
                    .TranscriptRevision> revisions(String tenantId, String transcriptId) {
                return java.util.List.of();
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return true; }
            @Override public void close() { }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority allowAllAuthority() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (!authenticated.tenantId().equals(request.tenantId())
                        || !authenticated.principalId().equals(request.principalId())) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                Instant now = Instant.now();
                var evidence = new MediaSourceAuthorizationContracts.Evidence(
                        authorityId(), "decision-" + request.artifactId(),
                        request.tenantId(), request.principalId(), "fixture-owner",
                        request.artifactId(), request.sourceVersion(), request.sourceSha256(),
                        request.operation(), request.purpose(), request.providerId(),
                        request.providerVersion(), request.processingBoundary(),
                        request.processingRegion(), request.providerRetention(),
                        Set.of(request.operation().toLowerCase(java.util.Locale.ROOT)),
                        Set.of(request.processingRegion()), Set.of(request.providerRetention()),
                        "rights-1", "policy-1", "policy-v1",
                        MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                        MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                        "", "fixture-clock", 0, now.minusSeconds(1), now.plusSeconds(300),
                        request.sourceVersionId());
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.ALLOWED, expectedEvidence);
            }
        };
    }

    /** Fixture authority identical to {@link #allowAllAuthority()} except one denied operation. */
    private static MediaSourceAuthorizationContracts.Authority denyOperationAuthority(String operation) {
        var delegate = allowAllAuthority();
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                if (operation.equals(request.operation())) {
                    return new MediaSourceAuthorizationContracts.Decision(
                            MediaSourceAuthorizationContracts.Status.DENIED, null);
                }
                return delegate.resolve(request, authenticated);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return delegate.revalidate(request, expectedEvidence, authenticated);
            }
        };
    }

    private static MediaSourceAuthorizationContracts.Authority denyAuthority() {
        return new MediaSourceAuthorizationContracts.Authority() {
            @Override public String authorityId() { return "fixture-authority"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public MediaSourceAuthorizationContracts.Decision resolve(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
            @Override public MediaSourceAuthorizationContracts.Decision revalidate(
                    MediaSourceAuthorizationContracts.Request request,
                    MediaSourceAuthorizationContracts.Evidence expectedEvidence,
                    MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                return new MediaSourceAuthorizationContracts.Decision(
                        MediaSourceAuthorizationContracts.Status.DENIED, null);
            }
        };
    }

    /**
     * Synthetic admission fixture: submits declared children and reports their immediate
     * snapshots. Successful fusion coverage uses DelegatingMultimodalProvider so parent
     * completion is based on terminal child readback.
     */
    private static MediaProcessingProvider mmProvider(AtomicInteger calls) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-mm"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.MULTIMODAL); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                MediaChildJobDispatcher dispatcher = context.requireChildDispatcher();
                MultimodalOperationSpec spec = MultimodalOperationSpec.from(context.request());
                List<Object> observations = new java.util.ArrayList<>();
                for (var child : spec.children()) {
                    var childRequest = new ProcessingJobRequest(
                            MultimodalOperationSpec.childRequestId(
                                    context.request().requestId(), child.childKey()),
                            context.request().tenantId(), context.request().principalId(),
                            context.request().correlationId() + ":" + child.childKey(), child.artifactId(),
                            child.artifactVersion(), child.jobType(), child.providerHint(),
                            child.parameters(), context.request().governanceContext());
                    var childJob = dispatcher.submitChild(childRequest);
                    observations.add(Map.of(
                            "childJobId", childJob.jobId(),
                            "childJobType", childJob.jobType().name(),
                            "observations", childJob.result()));
                }
                return CompletableFuture.completedFuture(
                        Map.<String, Object>of("observations", observations));
            }
        };
    }

    /** STT test provider returning a governed grounded transcript shape. */
    private static MediaProcessingProvider sttProvider() {
        return sttProvider(Map.of("text", "grounded transcript"));
    }

    /** STT test provider returning the supplied governed result. */
    private static MediaProcessingProvider sttProvider(Map<String, Object> result) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-stt"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
            @Override public java.util.Optional<com.ghatana.media.runtime
                    .MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
                return java.util.Optional.of(new com.ghatana.media.runtime
                        .MediaSpeechToTextAdmission.Profile(
                        "test-stt", "v1", "profile-a", "v1",
                        "sha256:" + "a".repeat(64),
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .ProfileQualification.QUALIFIED,
                        Set.of("en-US"), false,
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .TimingDisposition.SOURCE_CLOCK_BOUND,
                        "fixture-qualification-evidence"));
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(result);
            }
        };
    }

    /** Vision test provider returning the supplied governed result. */
    private static MediaProcessingProvider visionProvider(Map<String, Object> result) {
        return visionProvider(result, new AtomicInteger());
    }

    private static MediaProcessingProvider visionProvider(Map<String, Object> result, AtomicInteger calls) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-vision"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.VISION); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(result);
            }
        };
    }

    /**
     * STT test provider whose attempt stays in flight until cancelled; its cancel is
     * provider-confirmed so the canonical child cancel path is exercised end to end.
     */
    private static MediaProcessingProvider pendingCancellableSttProvider() {
        return pendingSttProvider(
                com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome.CONFIRMED);
    }

    private static MediaProcessingProvider pendingSttProvider(
            com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome cancelOutcome) {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "test-stt-pending"; }
            @Override public String providerVersion() { return "v1"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.SPEECH_TO_TEXT); }
            @Override public java.util.Optional<com.ghatana.media.runtime
                    .MediaSpeechToTextAdmission.Profile> speechToTextProfile() {
                return java.util.Optional.of(new com.ghatana.media.runtime
                        .MediaSpeechToTextAdmission.Profile(
                        "test-stt-pending", "v1", "profile-a", "v1",
                        "sha256:" + "a".repeat(64),
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .ProfileQualification.QUALIFIED,
                        Set.of("en-US"), false,
                        com.ghatana.media.runtime.MediaSpeechToTextAdmission
                                .TimingDisposition.SOURCE_CLOCK_BOUND,
                        "fixture-qualification-evidence"));
            }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 0; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public String processingRegion() { return "local"; }
            @Override public ProviderDataRetention providerDataRetention() { return ProviderDataRetention.NONE; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return new CompletableFuture<>();
            }
            @Override public com.ghatana.media.runtime.MediaRuntimeContracts.CancellationOutcome cancel(
                    String tenantId, String principalId, String correlationId, String jobId) {
                return cancelOutcome;
            }
        };
    }

    private static Map<String, Object> sttParameters() {
        return Map.of(
                "profileId", "profile-a",
                "profileVersion", "v1",
                "profileConfigurationDigest", "sha256:" + "a".repeat(64),
                "languageIntent", Map.of("mode", "EXPLICIT", "languageTag", "en-US"));
    }

    private static MultimodalOperationSpec clockedSpec(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            List<MultimodalOperationSpec.ChildOperationSpec> children) {
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF,
                TARGET_OPERATION_REF,
                1, source.artifactId(), source.version().value(), source.sha256(),
                children,
                new MultimodalOperationSpec.SourceClockBinding(
                        "fixture-clock-evidence", 48_000, 0, "src-clock", 96_000),
                Map.of("purpose", "mm-observe"));
    }

    private static MultimodalOperationSpec spec(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            List<MultimodalOperationSpec.ChildOperationSpec> children) {
        List<MultimodalOperationSpec.ChildOperationSpec> actual = children.isEmpty()
                ? List.of(new MultimodalOperationSpec.ChildOperationSpec("stt",
                        JobType.SPEECH_TO_TEXT, source.artifactId(), source.version().value(),
                        source.sha256(), "", sttParameters()))
                : children;
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                TARGET_CAPABILITY_REF,
                TARGET_OPERATION_REF,
                1, source.artifactId(), source.version().value(), source.sha256(),
                actual, null, Map.of());
    }

    private static ProcessingJobRequest mmRequest(
            com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source,
            MultimodalOperationSpec spec) {
        return new ProcessingJobRequest("req-mm", "tenant-a", "principal-a", "correlation-mm",
                source.artifactId(), source.version().value(), JobType.MULTIMODAL, "",
                Map.of(MultimodalOperationSpec.PARAMETERS_KEY, spec.toParametersValue()),
                governance(), spec.operationRef(), (long) spec.operationVersion());
    }

    private static MediaGovernanceContext governance() {
        return new MediaGovernanceContext(
                "consent-a", "mm-observe",
                com.ghatana.media.runtime.MediaRuntimeContracts.DataClassification.CONFIDENTIAL,
                "us", Set.of("us"), true, "short-lived-media", false, false, "",
                com.ghatana.media.runtime.MediaRuntimeContracts.BiometricSensitivity.NONE,
                com.ghatana.media.runtime.MediaRuntimeContracts.AutomationRisk.ASSISTIVE);
    }

    private static Map<String, Object> sourceClockMetadata() {
        return Map.of("sourceClockId", "fixture-clock",
                "sourceClockMappingEvidenceRef", "fixture-clock-evidence",
                "sourceClockTicksPerSecond", 1,
                "sourceDurationTicks", 1);
    }

    private static ProcessingJob submitAuthenticated(MediaRuntime runtime, ProcessingJobRequest request) {
        return runtime.submit(request, new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                request.tenantId(), request.principalId(), Instant.now()));
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime, String tenantId, String principalId) throws Exception {
        return artifact(runtime, tenantId, principalId, Map.of());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime, String tenantId, String principalId,
            Map<String, Object> metadata) throws Exception {
        byte[] bytes = ("mm-source-" + java.util.UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                tenantId, principalId, "source.wav", "audio/wav", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "CONFIDENTIAL", Duration.ofMinutes(10), metadata), "mm-upload-" + java.util.UUID.randomUUID());
        runtime.appendChunk(tenantId, principalId, upload.uploadId(), 0, bytes);
        return runtime.completeUpload(tenantId, principalId, upload.uploadId());
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact artifact(
            MediaRuntime runtime, String tenantId, String principalId,
            Map<String, Object> metadata, String workspaceId) throws Exception {
        byte[] bytes = ("mm-source-" + java.util.UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var principal = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                tenantId, principalId, Instant.now());
        var upload = runtime.beginUpload(new com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest(
                tenantId, principalId, "source.wav", "audio/wav", bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "CONFIDENTIAL", Duration.ofMinutes(10), metadata), "mm-upload-" + java.util.UUID.randomUUID(),
                principal, "mm-workspace-fixture", workspaceId);
        runtime.appendChunk(tenantId, principalId, upload.uploadId(), 0, bytes);
        return runtime.completeUpload(principal, upload.uploadId());
    }

    private static void assertMultimodalChildWorkspaceRejected(String childWorkspaceId) throws Exception {
        var root = Files.createTempDirectory("media-mm-child-workspace-reject-");
        var backingStore = new LocalMediaRuntimeSupport.JobStore();
        var workspaceStore = workspaceTrackingJobStore(backingStore);
        AtomicInteger providerCalls = new AtomicInteger();
        var runtime = runtimeWithAuthority(root, workspaceStore.store(),
                List.of(countProviderCalls(new com.ghatana.audio.video.multimodal.engine
                        .DelegatingMultimodalProvider(), providerCalls),
                        countProviderCalls(visionProvider(Map.of()), providerCalls)), allowAllAuthority());
        try {
            String workspaceId = "workspace-mm-parent";
            var source = artifact(runtime, "tenant-a", "principal-a", Map.of(), workspaceId);
            var child = childWorkspaceId == null
                    ? artifact(runtime, "tenant-a", "principal-a", Map.of())
                    : artifact(runtime, "tenant-a", "principal-a", Map.of(), childWorkspaceId);
            var spec = spec(source, List.of(new MultimodalOperationSpec.ChildOperationSpec(
                    "vision", JobType.VISION, child.artifactId(), child.version().value(),
                    child.sha256(), "", Map.of())));
            var authenticated = new MediaSourceAuthorizationContracts.AuthenticatedPrincipal(
                    "tenant-a", "principal-a", Instant.now());

            assertMappedMultimodalNotAdmitted(
                    () -> runtime.submit(mmRequest(source, spec), authenticated, workspaceId),
                    backingStore, providerCalls, "req-mm:vision");
            assertThat(workspaceStore.workspaceByJob()).isEmpty();
        } finally {
            runtime.close();
        }
    }

    private record WorkspaceTrackingJobStore(MediaJobStore store, Map<String, String> workspaceByJob) { }

    private static WorkspaceTrackingJobStore workspaceTrackingJobStore(LocalMediaRuntimeSupport.JobStore backing) {
        var workspaces = new java.util.concurrent.ConcurrentHashMap<String, String>();
        MediaJobStore store = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("lifecycleWorkspaceId") && arguments != null
                            && arguments.length == 2) {
                        return java.util.Optional.ofNullable(workspaces.get((String) arguments[1]));
                    }
                    if (method.getName().equals("create") && arguments != null && arguments.length == 6) {
                        ProcessingJob stored = backing.create(
                                (ProcessingJob) arguments[0], (String) arguments[1],
                                (com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot) arguments[2],
                                (com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot) arguments[3],
                                (MediaLifecycleEvent) arguments[4]);
                        String workspaceId = (String) arguments[5];
                        if (workspaceId != null) workspaces.put(stored.jobId(), workspaceId);
                        return stored;
                    }
                    try {
                        return method.invoke(backing, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        return new WorkspaceTrackingJobStore(store, workspaces);
    }

    private static void awaitTerminal(
            LocalMediaRuntimeSupport.JobStore store, String jobId) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            var job = store.find("tenant-a", jobId);
            if (job.isPresent() && Set.of(JobStatus.COMPLETED, JobStatus.FAILED,
                    JobStatus.CANCELLED, JobStatus.OUTCOME_UNKNOWN).contains(job.orElseThrow().status())) {
                return;
            }
            Thread.sleep(25);
        }
    }

    private static com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob awaitJob(
            LocalMediaRuntimeSupport.JobStore store, String requestId) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            var job = store.findByRequest("tenant-a", requestId);
            if (job.isPresent()) return job.orElseThrow();
            Thread.sleep(25);
        }
        throw new AssertionError("durable child job never appeared: " + requestId
                + " jobs=" + store.list("tenant-a", 100));
    }
}
