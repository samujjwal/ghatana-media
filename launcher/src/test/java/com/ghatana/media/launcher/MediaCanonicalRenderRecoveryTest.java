package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddScene;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.AddTrack;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.Edit;
import com.ghatana.media.production.timeline.ProjectTimelineEngine.PutClip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Scene;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackSemanticRole;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RecoveryCursor;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Evidence;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaCanonicalRenderRecoveryTest {
    private static final String TENANT = "tenant-render-recovery";
    private static final String PRINCIPAL = "principal-render-recovery";
    private static final String OPERATION = RenderSubmissionSnapshot.OPERATION_REF;
    private static final String FAKE_RENDERER_VERSION = "ffmpeg version recovery-test-1";

    @TempDir
    Path tempDir;

    @Test
    void preDispatchWorkloadFailureClassifiesOnlyExplicitAuthorityFailures() {
        assertThat(MediaRuntime.canonicalRenderPreDispatchWorkloadFailure(
                new IllegalStateException(new MediaRuntime.WorkloadDelegationUnavailableException())))
                .isEqualTo("WORKLOAD_DELEGATION_UNAVAILABLE_BEFORE_DISPATCH");
        assertThat(MediaRuntime.canonicalRenderPreDispatchWorkloadFailure(
                new MediaRuntime.WorkloadDelegationDeniedException()))
                .isEqualTo("WORKLOAD_DELEGATION_DENIED");
        assertThat(MediaRuntime.canonicalRenderPreDispatchWorkloadFailure(
                new MediaRuntime.WorkloadDelegationConflictException()))
                .isEqualTo("WORKLOAD_DELEGATION_CONFLICT");
        assertThat(MediaRuntime.canonicalRenderPreDispatchWorkloadFailure(
                new IllegalStateException("unknown failure"))).isNull();
    }

    @Test
    void preDispatchRefusalRetainsOnlyBoundedTypedCodes() {
        assertThat(MediaRuntime.canonicalRenderPreDispatchRefusal(new IllegalStateException(
                new MediaDevSpeechRuntime.SpeechRefusedException(422, "COMPOSITE_AUDIO_CLIPS", "private detail"))))
                .isEqualTo("COMPOSITE_AUDIO_CLIPS");
        assertThat(MediaRuntime.canonicalRenderPreDispatchRefusal(
                new MediaDevSpeechRuntime.SpeechRefusedException(422, "untrusted detail", "private detail"))).isNull();
        assertThat(MediaRuntime.canonicalRenderPreDispatchRefusal(new IllegalStateException("unknown"))).isNull();
    }

    @Test
    void startupRecoveryPreservesAcceptedCanonicalRenderWithSnapshotAndNoAttempt() throws Exception {
        try (Scenario scenario = new Scenario(tempDir.resolve("startup"), true)) {
            // This row has a complete immutable submit-render snapshot, a stable request index,
            // and no LOCAL_RENDER attempt. Recovery must leave it eligible for safe replay.
            assertThat(scenario.store.job().status()).isEqualTo(JobStatus.ACCEPTED);
            assertThat(scenario.store.reconcileCalls()).isZero();
            assertThat(scenario.store.attemptStarts()).isZero();
            assertThat(scenario.store.snapshot()).isEqualTo(scenario.snapshot);
        }
    }

    @Test
    void startupClassifiesExpiredUnmarkedRenderBeforeGenericUnknownRecovery() throws Exception {
        try (Scenario scenario = new Scenario(tempDir.resolve("unmarked"), true, true)) {
            assertThat(scenario.store.classificationCalls()).isEqualTo(1);
            assertThat(scenario.store.classificationPriorStatus()).isEqualTo(JobStatus.RUNNING);
            assertThat(scenario.store.reconcileCalls()).isZero();
            assertThat(scenario.store.job().status()).isEqualTo(JobStatus.FAILED);
            assertThat(scenario.store.job().failureCode()).isEqualTo("RENDER_NO_EFFECT_PROVEN");
        }
    }

    @Test
    void startupFallsBackToUnknownWhenStoreCannotProveUnmarkedNoEffect() throws Exception {
        try (Scenario scenario = new Scenario(tempDir.resolve("unmarked-uncertain"), true, true, false)) {
            assertThat(scenario.store.classificationCalls()).isEqualTo(1);
            assertThat(scenario.store.classificationPriorStatus()).isEqualTo(JobStatus.RUNNING);
            assertThat(scenario.store.reconcileCalls()).isEqualTo(1);
            assertThat(scenario.store.job().status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
        }
    }

    @Test
    void terminalReplayUsesAcceptedProviderWhilePendingEffectsRequireCurrentProvider() throws Exception {
        try (Scenario scenario = new Scenario(tempDir.resolve("provider-replay"), false)) {
            for (JobStatus status : List.of(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.CANCELLED)) {
                assertThat(MediaRuntime.renderReplayProviderVersion(status, scenario.snapshot, () -> {
                    throw new AssertionError("receipt-only replay must not inspect the current tool");
                })).isEqualTo(FAKE_RENDERER_VERSION);
            }
            for (JobStatus status : List.of(JobStatus.ACCEPTED, JobStatus.RUNNING, JobStatus.OUTCOME_UNKNOWN)) {
                assertThat(MediaRuntime.renderReplayProviderVersion(status, scenario.snapshot,
                        () -> FAKE_RENDERER_VERSION)).isEqualTo(FAKE_RENDERER_VERSION);
                assertThatThrownBy(() -> MediaRuntime.renderReplayProviderVersion(status, scenario.snapshot,
                        () -> "ffmpeg version replacement"))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("does not match the configured local renderer");
            }
        }
    }

    @Test
    void requiredWorkloadDelegationNeedsVerifiedUserBearerBeforeDurableEffects() throws Exception {
        AtomicInteger delegationCalls = new AtomicInteger();
        MediaJobWorkloadDelegation delegation = new MediaJobWorkloadDelegation(
                new WorkloadDelegationGateway() {
                    @Override public boolean isEnabled() { return true; }
                    @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                        delegationCalls.incrementAndGet();
                        return Optional.empty();
                    }
                    @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                        delegationCalls.incrementAndGet();
                        return Optional.empty();
                    }
                },
                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                    @Override public boolean ready() { return true; }
                    @Override public String currentToken() { return "test-worker-token"; }
                },
                java.time.Clock.systemUTC());

        try (Scenario scenario = new Scenario(
                tempDir.resolve("workload-required"), false, false, true, delegation)) {
            Map<String, Object> result = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, scenario.composite);

            assertThat(result).containsEntry("outcome", "REJECTED")
                    .extracting("error")
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("code", "WORKLOAD_USER_BEARER_REQUIRED");
            assertThat(scenario.store.findByRequestCalls()).isZero();
            assertThat(scenario.store.attemptStarts()).isZero();
            assertThat(delegationCalls).hasValue(0);
        }
    }

    @Test
    void exactReplayRepairsMissingDelegationReferenceBeforeStartingRender() throws Exception {
        AtomicInteger createCalls = new AtomicInteger();
        AtomicInteger resolveCalls = new AtomicInteger();
        String delegationRef = "shared-render-delegation-reference-123456";
        MediaJobWorkloadDelegation delegation = new MediaJobWorkloadDelegation(
                new WorkloadDelegationGateway() {
                    @Override public boolean isEnabled() { return true; }
                    @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                        createCalls.incrementAndGet();
                        assertThat(userBearerToken).isEqualTo("owner-bearer-for-test");
                        assertThat(request.operationRef()).isEqualTo(RenderSubmissionSnapshot.OPERATION_REF);
                        assertThat(request.operationVersion()).isEqualTo(1);
                        assertThat(request.operationScope()).isEqualTo("media.operation.action.submit-render.v1");
                        return Optional.of(new Outcome(Decision.ALLOWED, delegationRef, request.jobId(),
                                request.attempt(), request.operationRef(), request.operationVersion(),
                                request.operationScope(), "membership-revision-1", Instant.now(),
                                request.expiresAt()));
                    }
                    @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                        resolveCalls.incrementAndGet();
                        assertThat(request.operationRef()).isEqualTo(RenderSubmissionSnapshot.OPERATION_REF);
                        assertThat(request.operationScope()).isEqualTo("media.operation.action.submit-render.v1");
                        return Optional.of(new Outcome(Decision.ALLOWED, request.delegationRef(), request.jobId(),
                                request.attempt(), request.operationRef(), request.operationVersion(),
                                request.operationScope(), "membership-revision-1", Instant.now(),
                                Instant.now().plusSeconds(60)));
                    }
                },
                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                    @Override public boolean ready() { return true; }
                    @Override public String currentToken() { return "test-worker-token"; }
                },
                java.time.Clock.systemUTC());

        try (Scenario scenario = new Scenario(
                tempDir.resolve("workload-replay-repair"), false, false, true, delegation)) {
            scenario.store.failNextDelegationPersist();
            String workspaceId = scenario.projects.workspaceId(TENANT, PRINCIPAL);
            Map<String, Object> uncertain = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, scenario.composite,
                    workspaceId, "owner-bearer-for-test");

            assertUnknownSubmitResponse(uncertain, scenario.request, scenario.authenticated);
            assertThat(scenario.store.job().status()).isEqualTo(JobStatus.ACCEPTED);
            assertThat(scenario.store.workloadDelegationRef()).isEmpty();
            assertThat(scenario.store.attemptStarts()).isZero();

            Map<String, Object> replay = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, scenario.composite,
                    workspaceId, "owner-bearer-for-test");

            assertThat(replay).containsEntry("outcome", "REQUEST_ACKNOWLEDGED");
            assertThat(scenario.store.workloadDelegationRef()).contains(delegationRef);
            assertThat(createCalls).hasValue(2);
            assertThat(scenario.store.awaitAttemptStart()).isTrue();
            assertThat(scenario.store.attemptStarts()).isEqualTo(1);
            assertThat(resolveCalls.get()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void pendingLegacySnapshotCannotStartAfterHostRequestsProtectedToolchain() throws Exception {
        try (Scenario scenario = new Scenario(tempDir.resolve("protected-replay"), false)) {
            var config = scenario.composite.config();
            var protectedHost = MediaDevCompositeRenderRuntime.compose(scenario.runtime, scenario.projects,
                    Map.of(
                            MediaDevProjectRenderRuntime.FFMPEG_ENV, config.ffmpeg().toString(),
                            MediaDevProjectRenderRuntime.FFPROBE_ENV, config.ffprobe().toString(),
                            MediaDevCompositeRenderRuntime.TEMP_ROOT_ENV, config.tempRoot().toString(),
                            MediaDevCompositeRenderRuntime.MAX_OUTPUT_ENV, Long.toString(config.maxOutputBytes()),
                            MediaDevCompositeRenderRuntime.PRESET_ENV, config.preset(),
                            MediaDevCompositeRenderRuntime.RECORDER_FFMPEG_PIN_ENV, "a".repeat(64),
                            MediaDevCompositeRenderRuntime.RECORDER_FFPROBE_PIN_ENV, "b".repeat(64)),
                    null, MediaDevRequestLedger.inMemory());

            Map<String, Object> replay = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, protectedHost);
            assertUnknownSubmitResponse(replay, scenario.request, scenario.authenticated);
            assertThat(scenario.store.attemptStarts()).isZero();

            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolve(
                    scenario.request, scenario.authenticated, scenario.projects, Instant.now());
            assertThatThrownBy(() -> protectedHost.measureRecorderToolchain(resolved.rendererRequest()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("protected recorder toolchain evidence unavailable");
        }
    }

    @Test
    void concurrentExactAuthenticatedReplayStartsAtMostOneRenderAttempt() throws Exception {
        try (Scenario scenario = new Scenario(tempDir.resolve("replay"), false)) {
            CountDownLatch allowAttemptStartToReturn = new CountDownLatch(1);
            scenario.store.blockAttemptStart(allowAttemptStartToReturn);

            Map<String, Object> first = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, scenario.composite);
            assertThat(first).containsEntry("outcome", "REQUEST_ACKNOWLEDGED");
            assertThat(scenario.store.awaitAttemptStart()).isTrue();
            assertThat(scenario.runtime.jobByRequestId(scenario.request.requestId(), scenario.authenticated))
                    .hasValueSatisfying(job -> assertThat(job.jobId()).isEqualTo(scenario.store.job().jobId()));

            Map<String, Object> replay = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, scenario.composite);
            assertThat(replay).containsEntry("outcome", "REQUEST_ACKNOWLEDGED");
            assertThat(replay.get("durableAdmissionReceipt")).isEqualTo(first.get("durableAdmissionReceipt"));
            assertThat(scenario.store.attemptStarts()).isEqualTo(1);

            Map<String, Object> ownerUnavailableReplay = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, null, null);
            assertUnknownSubmitResponse(ownerUnavailableReplay, scenario.request, scenario.authenticated);

            allowAttemptStartToReturn.countDown();
            assertThat(scenario.store.awaitAttemptFinish()).isTrue();
            assertThat(scenario.store.attemptStarts()).isEqualTo(1);
        }
    }

    private final class Scenario implements AutoCloseable {
        private final MediaDevProjectTimelineRuntime projects;
        private final AuthenticatedPrincipal authenticated;
        private final MediaCanonicalJobSubmitRequest request;
        private final RenderSubmissionSnapshot snapshot;
        private final FakeRenderJobStore store;
        private final MediaRuntime runtime;
        private final MediaDevCompositeRenderRuntime composite;

        private Scenario(Path root, boolean exposeStartupRecovery) throws Exception {
            this(root, exposeStartupRecovery, false, true);
        }

        private Scenario(Path root, boolean exposeStartupRecovery, boolean expiredUnmarkedAttempt) throws Exception {
            this(root, exposeStartupRecovery, expiredUnmarkedAttempt, true);
        }

        private Scenario(Path root, boolean exposeStartupRecovery, boolean expiredUnmarkedAttempt,
                         boolean classificationProvesNoEffect) throws Exception {
            this(root, exposeStartupRecovery, expiredUnmarkedAttempt, classificationProvesNoEffect, null);
        }

        private Scenario(Path root, boolean exposeStartupRecovery, boolean expiredUnmarkedAttempt,
                         boolean classificationProvesNoEffect,
                         MediaJobWorkloadDelegation workloadDelegation) throws Exception {
            Files.createDirectories(root);
            Path renderWork = Files.createDirectories(root.resolve("render-work"));
            Path fakeFfmpeg = root.resolve("fake-ffmpeg");
            Files.writeString(fakeFfmpeg, "#!/bin/sh\n"
                    + "if [ \"$1\" = \"-version\" ]; then\n"
                    + "  printf '%s\\n' '" + FAKE_RENDERER_VERSION + "'\n"
                    + "  exit 0\n"
                    + "fi\n"
                    + "exit 97\n");
            Files.setPosixFilePermissions(fakeFfmpeg, PosixFilePermissions.fromString("rwx------"));
            projects = new MediaDevProjectTimelineRuntime(
                    new MediaDevProjectRenderHttpTest.InMemoryManagedStore());
            authenticated = new AuthenticatedPrincipal(
                    TENANT, PRINCIPAL, Instant.now(), AssuranceSource.LOCAL_UNVERIFIED);
            var project = projects.createProject(
                    TENANT, PRINCIPAL, projects.workspaceId(TENANT, PRINCIPAL),
                    "Recovery plan", "recovery-project-create");
            var timeline = projects.createTimeline(TENANT, PRINCIPAL, project.project().projectId(),
                    project.initialRevision().revisionId(), "recovery-timeline-create");
            List<Edit> edits = List.of(
                    new AddScene(new Scene("scene-one", 0)),
                    new AddTrack(new Track("video-track", "scene-one", TrackKind.VIDEO, 0)),
                    new AddTrack(new Track("credit-track", "scene-one", TrackKind.OVERLAY, 1,
                            TrackSemanticRole.CREDIT)),
                    new PutClip(clip("video", "video-track", "capture-one", "capture-v1", 0, 150)),
                    new PutClip(clip("credit", "credit-track", "credit-one", "credit-v1", 0, 150)));
            var revision = projects.editTimeline(TENANT, PRINCIPAL, project.project().projectId(),
                    "recovery-timeline-create", timeline.revisionId(), edits);
            var revisionRef = new MediaCanonicalJobSubmitRequest.ProjectRevisionRef(
                    TENANT, revision.projectId(), revision.revisionId());
            var owner = MediaCanonicalRecorderRenderPlanResolver.resolveOwner(
                    revisionRef, authenticated, projects);
            request = validRequest(owner, authenticated, "render-recovery-request");
            var resolved = MediaCanonicalRecorderRenderPlanResolver.resolve(
                    request, authenticated, projects, Instant.now());

            String fingerprint = MediaRuntime.canonicalRenderSubmissionFingerprint(
                    request.canonicalRequest(), request.directRequestFields(), authenticated);
            List<SourceRightsDecisionRef> rights = rightsFor(
                    resolved.sourceSnapshot().artifactVersionRefs(), Instant.now());
            Map<String, Object> purposeAndRights = new LinkedHashMap<>();
            purposeAndRights.put("purpose", request.canonicalRequest().get("purpose"));
            purposeAndRights.put("purposeRef", request.canonicalRequest().get("purposeRef"));
            purposeAndRights.put("renderExecutionBounds", executionBounds());
            purposeAndRights.put("renderProcessingBinding", Map.of(
                    "providerId", MediaDevCompositeRenderRuntime.ENGINE,
                    "providerVersion", FAKE_RENDERER_VERSION,
                    "processingBoundary", "LOCAL",
                    "processingRegion", "local",
                    "providerRetention", "NONE"));
            purposeAndRights.put("sourceRightsDecisionRefs", rights.stream()
                    .map(MediaCanonicalRenderRecoveryTest::rightsValue).toList());
            snapshot = new RenderSubmissionSnapshot(
                    RenderSubmissionSnapshot.VERSION,
                    request.requestId(),
                    fingerprint.substring("sha256:".length()),
                    OPERATION,
                    1,
                    resolved.planVersion(),
                    resolved.sourceSnapshot(),
                    resolved.confirmationReceipt(),
                    resolved.profile().version(),
                    resolved.typedInputs(),
                    List.of(),
                    purposeAndRights,
                    MediaCanonicalRecorderRenderPlanResolver.OUTPUT_SLOT,
                    resolved.requiredCompanionArtifacts());
            ProcessingJob accepted = new ProcessingJob(
                    "render-job-recovery", request.requestId(), TENANT, PRINCIPAL, "",
                    JobType.RENDER, "", JobStatus.ACCEPTED, Instant.now(), null, null,
                    Map.of(), "", 1, "", fingerprint.substring("sha256:".length()), OPERATION, 1L);
            ProcessingJob persisted = accepted;
            ProcessingAttempt staleAttempt = null;
            if (expiredUnmarkedAttempt) {
                Instant startedAt = accepted.createdAt().plusMillis(1);
                persisted = new ProcessingJob(
                        accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(), "",
                        JobType.RENDER, "", JobStatus.RUNNING, accepted.createdAt(), startedAt, null,
                        Map.of(), "", accepted.version() + 1, "", accepted.requestFingerprint(), OPERATION, 1L);
                staleAttempt = new ProcessingAttempt(
                        TENANT, accepted.jobId(), accepted.requestId(), 1, 1,
                        accepted.requestFingerprint(), "", "", "", AttemptFinality.UNKNOWN,
                        "", "", null, AttemptExecutionKind.LOCAL_RENDER, snapshot.outputSlotId());
            }
            store = new FakeRenderJobStore(
                    persisted, snapshot, exposeStartupRecovery, staleAttempt, classificationProvesNoEffect,
                    projects.workspaceId(TENANT, PRINCIPAL));

            MediaRuntimeConfig config = new MediaRuntimeConfig(
                    true, "local", 8_094, 4_096, 1_024, 2_147_483_648L,
                    Duration.ofSeconds(10), 2, "", "", true, false, root,
                    0, 1, 1, false);
            MediaArtifactStore artifacts = mock(MediaArtifactStore.class);
            for (var source : resolved.plan().orderedRoleSources()) {
                var exact = source.sourceVersion();
                String contentType = source.role().trackKind() == TrackKind.VIDEO ? "video/mp4" : "image/png";
                var artifact = new MediaArtifact(TENANT, PRINCIPAL, exact.artifactId(), exact.versionId(),
                        "recovery-source", contentType, 1, "a".repeat(64), "fixture",
                        "PUBLIC", Instant.now(), Instant.now().plusSeconds(3_600), Map.of());
                when(artifacts.artifact(TENANT, new MediaArtifactVersionReference(
                        exact.artifactId(), exact.versionId()))).thenReturn(Optional.of(artifact));
            }
            runtime = new MediaRuntime(
                    config,
                    artifacts,
                    store.proxy(),
                    new LocalMediaRuntimeSupport.StreamStore(),
                    null,
                    MediaSemanticRedactionRuntime.disabled(config.jobTimeout()),
                    MediaLifecyclePublisher.disabled(),
                    List.of(),
                    List.of(),
                    List.of(),
                    sourceAuthority(),
                    null,
                    java.time.Clock.systemUTC(),
                    null,
                    MediaNativeLifecycleFeedService.unavailable(),
                    null,
                    null,
                    workloadDelegation);
            MediaDevProjectRenderRuntime.OutputRegistrar registrar =
                    (context, upload, idempotencyKey, bytes) -> {
                        throw new AssertionError("render output registration must not be reached by this test");
                    };
            MediaDevDubSupport support = new MediaDevDubSupport(runtime, registrar, null);
            MediaDevCompositeRenderRuntime.Config renderConfig = new MediaDevCompositeRenderRuntime.Config(
                    fakeFfmpeg, root.resolve("ffprobe"), renderWork,
                    Duration.ofSeconds(2), 128L << 20, 512L << 20, 2L << 30, 0,
                    64, 120, "veryfast");
            composite = new MediaDevCompositeRenderRuntime(
                    runtime, projects, support, MediaDevRequestLedger.inMemory(), renderConfig, () -> Long.MAX_VALUE);
        }

        private static Map<String, Object> executionBounds() {
            return Map.ofEntries(
                    Map.entry("maximumDurationMs", 120_000L),
                    Map.entry("maximumInputBytes", 268_435_456L),
                    Map.entry("maximumOutputBytes", 2_147_483_648L),
                    Map.entry("maximumAttempts", 1L),
                    Map.entry("maximumCostUnits", 0L),
                    Map.entry("effectiveMaximumInputBytes", 268_435_456L),
                    Map.entry("effectiveMaximumOutputBytes", 2_147_483_648L),
                    Map.entry("effectiveMaximumDurationFrames", 3_600L),
                    Map.entry("effectiveMaximumSourceBytes", 128L << 20),
                    Map.entry("effectiveMaximumClips", 64L));
        }

        @Override
        public void close() {
            store.releaseAttemptStart();
            runtime.close();
            projects.close();
        }
    }

    private static final class FakeRenderJobStore implements InvocationHandler {
        private volatile ProcessingJob job;
        private final RenderSubmissionSnapshot snapshot;
        private final boolean exposeStartupRecovery;
        private final ProcessingAttempt persistedAttempt;
        private final boolean classificationProvesNoEffect;
        private final String workspaceId;
        private final AtomicInteger reconciliations = new AtomicInteger();
        private final AtomicInteger attemptStarts = new AtomicInteger();
        private final AtomicInteger findByRequestCalls = new AtomicInteger();
        private final AtomicInteger noEffectClassifications = new AtomicInteger();
        private volatile String workloadDelegationRef;
        private volatile boolean failNextDelegationPersist;
        private volatile JobStatus classificationPriorStatus;
        private volatile CountDownLatch attemptStartGate = new CountDownLatch(0);
        private final CountDownLatch attemptStarted = new CountDownLatch(1);
        private final CountDownLatch attemptFinished = new CountDownLatch(1);
        private final MediaJobStore proxy = (MediaJobStore) Proxy.newProxyInstance(
                MediaJobStore.class.getClassLoader(), new Class<?>[] {MediaJobStore.class}, this);

        private FakeRenderJobStore(
                ProcessingJob persistedJob,
                RenderSubmissionSnapshot snapshot,
                boolean exposeStartupRecovery,
                ProcessingAttempt persistedAttempt,
                boolean classificationProvesNoEffect,
                String workspaceId) {
            this.job = persistedJob;
            this.snapshot = snapshot;
            this.exposeStartupRecovery = exposeStartupRecovery;
            this.persistedAttempt = persistedAttempt;
            this.classificationProvesNoEffect = classificationProvesNoEffect;
            this.workspaceId = workspaceId;
        }

        MediaJobStore proxy() { return proxy; }
        ProcessingJob job() { return job; }
        RenderSubmissionSnapshot snapshot() { return snapshot; }
        int reconcileCalls() { return reconciliations.get(); }
        int attemptStarts() { return attemptStarts.get(); }
        int findByRequestCalls() { return findByRequestCalls.get(); }
        int classificationCalls() { return noEffectClassifications.get(); }
        JobStatus classificationPriorStatus() { return classificationPriorStatus; }
        boolean awaitAttemptStart() throws InterruptedException {
            return attemptStarted.await(5, TimeUnit.SECONDS);
        }
        boolean awaitAttemptFinish() throws InterruptedException {
            return attemptFinished.await(5, TimeUnit.SECONDS);
        }
        void blockAttemptStart(CountDownLatch gate) { attemptStartGate = gate; }
        void releaseAttemptStart() { attemptStartGate.countDown(); }
        void failNextDelegationPersist() { failNextDelegationPersist = true; }
        Optional<String> workloadDelegationRef() { return Optional.ofNullable(workloadDelegationRef); }

        @Override
        public Object invoke(Object ignoredProxy, java.lang.reflect.Method method, Object[] args) throws Throwable {
            return switch (method.getName()) {
                case "durable" -> true;
                case "supportsWorkloadDelegationReferences" -> true;
                case "ready" -> true;
                case "findByRequest" -> {
                    findByRequestCalls.incrementAndGet();
                    yield Optional.of(job);
                }
                case "findCanonicalRenderByRequest" ->
                        job.tenantId().equals(args[0])
                                && job.principalId().equals(args[1])
                                && job.requestId().equals(args[2])
                                && RenderSubmissionSnapshot.OPERATION_REF.equals(job.canonicalTargetOperationRef())
                                && Long.valueOf(1L).equals(job.canonicalTargetOperationVersion())
                                ? Optional.of(job) : Optional.empty();
                case "find" -> Optional.of(job);
                case "findRenderSubmissionSnapshot" -> Optional.of(snapshot);
                case "findProcessingAttempt" -> Optional.ofNullable(persistedAttempt);
                case "lifecycleWorkspaceId" -> Optional.of(workspaceId);
                case "workloadDelegationReference" -> Optional.ofNullable(workloadDelegationRef);
                case "workloadDelegationBinding" -> job.tenantId().equals(args[0])
                        && job.jobId().equals(args[1]) && Integer.valueOf(1).equals(args[2])
                        && workloadDelegationRef != null && workspaceId != null
                        ? Optional.of(new MediaJobStore.WorkloadDelegationBinding(workloadDelegationRef, workspaceId))
                        : Optional.empty();
                case "persistWorkloadDelegationBinding" -> {
                    if (failNextDelegationPersist) {
                        failNextDelegationPersist = false;
                        throw new IllegalStateException("injected reference persistence interruption");
                    }
                    if (!job.tenantId().equals(args[0]) || !job.jobId().equals(args[1])
                            || !Integer.valueOf(1).equals(args[2]) || workspaceId == null) yield Optional.empty();
                    String requestedRef = (String) args[3];
                    if (workloadDelegationRef != null && !workloadDelegationRef.equals(requestedRef)) {
                        throw new IllegalStateException("delegation reference changed for accepted attempt");
                    }
                    workloadDelegationRef = requestedRef;
                    yield Optional.of(new MediaJobStore.WorkloadDelegationBinding(workloadDelegationRef, workspaceId));
                }
                case "persistWorkloadDelegationReference" -> {
                    if (failNextDelegationPersist) {
                        failNextDelegationPersist = false;
                        throw new IllegalStateException("injected reference persistence interruption");
                    }
                    String requestedRef = (String) args[3];
                    if (workloadDelegationRef != null && !workloadDelegationRef.equals(requestedRef)) {
                        throw new IllegalStateException("delegation reference changed for accepted attempt");
                    }
                    workloadDelegationRef = requestedRef;
                    yield null;
                }
                case "recoverableAfter" -> {
                    RecoveryCursor cursor = (RecoveryCursor) args[1];
                    yield exposeStartupRecovery && cursor == null
                            && (job.status() == JobStatus.ACCEPTED || job.status() == JobStatus.RUNNING)
                            ? List.of(job) : List.of();
                }
                case "classifyExpiredUnmarkedRenderNoEffect" -> {
                    noEffectClassifications.incrementAndGet();
                    classificationPriorStatus = ((ProcessingJob) args[0]).status();
                    if (classificationProvesNoEffect) {
                        job = (ProcessingJob) args[2];
                        yield Optional.of(job);
                    }
                    yield Optional.empty();
                }
                case "reconcileExpired" -> {
                    reconciliations.incrementAndGet();
                    job = (ProcessingJob) args[1];
                    yield job;
                }
                case "claim" -> new JobLease(TENANT, job.jobId(), (String) args[1], 1L,
                        Instant.now().plusSeconds(60));
                case "startRenderAttempt" -> {
                    attemptStarts.incrementAndGet();
                    attemptStarted.countDown();
                    try {
                        attemptStartGate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("test attempt gate interrupted", interrupted);
                    } finally {
                        attemptFinished.countDown();
                    }
                    throw new IllegalStateException("test stops before renderer dispatch");
                }
                case "release", "close" -> null;
                case "toString" -> "FakeRenderJobStore";
                case "hashCode" -> System.identityHashCode(ignoredProxy);
                case "equals" -> ignoredProxy == args[0];
                default -> throw new UnsupportedOperationException(
                        "Unexpected fake render-store call: " + method.getName());
            };
        }
    }

    private static MediaSourceAuthorizationContracts.Authority sourceAuthority() {
        return (MediaSourceAuthorizationContracts.Authority) Proxy.newProxyInstance(
                MediaSourceAuthorizationContracts.Authority.class.getClassLoader(),
                new Class<?>[] {MediaSourceAuthorizationContracts.Authority.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "authorityId" -> "test-source-rights-authority";
                    case "ready" -> true;
                    case "productionEligible" -> false;
                    case "revalidatePersistedDecision" -> {
                        var reference = (SourceRightsDecisionRef) args[0];
                        var source = reference.exactSourceArtifactVersionRef();
                        String digest = "a".repeat(64);
                        var evidence = new Evidence(reference.authorityId(), reference.decisionId(), TENANT, PRINCIPAL,
                                PRINCIPAL, source.artifactId(), new ArtifactVersion("sha256:" + digest), digest,
                                OPERATION, reference.purpose(), MediaDevCompositeRenderRuntime.ENGINE,
                                FAKE_RENDERER_VERSION, ProcessingBoundary.LOCAL, "local", ProviderDataRetention.NONE,
                                Set.of(OPERATION), Set.of("local"), Set.of(ProviderDataRetention.NONE),
                                reference.decisionId(), "test-policy-decision", "test-policy-v1",
                                SourceKind.ORIGINAL_NONHUMAN, HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                                "", "test-source-clock", reference.revocationEpoch(), reference.verifiedAt(),
                                reference.expiresAt(), source.versionId());
                        yield new MediaSourceAuthorizationContracts.Decision(
                                MediaSourceAuthorizationContracts.Status.ALLOWED, evidence);
                    }
                    case "close" -> null;
                    case "toString" -> "TestSourceRightsAuthority";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(
                            "Unexpected source authority call: " + method.getName());
                });
    }

    private static MediaCanonicalJobSubmitRequest validRequest(
            MediaCanonicalRecorderRenderPlanResolver.OwnerResolved owner,
            AuthenticatedPrincipal authenticated,
            String requestId) {
        Map<String, Object> direct = new LinkedHashMap<>();
        direct.put("exactTargetRefs", List.of(owner.expectedExactTargetRef()));
        direct.put("admittedOperationRef", OPERATION);
        direct.put("explicitConfirmation", Map.of(
                "confirmed", true,
                "targetRef", Map.of("objectType", "media.domain.resolved-plan",
                        "identity", owner.expectedExactTargetRef().get("identity")),
                "effectDigest", "sha256:" + "0".repeat(64)));
        direct.put("sourceSnapshot", owner.expectedSourceSnapshotValue());
        direct.put("renderProfileRef", owner.profile().version().profileRef());
        direct.put("destinationOptions", List.of());
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("operationRef", "media.operation.job.submit.v1");
        canonical.put("operationVersion", 1);
        canonical.put("capabilityRef", "media.job.submit");
        canonical.put("targetOperationRef", OPERATION);
        canonical.put("targetOperationVersion", 1);
        canonical.put("directRequestFields", direct);
        canonical.put("parameters", Map.of());
        canonical.put("requestId", requestId);
        canonical.put("typedInputs", List.of());
        canonical.put("profile", owner.expectedProfileValue());
        canonical.put("fallbackPolicy", Map.of("mode", "DENY", "alternatives", List.of()));
        canonical.put("deadline", Map.of("maximumDurationMs", 120_000));
        canonical.put("resourceBudget", Map.of(
                "maximumInputBytes", 268_435_456L,
                "maximumOutputBytes", 2_147_483_648L,
                "maximumAttempts", 1,
                "maximumCostUnits", 0));
        canonical.put("purpose", "media.recording.render");
        canonical.put("purposeRef", "purpose-render");

        List<Map<String, Object>> companionValues = owner.requiredCompanionArtifacts().stream()
                .map(com.ghatana.media.runtime.MediaRuntimeContracts.RequiredCompanionArtifact::toJsonValue)
                .toList();
        String immutableInputFingerprint = MediaRuntime.canonicalRenderImmutableInputFingerprint(
                canonical, direct, authenticated, companionValues);
        String effectDigest = MediaRuntime.canonicalRenderEffectDigest(
                authenticated, requestId, owner.planVersion(), immutableInputFingerprint);
        direct.put("explicitConfirmation", Map.of(
                "confirmed", true,
                "targetRef", Map.of("objectType", "media.domain.resolved-plan",
                        "identity", owner.expectedExactTargetRef().get("identity")),
                "effectDigest", effectDigest));
        return new MediaCanonicalJobSubmitRequest(canonical);
    }

    private static void assertUnknownSubmitResponse(
            Map<String, Object> response,
            MediaCanonicalJobSubmitRequest request,
            AuthenticatedPrincipal authenticated) {
        assertThat(response).containsOnlyKeys("outcome", "operationRef", "operationVersion", "requestId",
                "requestFingerprint", "observedAt", "uncertaintyReason")
                .containsEntry("outcome", "UNKNOWN_OUTCOME")
                .containsEntry("operationRef", "media.operation.job.submit.v1")
                .containsEntry("operationVersion", 1)
                .containsEntry("requestId", request.requestId())
                .containsEntry("requestFingerprint", MediaRuntime.canonicalRenderSubmissionFingerprint(
                        request.canonicalRequest(), request.directRequestFields(), authenticated));
        assertThat(response.get("uncertaintyReason")).isInstanceOf(String.class);
        assertThat((String) response.get("uncertaintyReason")).isNotBlank();
        assertThat(Instant.parse((String) response.get("observedAt"))).isNotNull();
    }

    private static List<SourceRightsDecisionRef> rightsFor(
            List<RenderSourceArtifactVersionRef> sources, Instant now) {
        List<SourceRightsDecisionRef> rights = new ArrayList<>(sources.size());
        for (int index = 0; index < sources.size(); index++) {
            rights.add(new SourceRightsDecisionRef(
                    "test-source-rights-authority",
                    "decision-" + index,
                    sources.get(index),
                    "media.recording.render",
                    now.minusSeconds(1),
                    now.plusSeconds(3_600),
                    0));
        }
        return List.copyOf(rights);
    }

    private static Map<String, Object> rightsValue(SourceRightsDecisionRef reference) {
        return Map.of(
                "authorityId", reference.authorityId(),
                "decisionId", reference.decisionId(),
                "exactSourceArtifactVersionRef", Map.of(
                        "tenantId", reference.exactSourceArtifactVersionRef().tenantId(),
                        "artifactId", reference.exactSourceArtifactVersionRef().artifactId(),
                        "versionId", reference.exactSourceArtifactVersionRef().versionId()),
                "purpose", reference.purpose(),
                "verifiedAt", reference.verifiedAt().toString(),
                "expiresAt", reference.expiresAt().toString(),
                "revocationEpoch", reference.revocationEpoch());
    }

    private static Clip clip(String clipId, String trackId, String artifactId, String versionId,
                             long storyStart, long storyDuration) {
        return new Clip(clipId, "scene-one", trackId, new SourceVersion(artifactId, versionId),
                new RationalTime(0, 30, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(storyDuration, 30, 1, Clock.SOURCE_PRESENTATION),
                new RationalTime(storyStart, 30, 1, Clock.STORY),
                new RationalTime(storyDuration, 30, 1, Clock.STORY));
    }
}
