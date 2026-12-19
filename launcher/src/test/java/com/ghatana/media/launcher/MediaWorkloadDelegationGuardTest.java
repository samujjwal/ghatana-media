package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptStart;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptQuery;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderSubmission;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadBeginResult;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadSession;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaWorkloadDelegationGuardTest {
    private static final String TENANT = "tenant-workload-guard";
    private static final String PRINCIPAL = "principal-workload-guard";
    private static final String REF = "shared-delegation-reference-guard-123";
    private static final String OPERATION_REF = "media.operation.job.submit.v1";
    private static final String OPERATION_SCOPE = "media.operation-slice.submit-job.v1";

    private static MediaJobStore workloadStore() {
        MediaJobStore store = mock(MediaJobStore.class);
        doCallRealMethod().when(store).workloadDelegationBinding(anyString(), anyString(), anyInt());
        doCallRealMethod().when(store).persistWorkloadDelegationBinding(anyString(), anyString(), anyInt(), anyString());
        doCallRealMethod().when(store).readForFinalization(any());
        return store;
    }

    @Test
    void defaultDelegationBindingRequiresBothExactScopedReads() {
        MediaJobStore store = workloadStore();
        when(store.workloadDelegationReference(TENANT, "job-a", 1)).thenReturn(Optional.of(REF));
        when(store.lifecycleWorkspaceId(TENANT, "job-a")).thenReturn(Optional.of("workspace-a"));
        assertThat(store.workloadDelegationBinding(TENANT, "job-a", 1))
                .contains(new MediaJobStore.WorkloadDelegationBinding(REF, "workspace-a"));
        assertThat(store.workloadDelegationBinding("other-tenant", "job-a", 1)).isEmpty();
        assertThat(store.workloadDelegationBinding(TENANT, "other-job", 1)).isEmpty();
        assertThat(store.workloadDelegationBinding(TENANT, "job-a", 2)).isEmpty();
        assertThatThrownBy(() -> store.workloadDelegationBinding(TENANT, "job-a", 0))
                .isInstanceOf(IllegalArgumentException.class);
        when(store.lifecycleWorkspaceId(TENANT, "job-a")).thenReturn(Optional.of(" "));
        assertThat(store.workloadDelegationBinding(TENANT, "job-a", 1)).isEmpty();
    }

    @Test
    void transcodeDelegationChecksOnePersistedBindingBeforeLiveResolve() throws Exception {
        Instant now = Instant.now();
        ProcessingJob job = new ProcessingJob("job-transcode-binding", "request-transcode-binding",
                TENANT, PRINCIPAL, "source", JobType.TRANSCODE, "ffmpeg", JobStatus.ACCEPTED,
                now, null, null, Map.of(), "", 1, "sha256:" + "a".repeat(64), "b".repeat(64),
                MediaTranscodeSubmissionSnapshot.OPERATION_REF, MediaTranscodeSubmissionSnapshot.OPERATION_VERSION);
        MediaJobStore store = mock(MediaJobStore.class);
        doCallRealMethod().when(store).persistWorkloadDelegationBinding(anyString(), anyString(), anyInt(), anyString());
        when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
        when(store.durable()).thenReturn(true);
        when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
        when(store.lifecycleWorkspaceId(TENANT, job.jobId())).thenReturn(Optional.of("workspace-a"));
        when(store.workloadDelegationBinding(TENANT, job.jobId(), 1)).thenReturn(
                Optional.of(new MediaJobStore.WorkloadDelegationBinding(REF, "workspace-a")));
        AtomicReference<WorkloadDelegationGateway.CreateRequest> create = new AtomicReference<>();
        AtomicReference<WorkloadDelegationGateway.ResolveRequest> resolve = new AtomicReference<>();
        AtomicInteger resolveCalls = new AtomicInteger();
        WorkloadDelegationGateway gateway = new WorkloadDelegationGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public Optional<Outcome> create(CreateRequest request, String bearer) {
                create.set(request);
                assertThat(bearer).isEqualTo("user-token");
                return Optional.of(outcome(Decision.ALLOWED, REF, request));
            }
            @Override public Optional<Outcome> resolve(ResolveRequest request, String bearer) {
                resolve.set(request);
                resolveCalls.incrementAndGet();
                assertThat(bearer).isEqualTo("worker-token");
                return Optional.of(outcome(Decision.ALLOWED, REF, request));
            }
        };
        var delegation = new MediaJobWorkloadDelegation(gateway, new MediaJobWorkloadDelegation.WorkerTokenSource() {
            @Override public boolean ready() { return true; }
            @Override public String currentToken() { return "worker-token"; }
        }, Clock.systemUTC());
        try (MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                "media-transcode-binding-" + System.nanoTime()), store, delegation, localProvider())) {
            runtime.ensureCurrentWorkloadDelegation(job, "workspace-a", "user-token");
            assertThat(create.get().expectedTenantId()).isEqualTo(TENANT);
            assertThat(create.get().expectedPrincipalId()).isEqualTo(PRINCIPAL);
            assertThat(create.get().workspaceId()).isEqualTo("workspace-a");
            assertThat(create.get().operationRef()).isEqualTo(MediaTranscodeSubmissionSnapshot.OPERATION_REF);
            assertThat(create.get().operationScope()).isEqualTo(MediaSharedWorkspaceMembership.CANONICAL_JOB_SUBMIT_SCOPE);
            assertThat(resolve.get().expectedTenantId()).isEqualTo(TENANT);
            assertThat(resolve.get().expectedPrincipalId()).isEqualTo(PRINCIPAL);
            assertThat(resolve.get().expectedWorkspaceId()).isEqualTo("workspace-a");
            assertThat(resolve.get().delegationRef()).isEqualTo(REF);
            assertThat(resolve.get().operationRef()).isEqualTo(create.get().operationRef());
            assertThat(resolve.get().operationScope()).isEqualTo(create.get().operationScope());
            verify(store).persistWorkloadDelegationReference(TENANT, job.jobId(), 1, REF);
            verify(store).workloadDelegationBinding(TENANT, job.jobId(), 1);
            verify(store, never()).workloadDelegationReference(anyString(), anyString(), anyInt());

            for (var badBinding : List.of(
                    new MediaJobStore.WorkloadDelegationBinding("different-delegation-reference", "workspace-a"),
                    new MediaJobStore.WorkloadDelegationBinding(REF, "other-workspace"))) {
                when(store.workloadDelegationBinding(TENANT, job.jobId(), 1)).thenReturn(Optional.of(badBinding));
                assertThatThrownBy(() -> runtime.ensureCurrentWorkloadDelegation(job, "workspace-a", "user-token"))
                        .isInstanceOf(MediaRuntime.WorkloadDelegationUnavailableException.class);
            }
            when(store.workloadDelegationBinding(TENANT, job.jobId(), 1)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> runtime.ensureCurrentWorkloadDelegation(job, "workspace-a", "user-token"))
                    .isInstanceOf(MediaRuntime.WorkloadDelegationUnavailableException.class);
            assertThat(resolveCalls).hasValue(1);

            // A store can return the binding verified by its committing transaction.
            // It still must match the requested workspace and reach the live resolver.
            doReturn(Optional.of(new MediaJobStore.WorkloadDelegationBinding(REF, "workspace-a")))
                    .when(store).persistWorkloadDelegationBinding(TENANT, job.jobId(), 1, REF);
            clearInvocations(store);
            runtime.ensureCurrentWorkloadDelegation(job, "workspace-a", "user-token");
            verify(store, never()).workloadDelegationBinding(TENANT, job.jobId(), 1);
            assertThat(resolveCalls).hasValue(2);
            doReturn(Optional.of(new MediaJobStore.WorkloadDelegationBinding(REF, "other-workspace")))
                    .when(store).persistWorkloadDelegationBinding(TENANT, job.jobId(), 1, REF);
            assertThatThrownBy(() -> runtime.ensureCurrentWorkloadDelegation(job, "workspace-a", "user-token"))
                    .isInstanceOf(MediaRuntime.WorkloadDelegationUnavailableException.class);
            assertThat(resolveCalls).hasValue(2);
        }
    }

    @Test
    void missingUserBearerOrWorkspaceRefusesBeforePersistingAJob() throws Exception {
        MediaJobStore store = workloadStore();
        when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
        MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                "media-workload-missing-context-" + System.nanoTime()), store,
                delegation(new AtomicInteger(), ignored -> WorkloadDelegationGateway.Outcome.denied(
                        WorkloadDelegationGateway.Decision.DENIED)), localProvider());
        ProcessingJobRequest request = new ProcessingJobRequest("request-no-workload-context", TENANT, PRINCIPAL,
                "correlation-no-workload-context", "artifact-no-workload-context", "sha256:" + "a".repeat(64),
                JobType.TEXT_TO_SPEECH, "", Map.of());
        try (runtime) {
            assertThatThrownBy(() -> runtime.submit(request,
                    new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()), null, null))
                    .isInstanceOf(MediaRuntime.WorkloadDelegationUnavailableException.class);
            verify(store, never()).create(any(), any(), any(), any(), any(), any());
        }
    }

    @Test
    void revocationDuringSynthesizedOutputUploadLeavesSuccessReceiptUnknownAndUnpublished() throws Exception {
        Path root = Path.of(System.getProperty("java.io.tmpdir"),
                "media-workload-output-revocation-" + System.nanoTime());
        LocalMediaRuntimeSupport.FileArtifactStore localArtifacts =
                new LocalMediaRuntimeSupport.FileArtifactStore(root);
        byte[] sourceBytes = "delegated source bytes".getBytes(StandardCharsets.UTF_8);
        UploadSession sourceUpload = localArtifacts.beginWithDisposition(new UploadRequest(
                TENANT, PRINCIPAL, "source.txt", "text/plain", sourceBytes.length, sha256(sourceBytes),
                "INTERNAL", Duration.ofMinutes(30), Map.of()), "source-upload").session();
        localArtifacts.append(TENANT, PRINCIPAL, sourceUpload.uploadId(), 0, sourceBytes);
        MediaArtifact source = localArtifacts.completeWithDisposition(
                TENANT, PRINCIPAL, sourceUpload.uploadId()).artifact();

        AtomicBoolean revoked = new AtomicBoolean();
        AtomicReference<String> outputUploadId = new AtomicReference<>();
        AtomicInteger outputCompletions = new AtomicInteger();
        MediaArtifactStore observedArtifacts = revokeAfterOutputChunk(
                localArtifacts, revoked, outputUploadId, outputCompletions);

        MediaJobStore store = workloadStore();
        AtomicReference<ProcessingJob> currentJob = new AtomicReference<>();
        AtomicReference<ProcessingAttempt> currentAttempt = new AtomicReference<>();
        AtomicReference<ProviderAttemptObservation> successfulObservation = new AtomicReference<>();
        AtomicReference<String> delegationRef = new AtomicReference<>();
        when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
        when(store.durable()).thenReturn(true);
        when(store.productionEligible()).thenReturn(false);
        when(store.ready()).thenReturn(true);
        when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
        when(store.create(any(ProcessingJob.class), anyString(), any(), any(), isNull(), anyString()))
                .thenAnswer(invocation -> {
                    ProcessingJob accepted = invocation.getArgument(0);
                    currentJob.set(accepted);
                    return accepted;
                });
        when(store.find(eq(TENANT), anyString())).thenAnswer(invocation -> {
            ProcessingJob job = currentJob.get();
            return job != null && job.jobId().equals(invocation.getArgument(1))
                    ? Optional.of(job) : Optional.empty();
        });
        when(store.lifecycleWorkspaceId(eq(TENANT), anyString())).thenReturn(Optional.of("workspace-workload-guard"));
        doAnswer(invocation -> {
            delegationRef.set(invocation.getArgument(3));
            return null;
        }).when(store).persistWorkloadDelegationReference(anyString(), anyString(), anyInt(), anyString());
        when(store.workloadDelegationReference(anyString(), anyString(), anyInt()))
                .thenAnswer(ignored -> Optional.ofNullable(delegationRef.get()));
        when(store.claim(any(), anyString(), any())).thenAnswer(invocation -> {
            ProcessingJob job = invocation.getArgument(0);
            return new JobLease(job.tenantId(), job.jobId(), invocation.getArgument(1), 1,
                    Instant.now().plusSeconds(60));
        });
        when(store.startAttempt(any(), any(), any(), anyInt(), anyString())).thenAnswer(invocation -> {
            ProcessingJob running = invocation.getArgument(1);
            ProcessingAttempt attempt = new ProcessingAttempt(running.tenantId(), running.jobId(),
                    running.requestId(), invocation.getArgument(3), 1, invocation.getArgument(4),
                    running.providerId(), "", "", AttemptFinality.UNKNOWN, "", "", null);
            currentJob.set(running);
            currentAttempt.set(attempt);
            return new AttemptStart(running, attempt);
        });
        when(store.recordProviderReceipt(any(), any(), anyString(), anyString())).thenAnswer(invocation -> {
            ProcessingAttempt prior = invocation.getArgument(0);
            ProcessingAttempt recorded = new ProcessingAttempt(prior.tenantId(), prior.jobId(), prior.requestId(),
                    prior.attemptNumber(), prior.fencingToken(), prior.requestFingerprint(), prior.providerId(),
                    invocation.getArgument(2), invocation.getArgument(3), prior.finality(), prior.resultDigest(),
                    prior.provenanceDigest(), prior.observedAt());
            currentAttempt.set(recorded);
            return recorded;
        });
        when(store.findProcessingAttempt(eq(TENANT), anyString(), anyInt()))
                .thenAnswer(ignored -> Optional.ofNullable(currentAttempt.get()));
        when(store.leaseValid(any())).thenReturn(true);
        when(store.recordProviderSuccessWithUnknownJob(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    ProcessingJob unknown = invocation.getArgument(2);
                    successfulObservation.set(invocation.getArgument(3));
                    currentJob.set(unknown);
                    return unknown;
                });

        WorkloadDelegationGateway gateway = new WorkloadDelegationGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                return Optional.of(outcome(Decision.ALLOWED, REF, request));
            }
            @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                return Optional.of(revoked.get()
                        ? outcome(Decision.DENIED, request.delegationRef(), request)
                        : outcome(Decision.ALLOWED, request.delegationRef(), request));
            }
        };
        MediaJobWorkloadDelegation workloadDelegation = new MediaJobWorkloadDelegation(gateway,
                new MediaJobWorkloadDelegation.WorkerTokenSource() {
                    @Override public boolean ready() { return true; }
                    @Override public String currentToken() { return "worker-token"; }
                }, Clock.systemUTC());
        MediaProcessingProvider provider = new MediaProcessingProvider() {
            @Override public String providerId() { return "local-tts"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.TEXT_TO_SPEECH); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.failedFuture(new AssertionError("typed attempt path is required"));
            }
            @Override public CompletableFuture<ProviderSubmission> processAttempt(
                    ProcessingContext context, ProviderAttemptContext attempt) {
                return CompletableFuture.completedFuture(new ProviderSubmission(AttemptFinality.SUCCEEDED,
                        "tts-operation", "tts-receipt", Map.of(
                                "audioBytes", "fixture-only synthesized bytes".getBytes(StandardCharsets.UTF_8),
                                "audioContentType", "audio/mpeg",
                                "audioSha256", sha256("fixture-only synthesized bytes".getBytes(StandardCharsets.UTF_8))),
                        "d".repeat(64), Instant.now()));
            }
        };
        MediaRuntimeConfig config = new MediaRuntimeConfig(true, "dev", 8_093, 1_048_576, 262_144,
                1_048_576, Duration.ofMinutes(5), 8, "", "", false, false, root);
        MediaRuntime runtime = new MediaRuntime(config, observedArtifacts, store,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)), MediaLifecyclePublisher.disabled(),
                List.of(provider), List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                null, null, workloadDelegation);
        try (runtime) {
            ProcessingJob accepted = runtime.submit(new ProcessingJobRequest("request-output-revocation", TENANT,
                    PRINCIPAL, "correlation-output-revocation", source.artifactId(), source.version().value(),
                    JobType.TEXT_TO_SPEECH, "local-tts",
                    Map.of("text", "hello", "voice", "af_heart", "audioEncoding", "MP3")),
                    new AuthenticatedPrincipal(TENANT, PRINCIPAL, Instant.now()),
                    "workspace-workload-guard", "owner-token");

            ProcessingJob terminal = null;
            for (int poll = 0; poll < 200; poll++) {
                ProcessingJob observed = currentJob.get();
                if (observed != null && observed.status() == JobStatus.OUTCOME_UNKNOWN) {
                    terminal = observed;
                    break;
                }
                Thread.sleep(10);
            }
            assertThat(terminal).as("final job state: %s, failure: %s",
                    currentJob.get() == null ? null : currentJob.get().status(),
                    currentJob.get() == null ? null : currentJob.get().failureCode()).isNotNull();
            assertThat(terminal.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(terminal.failureCode()).isEqualTo("WORKLOAD_DELEGATION_NO_LONGER_CURRENT");
            assertThat(terminal.result()).isEmpty();
            assertThat(outputUploadId.get()).isNotBlank();
            assertThat(revoked).isTrue();
            assertThat(outputCompletions).hasValue(0);
            assertThat(successfulObservation.get()).isNotNull();
            assertThat(successfulObservation.get().finality()).isEqualTo(AttemptFinality.SUCCEEDED);
            assertThat(successfulObservation.get().query().providerOperationId()).isEqualTo("tts-operation");
            assertThat(successfulObservation.get().query().providerReceiptId()).isEqualTo("tts-receipt");
            assertThat(successfulObservation.get().result()).doesNotContainKey("audioBytes");
            assertThat(accepted.jobId()).isEqualTo(terminal.jobId());
            verify(store).recordProviderSuccessWithUnknownJob(any(), any(), any(), any(), any());
        }
    }

    private static MediaArtifactStore revokeAfterOutputChunk(
            LocalMediaRuntimeSupport.FileArtifactStore delegate,
            AtomicBoolean revoked,
            AtomicReference<String> outputUploadId,
            AtomicInteger outputCompletions) {
        return (MediaArtifactStore) Proxy.newProxyInstance(
                MediaArtifactStore.class.getClassLoader(), new Class<?>[] {MediaArtifactStore.class},
                (proxy, method, arguments) -> {
                    try {
                        Object result = method.invoke(delegate, arguments);
                        if ("beginWithDisposition".equals(method.getName())
                                && arguments != null && arguments.length > 0
                                && arguments[0] instanceof UploadRequest request
                                && request.fileName().startsWith("tts-")) {
                            outputUploadId.set(((UploadBeginResult) result).session().uploadId());
                        } else if ("append".equals(method.getName())
                                && arguments != null && arguments.length > 2
                                && Objects.equals(outputUploadId.get(), arguments[2])) {
                            revoked.set(true);
                        } else if ("completeWithDisposition".equals(method.getName())
                                && arguments != null && arguments.length > 2
                                && Objects.equals(outputUploadId.get(), arguments[2])) {
                            outputCompletions.incrementAndGet();
                        }
                        return result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static WorkloadDelegationGateway.Outcome outcome(
            WorkloadDelegationGateway.Decision decision, String delegationRef,
            WorkloadDelegationGateway.CreateRequest request) {
        if (decision != WorkloadDelegationGateway.Decision.ALLOWED) {
            return WorkloadDelegationGateway.Outcome.denied(decision);
        }
        Instant checkedAt = Instant.now();
        return new WorkloadDelegationGateway.Outcome(decision, delegationRef, request.jobId(), request.attempt(),
                request.operationRef(), request.operationVersion(), request.operationScope(), "revision-1",
                checkedAt, checkedAt.plusSeconds(60));
    }

    private static WorkloadDelegationGateway.Outcome outcome(
            WorkloadDelegationGateway.Decision decision, String delegationRef,
            WorkloadDelegationGateway.ResolveRequest request) {
        if (decision != WorkloadDelegationGateway.Decision.ALLOWED) {
            return WorkloadDelegationGateway.Outcome.denied(decision);
        }
        Instant checkedAt = Instant.now();
        return new WorkloadDelegationGateway.Outcome(decision, delegationRef, request.jobId(), request.attempt(),
                request.operationRef(), request.operationVersion(), request.operationScope(), "revision-1",
                checkedAt, checkedAt.plusSeconds(60));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    @Test
    void disclosureRechecksCurrentAuthorityAndBulkViewsWithholdJobResults() throws Exception {
        Instant now = Instant.now();
        ProcessingJob completed = new ProcessingJob("job-workload-disclosure", "request-workload-disclosure",
                TENANT, PRINCIPAL, "artifact-workload-disclosure", JobType.TEXT_TO_SPEECH,
                "local-tts", JobStatus.COMPLETED, now.minusSeconds(20), now.minusSeconds(19), now,
                Map.of("providerOutput", "private-result"), "", 3, "", "a".repeat(64));
        MediaJobStore store = workloadStore();
        when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
        when(store.find(TENANT, completed.jobId())).thenReturn(Optional.of(completed));
        when(store.list(TENANT, 20)).thenReturn(List.of(completed));
        when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
        when(store.workloadDelegationReference(TENANT, completed.jobId(), 1)).thenReturn(Optional.of(REF));
        when(store.lifecycleWorkspaceId(TENANT, completed.jobId())).thenReturn(Optional.of("workspace-workload-guard"));

        AtomicInteger resolveCalls = new AtomicInteger();
        MediaJobWorkloadDelegation delegation = delegation(resolveCalls, ignored ->
                WorkloadDelegationGateway.Outcome.denied(WorkloadDelegationGateway.Decision.DENIED));
        try (MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                "media-workload-disclosure-" + System.nanoTime()), store, delegation, localProvider())) {
            assertThat(runtime.jobs(TENANT, PRINCIPAL, 20)).singleElement()
                    .satisfies(job -> assertThat(job.result()).isEmpty());
            assertThat(runtime.projectJobListView(completed).result()).isEmpty();
            assertThat(resolveCalls).hasValue(0);

            assertThatThrownBy(() -> runtime.job(TENANT, PRINCIPAL, completed.jobId()))
                    .isInstanceOf(MediaRuntime.WorkloadDelegationDeniedException.class);
            assertThat(resolveCalls).hasValue(1);
        }
    }

    @Test
    void successfulProviderRecoveryDeniedAfterProviderSuccessPersistsOnlyUnknown() throws Exception {
        Instant now = Instant.now();
        ProcessingJob running = new ProcessingJob("job-workload-recovery", "request-workload-recovery",
                TENANT, PRINCIPAL, "artifact-workload-recovery", JobType.TEXT_TO_SPEECH,
                "local-tts", JobStatus.RUNNING, now.minusSeconds(30), now.minusSeconds(29), null,
                Map.of(), "", 2, "", "b".repeat(64));
        ProcessingAttempt attempt = new ProcessingAttempt(TENANT, running.jobId(), running.requestId(),
                1, 1, running.requestFingerprint(), "local-tts", "provider-operation", "provider-receipt",
                AttemptFinality.UNKNOWN, "", "", null);
        MediaJobStore store = workloadStore();
        AtomicInteger recoveryPasses = new AtomicInteger();
        when(store.recoverableAfter(anyInt(), any())).thenAnswer(ignored ->
                recoveryPasses.getAndIncrement() == 0 ? List.of(running) : List.of());
        when(store.findProcessingAttempt(TENANT, running.jobId(), 1)).thenReturn(Optional.of(attempt));
        when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
        when(store.workloadDelegationReference(TENANT, running.jobId(), 1)).thenReturn(Optional.of(REF));
        when(store.lifecycleWorkspaceId(TENANT, running.jobId())).thenReturn(Optional.of("workspace-workload-guard"));
        AtomicReference<ProcessingJob> current = new AtomicReference<>(running);
        when(store.find(TENANT, running.jobId())).thenAnswer(ignored -> Optional.of(current.get()));
        when(store.list(TENANT, 20)).thenAnswer(ignored -> List.of(current.get()));
        when(store.reconcileExpired(eq(running), any(), any())).thenAnswer(invocation -> {
            ProcessingJob reconciled = invocation.getArgument(1);
            current.set(reconciled);
            return reconciled;
        });

        AtomicInteger resolveCalls = new AtomicInteger();
        MediaJobWorkloadDelegation delegation = delegation(resolveCalls, call ->
                call == 1 ? allowed(running.jobId())
                        : WorkloadDelegationGateway.Outcome.denied(WorkloadDelegationGateway.Decision.DENIED));
        AtomicInteger providerQueries = new AtomicInteger();
        MediaProcessingProvider provider = localProvider();
        MediaProcessingProvider reconcilingProvider = new MediaProcessingProvider() {
            @Override public String providerId() { return provider.providerId(); }
            @Override public Set<JobType> capabilities() { return provider.capabilities(); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.failedFuture(new AssertionError("recovery must not redispatch"));
            }
            @Override public boolean reconcilesExpiredAttempts() { return true; }
            @Override public CompletableFuture<ProviderAttemptObservation> reconcileAttempt(
                    ProviderAttemptQuery query) {
                providerQueries.incrementAndGet();
                return CompletableFuture.completedFuture(new ProviderAttemptObservation(
                        query, AttemptFinality.SUCCEEDED, query.providerReceiptId(),
                        Map.of("providerOutput", "private-result"), "c".repeat(64), Instant.now()));
            }
        };

        try (MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                "media-workload-recovery-" + System.nanoTime()), store, delegation, reconcilingProvider)) {
            ProcessingJob reconciled = current.get();
            assertThat(reconciled.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
            assertThat(reconciled.failureCode()).isEqualTo("PROCESSING_OUTCOME_UNKNOWN");
            assertThat(reconciled.result()).containsEntry("providerOutcome", "UNKNOWN")
                    .doesNotContainKey("providerOutput");

            assertThat(runtime.jobs(TENANT, PRINCIPAL, 20)).singleElement().satisfies(job -> {
                assertThat(job.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
                assertThat(job.result()).doesNotContainKey("providerOutput");
            });
            assertThat(runtime.job(TENANT, PRINCIPAL, running.jobId())).hasValueSatisfying(job -> {
                assertThat(job.status()).isEqualTo(JobStatus.OUTCOME_UNKNOWN);
                assertThat(job.result()).doesNotContainKey("providerOutput");
            });
            assertThat(resolveCalls).hasValue(2);
            assertThat(providerQueries).hasValue(1);
            verify(store).reconcileExpired(eq(running), any(), any());
            verify(store, never()).resolveExpiredAttempt(any(), any(), any(), any(), any());
        }
    }

    @Test
    void canonicalRenderAndTranscodeDisclosureUseTheirRegisteredSharedOperationBindings() throws Exception {
        Instant now = Instant.now();
        List<ProcessingJob> jobs = List.of(
                new ProcessingJob("job-workload-render-binding", "request-workload-render-binding",
                        TENANT, PRINCIPAL, "", JobType.RENDER, "", JobStatus.COMPLETED,
                        now.minusSeconds(20), now.minusSeconds(19), now, Map.of(), "", 3, "",
                        "d".repeat(64), RenderSubmissionSnapshot.OPERATION_REF, 1L),
                new ProcessingJob("job-workload-transcode-binding", "request-workload-transcode-binding",
                        TENANT, PRINCIPAL, "source-workload-transcode", JobType.TRANSCODE, "ffmpeg-local",
                        JobStatus.COMPLETED, now.minusSeconds(20), now.minusSeconds(19), now,
                        Map.of(), "", 3, "", "e".repeat(64),
                        MediaTranscodeSubmissionSnapshot.OPERATION_REF,
                        MediaTranscodeSubmissionSnapshot.OPERATION_VERSION),
                new ProcessingJob("job-workload-vision-binding", "request-workload-vision-binding",
                        TENANT, PRINCIPAL, "source-workload-vision", JobType.VISION, "vision-local",
                        JobStatus.COMPLETED, now.minusSeconds(20), now.minusSeconds(19), now,
                        Map.of(), "", 3, "", "f".repeat(64),
                        "media.operation.capability.media-vision-detect", 1L),
                new ProcessingJob("job-workload-multimodal-binding", "request-workload-multimodal-binding",
                        TENANT, PRINCIPAL, "source-workload-multimodal", JobType.MULTIMODAL, "multimodal-local",
                        JobStatus.COMPLETED, now.minusSeconds(20), now.minusSeconds(19), now,
                        Map.of(), "", 3, "", "a".repeat(64),
                        "media.operation.capability.media-multimodal-observe-source-grounded", 1L));

        for (ProcessingJob job : jobs) {
            MediaJobStore store = workloadStore();
            when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
            when(store.find(TENANT, job.jobId())).thenReturn(Optional.of(job));
            when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
            when(store.workloadDelegationReference(TENANT, job.jobId(), 1)).thenReturn(Optional.of(REF));
            when(store.lifecycleWorkspaceId(TENANT, job.jobId())).thenReturn(Optional.of("workspace-workload-guard"));
            AtomicReference<WorkloadDelegationGateway.ResolveRequest> resolved = new AtomicReference<>();
            WorkloadDelegationGateway gateway = new WorkloadDelegationGateway() {
                @Override public boolean isEnabled() { return true; }
                @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                    return Optional.empty();
                }
                @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                    resolved.set(request);
                    Instant checkedAt = Instant.now();
                    return Optional.of(new Outcome(Decision.ALLOWED, request.delegationRef(), request.jobId(),
                            request.attempt(), request.operationRef(), request.operationVersion(),
                            request.operationScope(), "revision-1", checkedAt, checkedAt.plusSeconds(60)));
                }
            };
            MediaJobWorkloadDelegation delegation = new MediaJobWorkloadDelegation(gateway,
                    new MediaJobWorkloadDelegation.WorkerTokenSource() {
                        @Override public boolean ready() { return true; }
                        @Override public String currentToken() { return "worker-token"; }
                    }, Clock.systemUTC());

            try (MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                    "media-workload-operation-binding-" + job.jobId()), store, delegation, localProvider())) {
                assertThat(runtime.job(TENANT, PRINCIPAL, job.jobId())).contains(job);
            }

            WorkloadDelegationGateway.ResolveRequest actual = resolved.get();
            assertThat(actual).isNotNull();
            if (job.jobType() == JobType.RENDER) {
                assertThat(actual.operationRef()).isEqualTo(RenderSubmissionSnapshot.OPERATION_REF);
                assertThat(actual.operationScope()).isEqualTo("media.operation.action.submit-render.v1");
            } else if (job.jobType() == JobType.TRANSCODE) {
                assertThat(job.canonicalTargetOperationRef())
                        .isEqualTo(MediaTranscodeSubmissionSnapshot.OPERATION_REF);
                assertThat(actual.operationRef()).isEqualTo(job.canonicalTargetOperationRef());
                assertThat(actual.operationVersion()).isEqualTo(1);
                assertThat(actual.operationScope())
                        .isEqualTo(MediaSharedWorkspaceMembership.CANONICAL_JOB_SUBMIT_SCOPE);
            } else if (job.jobType() == JobType.VISION) {
                assertThat(actual.operationRef()).isEqualTo(job.canonicalTargetOperationRef());
                assertThat(actual.operationVersion()).isEqualTo(1);
                assertThat(actual.operationScope()).isEqualTo(MediaSharedWorkspaceMembership.VISION_ANALYSIS_SCOPE);
            } else {
                assertThat(actual.operationRef()).isEqualTo(job.canonicalTargetOperationRef());
                assertThat(actual.operationVersion()).isEqualTo(1);
                assertThat(actual.operationScope())
                        .isEqualTo(MediaSharedWorkspaceMembership.MULTIMODAL_ANALYSIS_SCOPE);
            }
            assertThat(actual.jobId()).isEqualTo(job.jobId());
            assertThat(actual.attempt()).isEqualTo(1);
        }
    }

    @Test
    void unsupportedCanonicalAnalysisTargetNeverReachesSharedDelegation() throws Exception {
        for (JobType jobType : List.of(JobType.VISION, JobType.MULTIMODAL)) {
            Instant now = Instant.now();
            String suffix = jobType == JobType.VISION ? "vision" : "multimodal";
            String jobId = "job-workload-unknown-target-" + suffix;
            String operationName = jobType == JobType.VISION ? "media-vision-future" : "media-multimodal-future";
            ProcessingJob job = new ProcessingJob(jobId, "request-workload-unknown-target-" + suffix,
                    TENANT, PRINCIPAL, "source-workload-unknown-target-" + suffix, jobType,
                    jobType == JobType.VISION ? "vision-local" : "multimodal-local",
                    JobStatus.COMPLETED, now.minusSeconds(20), now.minusSeconds(19), now,
                    Map.of(), "", 3, "", "b".repeat(64),
                    "media.operation.capability." + operationName, 1L);
            MediaJobStore store = workloadStore();
            when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
            when(store.find(TENANT, job.jobId())).thenReturn(Optional.of(job));
            when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
            when(store.workloadDelegationReference(TENANT, job.jobId(), 1)).thenReturn(Optional.of(REF));
            when(store.lifecycleWorkspaceId(TENANT, job.jobId())).thenReturn(Optional.of("workspace-workload-guard"));
            AtomicInteger resolveCalls = new AtomicInteger();
            MediaJobWorkloadDelegation delegation = delegation(resolveCalls, ignored -> allowed(job.jobId()));

            try (MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                    "media-workload-unknown-target-" + suffix + "-" + System.nanoTime()),
                    store, delegation, localProvider())) {
                assertThatThrownBy(() -> runtime.job(TENANT, PRINCIPAL, job.jobId()))
                        .isInstanceOf(MediaRuntime.WorkloadDelegationUnavailableException.class);
            }
            assertThat(resolveCalls).hasValue(0);
        }
    }

    @Test
    void unsupportedCanonicalAnalysisVersionNeverReachesSharedDelegation() throws Exception {
        for (JobType jobType : List.of(JobType.VISION, JobType.MULTIMODAL)) {
            Instant now = Instant.now();
            String suffix = jobType == JobType.VISION ? "vision" : "multimodal";
            String operationRef = jobType == JobType.VISION
                    ? "media.operation.capability.media-vision-detect"
                    : "media.operation.capability.media-multimodal-observe-source-grounded";
            String jobId = "job-workload-future-version-" + suffix;
            ProcessingJob job = new ProcessingJob(jobId, "request-workload-future-version-" + suffix,
                    TENANT, PRINCIPAL, "source-workload-future-version-" + suffix, jobType,
                    jobType == JobType.VISION ? "vision-local" : "multimodal-local",
                    JobStatus.COMPLETED, now.minusSeconds(20), now.minusSeconds(19), now,
                    Map.of(), "", 3, "", "c".repeat(64), operationRef, 2L);
            MediaJobStore store = workloadStore();
            when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
            when(store.find(TENANT, job.jobId())).thenReturn(Optional.of(job));
            when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
            when(store.workloadDelegationReference(TENANT, job.jobId(), 1)).thenReturn(Optional.of(REF));
            when(store.lifecycleWorkspaceId(TENANT, job.jobId())).thenReturn(Optional.of("workspace-workload-guard"));
            AtomicInteger resolveCalls = new AtomicInteger();
            MediaJobWorkloadDelegation delegation = delegation(resolveCalls, ignored -> allowed(job.jobId()));

            try (MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                    "media-workload-future-version-" + suffix + "-" + System.nanoTime()),
                    store, delegation, localProvider())) {
                assertThatThrownBy(() -> runtime.job(TENANT, PRINCIPAL, job.jobId()))
                        .isInstanceOf(MediaRuntime.WorkloadDelegationUnavailableException.class);
            }
            assertThat(resolveCalls).hasValue(0);
        }
    }

    @Test
    void currentAuthorityCannotResumeAcceptedWorkUntilItsOpaqueReferenceIsDurable() throws Exception {
        Instant now = Instant.now();
        ProcessingJob running = new ProcessingJob("job-workload-orphan-reference", "request-workload-orphan-reference",
                TENANT, PRINCIPAL, "artifact-workload-orphan-reference", JobType.TEXT_TO_SPEECH,
                "local-tts", JobStatus.RUNNING, now.minusSeconds(30), now.minusSeconds(29), null,
                Map.of(), "", 2, "", "f".repeat(64));
        ProcessingAttempt attempt = new ProcessingAttempt(TENANT, running.jobId(), running.requestId(),
                1, 1, running.requestFingerprint(), "local-tts", "provider-operation", "provider-receipt",
                AttemptFinality.UNKNOWN, "", "", null);
        MediaJobStore store = workloadStore();
        when(store.recoverableAfter(anyInt(), any())).thenReturn(List.of());
        when(store.findProcessingAttempt(TENANT, running.jobId(), 1)).thenReturn(Optional.of(attempt));
        when(store.supportsWorkloadDelegationReferences()).thenReturn(true);
        AtomicInteger resolveCalls = new AtomicInteger();
        MediaJobWorkloadDelegation delegation = delegation(resolveCalls, ignored -> allowed(running.jobId()));
        AtomicInteger providerQueries = new AtomicInteger();
        MediaProcessingProvider provider = new MediaProcessingProvider() {
            @Override public String providerId() { return "local-tts"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.TEXT_TO_SPEECH); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.failedFuture(new AssertionError("recovery must not redispatch"));
            }
            @Override public boolean reconcilesExpiredAttempts() { return true; }
            @Override public CompletableFuture<ProviderAttemptObservation> reconcileAttempt(
                    ProviderAttemptQuery query) {
                providerQueries.incrementAndGet();
                return CompletableFuture.completedFuture(new ProviderAttemptObservation(
                        query, AttemptFinality.SUCCEEDED, query.providerReceiptId(),
                        Map.of("providerOutput", "private-result"), "c".repeat(64), Instant.now()));
            }
        };

        try (MediaRuntime runtime = runtime(Path.of(System.getProperty("java.io.tmpdir"),
                "media-workload-orphan-reference-" + System.nanoTime()), store, delegation, provider)) {
            assertThat(runtime.resolveExpiredAttemptFromProvider(running)).isFalse();
            assertThat(resolveCalls).hasValue(0);
            assertThat(providerQueries).hasValue(0);
            verify(store, never()).resolveExpiredAttempt(any(), any(), any(), any(), any());
        }
    }

    private static MediaJobWorkloadDelegation delegation(
            AtomicInteger resolveCalls, IntFunction<WorkloadDelegationGateway.Outcome> decision) {
        WorkloadDelegationGateway gateway = new WorkloadDelegationGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
                return Optional.empty();
            }
            @Override public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
                return Optional.of(decision.apply(resolveCalls.incrementAndGet()));
            }
        };
        return new MediaJobWorkloadDelegation(gateway, new MediaJobWorkloadDelegation.WorkerTokenSource() {
            @Override public boolean ready() { return true; }
            @Override public String currentToken() { return "worker-token"; }
        }, Clock.systemUTC());
    }

    private static WorkloadDelegationGateway.Outcome allowed(String jobId) {
        Instant now = Instant.now();
        return new WorkloadDelegationGateway.Outcome(WorkloadDelegationGateway.Decision.ALLOWED,
                REF, jobId, 1, OPERATION_REF, 1, OPERATION_SCOPE, "1", now, now.plusSeconds(60));
    }

    private static MediaProcessingProvider localProvider() {
        return new MediaProcessingProvider() {
            @Override public String providerId() { return "local-tts"; }
            @Override public Set<JobType> capabilities() { return Set.of(JobType.TEXT_TO_SPEECH); }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return false; }
            @Override public int priority() { return 1; }
            @Override public ProcessingBoundary processingBoundary() { return ProcessingBoundary.LOCAL; }
            @Override public CompletableFuture<Map<String, Object>> process(ProcessingContext context) {
                return CompletableFuture.completedFuture(Map.of());
            }
        };
    }

    private static MediaRuntime runtime(
            Path root, MediaJobStore store, MediaJobWorkloadDelegation delegation,
            MediaProcessingProvider provider) throws Exception {
        java.nio.file.Files.createDirectories(root);
        MediaRuntimeConfig config = new MediaRuntimeConfig(
                true, "dev", 8_093, 1_048_576, 262_144, 1_048_576,
                Duration.ofMinutes(5), 8, "", "", false, false, root);
        return new MediaRuntime(config,
                new LocalMediaRuntimeSupport.FileArtifactStore(root), store,
                new LocalMediaRuntimeSupport.StreamStore(), null,
                MediaSemanticRedactionRuntime.disabled(Duration.ofSeconds(10)),
                MediaLifecyclePublisher.disabled(), List.of(provider),
                List.of(new LocalMediaRuntimeSupport.DiagnosticStreamingProvider()), List.of(),
                null, null, Clock.systemUTC(), null, MediaNativeLifecycleFeedService.unavailable(),
                null, null, delegation);
    }
}
