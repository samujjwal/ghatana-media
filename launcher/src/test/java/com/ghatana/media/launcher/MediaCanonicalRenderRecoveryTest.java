package com.ghatana.media.launcher;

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
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.RecoveryCursor;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSourceArtifactVersionRef;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class MediaCanonicalRenderRecoveryTest {
    private static final String TENANT = "tenant-render-recovery";
    private static final String PRINCIPAL = "principal-render-recovery";
    private static final String OPERATION = RenderSubmissionSnapshot.OPERATION_REF;
    private static final String FAKE_RENDERER_VERSION = "ffmpeg version recovery-test-1";

    @TempDir
    Path tempDir;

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
    void concurrentExactAuthenticatedReplayStartsAtMostOneRenderAttempt() throws Exception {
        try (Scenario scenario = new Scenario(tempDir.resolve("replay"), false)) {
            CountDownLatch allowAttemptStartToReturn = new CountDownLatch(1);
            scenario.store.blockAttemptStart(allowAttemptStartToReturn);

            Map<String, Object> first = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, scenario.composite);
            assertThat(first).containsEntry("outcome", "REQUEST_ACKNOWLEDGED");
            assertThat(scenario.store.awaitAttemptStart()).isTrue();

            Map<String, Object> replay = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, scenario.projects, scenario.composite);
            assertThat(replay).containsEntry("outcome", "REQUEST_ACKNOWLEDGED");
            assertThat(replay.get("durableAdmissionReceipt")).isEqualTo(first.get("durableAdmissionReceipt"));
            assertThat(scenario.store.attemptStarts()).isEqualTo(1);

            Map<String, Object> ownerUnavailableReplay = scenario.runtime.submitCanonicalRenderJob(
                    scenario.request, scenario.authenticated, null, null);
            assertThat(ownerUnavailableReplay.get("durableAdmissionReceipt"))
                    .isEqualTo(first.get("durableAdmissionReceipt"));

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
        private final LocalMediaRuntimeSupport.FileArtifactStore artifacts;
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
                    persisted, snapshot, exposeStartupRecovery, staleAttempt, classificationProvesNoEffect);

            MediaRuntimeConfig config = new MediaRuntimeConfig(
                    true, "local", 8_094, 4_096, 1_024, 2_147_483_648L,
                    Duration.ofSeconds(10), 2, "", "", true, false, root,
                    0, 1, 1, false);
            artifacts = new LocalMediaRuntimeSupport.FileArtifactStore(root.resolve("artifacts"));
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
                    java.time.Clock.systemUTC());
            MediaDevProjectRenderRuntime.OutputRegistrar registrar =
                    (tenant, principal, upload, idempotencyKey, bytes) -> {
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
        private final AtomicInteger reconciliations = new AtomicInteger();
        private final AtomicInteger attemptStarts = new AtomicInteger();
        private final AtomicInteger noEffectClassifications = new AtomicInteger();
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
                boolean classificationProvesNoEffect) {
            this.job = persistedJob;
            this.snapshot = snapshot;
            this.exposeStartupRecovery = exposeStartupRecovery;
            this.persistedAttempt = persistedAttempt;
            this.classificationProvesNoEffect = classificationProvesNoEffect;
        }

        MediaJobStore proxy() { return proxy; }
        ProcessingJob job() { return job; }
        RenderSubmissionSnapshot snapshot() { return snapshot; }
        int reconcileCalls() { return reconciliations.get(); }
        int attemptStarts() { return attemptStarts.get(); }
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

        @Override
        public Object invoke(Object ignoredProxy, java.lang.reflect.Method method, Object[] args) throws Throwable {
            return switch (method.getName()) {
                case "durable" -> true;
                case "ready" -> true;
                case "findByRequest" -> Optional.of(job);
                case "find" -> Optional.of(job);
                case "findRenderSubmissionSnapshot" -> Optional.of(snapshot);
                case "findProcessingAttempt" -> Optional.ofNullable(persistedAttempt);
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
        canonical.put("typedInputs", owner.typedInputs());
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
