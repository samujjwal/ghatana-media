package com.ghatana.media.provider.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaJobView;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupTrigger;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptObservation;
import com.ghatana.media.runtime.MediaRuntimeContracts.SttSubmissionSnapshot;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import static org.testcontainers.containers.localstack.LocalStackContainer.Service.S3;

/**
 * PostgreSQL-backed durable multimodal operation snapshot coverage: the persisted
 * {@code mm_operation_snapshot} column is the reconstruction authority for restart
 * recovery, so a read-back spec must equal the submitted spec exactly and a reused
 * request identity with a different spec must conflict.
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlMediaMultimodalSnapshotTest {
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Container
    private static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8")).withServices(S3);

    @Test
    void persistedSnapshotReadsBackTheExactOperationSpec() throws Exception {
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                     integrationEnvironment(bucket()));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            MultimodalOperationSpec spec = spec(1);
            ProcessingJob job = mmJob("request-mm-" + runId());
            store.create(job, job.requestFingerprint(), null, snapshot(spec));

            var readback = store.findMultimodalOperationSnapshot(job.tenantId(), job.jobId());
            assertThat(readback).isPresent();
            MultimodalOperationSnapshot retained = readback.orElseThrow();
            assertThat(retained.operationSpec()).isEqualTo(spec);
            assertThat(retained.rightsDecisionId()).isEqualTo("rights-1");
            assertThat(retained.policyDecisionId()).isEqualTo("policy-1");
            assertThat(retained.consentDecisionId()).isEqualTo("consent-1");
            assertThat(retained.sourceClockEvidenceRef()).isEqualTo("clock-evidence-1");
            assertThat(retained.revocationEpoch()).isEqualTo(0L);

            // Same request identity with the identical spec resolves to the same job.
            assertThat(store.create(job, job.requestFingerprint(), null, snapshot(spec)).jobId())
                    .isEqualTo(job.jobId());
            // A fresh rights resolution may issue a new decision for the same immutable intent.
            var renewed = new MultimodalOperationSnapshot(retained.version(), retained.spec(),
                    "rights-new", "policy-new", "policy-v2", retained.consentDecisionId(),
                    retained.sourceClockEvidenceRef(), retained.revocationEpoch());
            assertThat(store.create(job, job.requestFingerprint(), null, renewed).jobId()).isEqualTo(job.jobId());
            assertThat(store.findMultimodalOperationSnapshot(job.tenantId(), job.jobId()).orElseThrow())
                    .isEqualTo(retained);
            var changedClock = new MultimodalOperationSnapshot(retained.version(), retained.spec(),
                    renewed.rightsDecisionId(), renewed.policyDecisionId(), renewed.policyVersion(),
                    renewed.consentDecisionId(), "different-clock", renewed.revocationEpoch());
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> store.create(job, job.requestFingerprint(), null, changedClock))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("different multimodal operation spec");
            // A different tenant sees no snapshot.
            assertThat(store.findMultimodalOperationSnapshot("tenant-other", job.jobId()))
                    .isEmpty();
        }
    }

    @Test
    void allCanonicalOperationPairsPersistAcrossStoreReconstruction() throws Exception {
        String bucket = bucket();
        List<Map.Entry<String, String>> canonicalPairs = List.of(
                Map.entry("media.multimodal.analyze.cross-modal",
                        "media.operation.capability.media-multimodal-analyze-cross-modal"),
                Map.entry("media.multimodal.describe",
                        "media.operation.capability.media-multimodal-describe"),
                Map.entry("media.multimodal.summarize",
                        "media.operation.capability.media-multimodal-summarize"),
                Map.entry("media.multimodal.extract.structured",
                        "media.operation.capability.media-multimodal-extract-structured"),
                Map.entry("media.multimodal.associate.speaker-face",
                        "media.operation.capability.media-multimodal-associate-speaker-face"),
                Map.entry("media.multimodal.relate.scene-audio",
                        "media.operation.capability.media-multimodal-relate-scene-audio"),
                Map.entry("media.multimodal.observe.source-grounded",
                        "media.operation.capability.media-multimodal-observe-source-grounded"));
        List<ProcessingJob> jobs = new java.util.ArrayList<>();
        List<MultimodalOperationSpec> specs = new java.util.ArrayList<>();

        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                integrationEnvironment(bucket))) {
            try (PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
                for (int index = 0; index < canonicalPairs.size(); index++) {
                    Map.Entry<String, String> pair = canonicalPairs.get(index);
                    List<MultimodalOperationSpec.ChildOperationSpec> children =
                            pair.getKey().equals("media.multimodal.analyze.cross-modal")
                                    ? List.of(
                                            new MultimodalOperationSpec.ChildOperationSpec(
                                                    "stt", JobType.SPEECH_TO_TEXT, "artifact-stt-" + index,
                                                    "sha256:" + SHA_B, SHA_B, "", Map.of()),
                                            new MultimodalOperationSpec.ChildOperationSpec(
                                                    "vision", JobType.VISION, "artifact-vision-" + index,
                                                    "sha256:" + SHA_B, SHA_B, "", Map.of()))
                                    : List.of(new MultimodalOperationSpec.ChildOperationSpec(
                                            "stt", JobType.SPEECH_TO_TEXT, "artifact-stt-" + index,
                                            "sha256:" + SHA_B, SHA_B, "", Map.of()));
                    MultimodalOperationSpec spec = new MultimodalOperationSpec(
                            MultimodalOperationSpec.SPEC_VERSION, pair.getKey(), pair.getValue(), 1,
                            "artifact-src-" + index, "sha256:" + SHA_A, SHA_A, children, null,
                            Map.of("purpose", "mm-canonical-pair-persistence"));
                    ProcessingJob job = mmJob("request-mm-pair-" + index + "-" + runId());

                    store.create(job, job.requestFingerprint(), null, snapshot(spec));
                    jobs.add(job);
                    specs.add(spec);
                }

                // Keep the shared Testcontainers state alive while replacing the store handle.
                PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore();
                store.close();
                try (restarted) {
                    for (int index = 0; index < canonicalPairs.size(); index++) {
                        ProcessingJob job = jobs.get(index);
                        MultimodalOperationSpec expected = specs.get(index);
                        var readback = restarted.findMultimodalOperationSnapshot(
                                job.tenantId(), job.jobId()).orElseThrow();
                        MultimodalOperationSpec retained = readback.operationSpec();

                        assertThat(restarted.find(job.tenantId(), job.jobId()).orElseThrow().status())
                                .isEqualTo(JobStatus.ACCEPTED);
                        assertThat(retained.capabilityRef()).isEqualTo(expected.capabilityRef());
                        assertThat(retained.operationRef()).isEqualTo(expected.operationRef());
                        assertThat(retained.operationVersion()).isEqualTo(1);
                        assertThat(retained).isEqualTo(expected);
                    }
                }
            }
        }
    }

    @Test
    void canonicalTargetOperationBindingPersistsAcrossReadPathsAndStoreReconstruction() throws Exception {
        String bucket = bucket();
        String runId = runId();
        String operationRef = "media.operation.capability.media-multimodal-observe-source-grounded";
        ProcessingJob accepted = mmJob("request-target-operation-" + runId);
        ProcessingJob bound = new ProcessingJob(
                accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(),
                accepted.artifactId(), accepted.jobType(), accepted.providerId(), accepted.status(),
                accepted.createdAt(), accepted.startedAt(), accepted.completedAt(), accepted.result(),
                accepted.failureCode(), accepted.version(), accepted.expectedArtifactVersion(),
                accepted.requestFingerprint(), operationRef, 1L);

        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                integrationEnvironment(bucket))) {
            try (PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
                store.create(bound, bound.requestFingerprint(), null, snapshot(spec(1)));
                assertTargetOperationBinding(store.find(bound.tenantId(), bound.jobId()).orElseThrow(), operationRef, 1L);
                assertTargetOperationBinding(
                        store.findByRequest(bound.tenantId(), bound.requestId()).orElseThrow(), operationRef, 1L);
                assertTargetOperationBinding(
                        store.list(bound.tenantId(), 10).stream()
                                .filter(value -> value.jobId().equals(bound.jobId())).findFirst().orElseThrow(),
                        operationRef, 1L);
                assertTargetOperationBinding(
                        store.create(bound, bound.requestFingerprint(), null, snapshot(spec(1))), operationRef, 1L);

                ProcessingJob changedTarget = new ProcessingJob(
                        bound.jobId(), bound.requestId(), bound.tenantId(), bound.principalId(),
                        bound.artifactId(), bound.jobType(), bound.providerId(), JobStatus.RUNNING,
                        bound.createdAt(), Instant.now(), null, Map.of(), "", bound.version() + 1,
                        bound.expectedArtifactVersion(), bound.requestFingerprint(), operationRef, 2L);
                assertThatThrownBy(() -> store.update(bound, changedTarget))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("identity/version");

                var lease = store.claim(bound, "target-operation-worker", Instant.now().plusSeconds(60));
                assertTargetOperationBinding(
                        store.find(bound.tenantId(), bound.jobId()).orElseThrow(), operationRef, 1L);
                ProcessingJob running = new ProcessingJob(
                        bound.jobId(), bound.requestId(), bound.tenantId(), bound.principalId(),
                        bound.artifactId(), bound.jobType(), bound.providerId(), JobStatus.RUNNING,
                        bound.createdAt(), Instant.now(), null, Map.of(), "", bound.version() + 1,
                        bound.expectedArtifactVersion(), bound.requestFingerprint(), operationRef, 1L);
                store.update(lease, bound, running);
                assertTargetOperationBinding(
                        store.find(bound.tenantId(), bound.jobId()).orElseThrow(), operationRef, 1L);

                ProcessingJob replayWithDifferentTarget = new ProcessingJob(
                        bound.jobId() + "-other", bound.requestId(), bound.tenantId(), bound.principalId(),
                        bound.artifactId(), bound.jobType(), bound.providerId(), bound.status(), bound.createdAt(),
                        null, null, Map.of(), "", 1, bound.expectedArtifactVersion(),
                        bound.requestFingerprint(), operationRef, 2L);
                assertThatThrownBy(() -> store.create(
                        replayWithDifferentTarget, replayWithDifferentTarget.requestFingerprint(), null,
                        snapshot(spec(1))))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("different submission");

                // Keep the testing state configured while replacing the store handle, as a process restart
                // would do while the host's database configuration remains available.
                PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore();
                store.close();
                try (restarted) {
                assertTargetOperationBinding(
                        restarted.find(bound.tenantId(), bound.jobId()).orElseThrow(), operationRef, 1L);
                }
            }
        }
    }

    @Test
    void multimodalSnapshotDoesNotImplyFirstClassTargetOperationBinding() throws Exception {
        ProcessingJob legacy = mmJob("request-target-operation-unbound-" + runId());
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                     integrationEnvironment(bucket()));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            store.create(legacy, legacy.requestFingerprint(), null, snapshot(spec(1)));

            ProcessingJob readback = store.find(legacy.tenantId(), legacy.jobId()).orElseThrow();
            assertThat(readback.canonicalTargetOperationRef()).isNull();
            assertThat(readback.canonicalTargetOperationVersion()).isNull();
        }
    }

    private static void assertTargetOperationBinding(
            ProcessingJob job, String expectedOperationRef, long expectedOperationVersion) {
        assertThat(job.canonicalTargetOperationRef()).isEqualTo(expectedOperationRef);
        assertThat(job.canonicalTargetOperationVersion()).isEqualTo(expectedOperationVersion);
    }

    @Test
    void jobReadbackKeepsCanonicalRequestFingerprintDistinctFromSubmissionDigest() throws Exception {
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                     integrationEnvironment(bucket()));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String runId = runId();
            String tenant = "tenant-" + runId;
            String requestFingerprint = "sha256:" + "a".repeat(64);
            String submissionDigest = "b".repeat(64);
            ProcessingJob job = new ProcessingJob(
                    "job-vis-" + runId, "request-vis-" + runId, tenant,
                    "principal-a", "artifact-a", JobType.VISION, "provider-a",
                    JobStatus.ACCEPTED, Instant.now(), null, null, Map.of(), "", 1,
                    "sha256:" + "c".repeat(64), requestFingerprint);

            store.create(job, submissionDigest);

            assertThat(store.find(tenant, job.jobId()).orElseThrow().requestFingerprint())
                    .isEqualTo(requestFingerprint);
            assertThat(store.findByRequest(tenant, job.requestId()).orElseThrow().requestFingerprint())
                    .isEqualTo(requestFingerprint);
            assertThat(store.list(tenant, 10)).filteredOn(value -> value.jobId().equals(job.jobId()))
                    .singleElement().extracting(ProcessingJob::requestFingerprint)
                    .isEqualTo(requestFingerprint);
            assertThat(store.recoverableAfter(10, null)).filteredOn(value -> value.jobId().equals(job.jobId()))
                    .singleElement().extracting(ProcessingJob::requestFingerprint)
                    .isEqualTo(requestFingerprint);
        }
    }

    @Test
    void replayedRequestIdentityWithADifferentSpecConflicts() throws Exception {
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                     integrationEnvironment(bucket()));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            String requestId = "request-mm-" + runId();
            ProcessingJob job = mmJob(requestId);
            store.create(job, job.requestFingerprint(), null, snapshot(spec(1)));
            var original = spec(1);
            var changed = new MultimodalOperationSpec(original.specVersion(), original.capabilityRef(),
                    original.operationRef(), original.operationVersion(), original.sourceArtifactId(),
                    original.sourceVersion(), original.sourceSha256(), original.children(), original.sourceClock(),
                    Map.of("purpose", "different-purpose"));
            assertThatThrownBy(() -> store.create(
                    job, job.requestFingerprint(), null, snapshot(changed)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different multimodal operation spec");
        }
    }

    @Test
    void exactCleanupCancelsOnlyNeverClaimedChildAndPublishesNoNativeCancellation() throws Exception {
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(integrationEnvironment(bucket()));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            var unclaimed = startParentWithChild(store);
            var wrongFence = new ProviderAttemptContext(unclaimed.attempt().tenantId(),
                    unclaimed.attempt().jobId(), unclaimed.attempt().requestId(), unclaimed.attempt().attemptNumber(),
                    unclaimed.attempt().fencingToken() + 1, unclaimed.attempt().requestFingerprint());
            assertThat(store.cancelUnclaimedMultimodalChild(unclaimed.child(), cleanup(unclaimed.child(), wrongFence)))
                    .isEmpty();

            var claimed = startParentWithChild(store);
            var lease = store.claim(claimed.child(), "vision-worker", Instant.now().plusSeconds(60));
            assertThat(store.cancelUnclaimedMultimodalChild(claimed.child(), cleanup(claimed.child(), claimed.attempt())))
                    .isEmpty();
            store.release(lease);
            assertThat(store.cancelUnclaimedMultimodalChild(claimed.child(), cleanup(claimed.child(), claimed.attempt())))
                    .isEmpty();
            assertThat(store.find(claimed.child().tenantId(), claimed.child().jobId()).orElseThrow().status())
                    .isEqualTo(JobStatus.ACCEPTED);
            assertThat(store.findProcessingAttempt(claimed.child().tenantId(), claimed.child().jobId(), 1)).isEmpty();

            var cancelled = store.cancelUnclaimedMultimodalChild(unclaimed.child(),
                    cleanup(unclaimed.child(), unclaimed.attempt())).orElseThrow();
            assertThat(cancelled.status()).isEqualTo(JobStatus.CANCELLED);
            assertThatThrownBy(() -> store.claim(unclaimed.child(), "late-worker", Instant.now().plusSeconds(60)))
                    .isInstanceOf(IllegalStateException.class);
            try (PostgresqlMediaJobStore reopened = new PostgresqlMediaJobStore()) {
                var observed = reopened.find(cancelled.tenantId(), cancelled.jobId()).orElseThrow();
                assertThat(observed.status()).isEqualTo(JobStatus.CANCELLED);
                assertThat(observed.result()).doesNotContainKey("cancellationRequest");
                assertThat(observed.result().get(ChildCleanupContext.NO_DISPATCH_RESULT_KEY)).isEqualTo(Map.of(
                        "disposition", "NO_DISPATCH", "trigger", "TIMEOUT",
                        "parentJobId", unclaimed.attempt().jobId(),
                        "parentRequestId", unclaimed.attempt().requestId(),
                        "parentAttemptNumber", unclaimed.attempt().attemptNumber(),
                        "parentFencingToken", (int) unclaimed.attempt().fencingToken(),
                        "parentRequestFingerprint", unclaimed.attempt().requestFingerprint(),
                        "triggerChildRequestId", ""));
                assertThat(MediaJobView.externalResult(observed)).isEmpty();
                assertThat(reopened.findProcessingAttempt(cancelled.tenantId(), cancelled.jobId(), 1)).isEmpty();
            }
            try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
                 var events = connection.prepareStatement("""
                         SELECT (SELECT count(*) FROM media_lifecycle_outbox
                                  WHERE tenant_id=? AND event_type='MEDIA_JOB_CANCELLED'
                                    AND payload_json LIKE ?),
                                (SELECT count(*) FROM media_processing_lifecycle_outbox
                                  WHERE tenant_id=? AND aggregate_id=? AND event_type IN
                                      ('media.job.cancel_requested','media.job.cancelled'))
                         """)) {
                events.setString(1, cancelled.tenantId());
                events.setString(2, "%" + cancelled.jobId() + "%");
                events.setString(3, cancelled.tenantId());
                events.setString(4, cancelled.jobId());
                try (var row = events.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isOne();
                    assertThat(row.getInt(2)).isZero();
                }
            }
        }
    }

    private record CleanupFixture(ProcessingJob child, ProviderAttemptContext attempt) { }

    private static CleanupFixture startParentWithChild(PostgresqlMediaJobStore store) {
        ProcessingJob parent = mmJob("request-mm-" + runId());
        store.create(parent, parent.requestFingerprint(), null, snapshot(spec(1)));
        var started = store.startAttempt(parent, running(parent),
                store.claim(parent, "mm-worker", Instant.now().plusSeconds(60)), 1, parent.requestFingerprint());
        ProcessingJob child = childJob(parent, MultimodalOperationSpec.childRequestId(parent.requestId(), "vision"));
        return new CleanupFixture(store.create(child, child.requestFingerprint(), null, null),
                ProviderAttemptContext.from(started.attempt()));
    }

    private static ChildCleanupContext cleanup(ProcessingJob child, ProviderAttemptContext attempt) {
        return new ChildCleanupContext(ChildCleanupTrigger.TIMEOUT, attempt.requestId(), attempt, child.jobId(),
                child.requestId(), child.requestFingerprint(), "");
    }

    @Test
    void parentAndChildAttemptBindingsSurviveStoreRecreationAndExactChildReplay() throws Exception {
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                integrationEnvironment(bucket()))) {
            MultimodalOperationSpec spec = spec(1);
            String requestId = "request-mm-" + runId();
            ProcessingJob parent = mmJob(requestId);
            MultimodalOperationSnapshot retained = snapshot(spec);
            String childRequestId = MultimodalOperationSpec.childRequestId(requestId, "vision");
            ProcessingJob child = childJob(parent, childRequestId);

            try (PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
                store.create(parent, parent.requestFingerprint(), null, retained);
                // Starting the parent requires its accepted row to be durable first.
                var startedParent = store.startAttempt(
                        parent, running(parent),
                        store.claim(parent, "mm-worker", Instant.now().plusSeconds(60)),
                        1, parent.requestFingerprint());
                store.create(child, child.requestFingerprint(), null, null);
                var startedChild = store.startAttempt(
                        child, running(child),
                        store.claim(child, "vision-worker", Instant.now().plusSeconds(60)),
                        1, child.requestFingerprint());

                assertThat(startedParent.running().status()).isEqualTo(JobStatus.RUNNING);
                assertThat(startedChild.running().status()).isEqualTo(JobStatus.RUNNING);

                // Keep the shared Testcontainers state alive while replacing the store
                // handle. No in-memory child registry is available to resolve either job.
                PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore();
                store.close();
                try (restarted) {
                    ProcessingJob parentRead = restarted.findByRequest(parent.tenantId(), requestId)
                            .orElseThrow();
                    ProcessingJob childRead = restarted.findByRequest(parent.tenantId(), childRequestId)
                            .orElseThrow();
                    assertThat(parentRead.jobId()).isEqualTo(parent.jobId());
                    assertThat(parentRead.status()).isEqualTo(JobStatus.RUNNING);
                    assertThat(childRead.jobId()).isEqualTo(child.jobId());
                    assertThat(childRead.status()).isEqualTo(JobStatus.RUNNING);
                    var snapshotRead = restarted.findMultimodalOperationSnapshot(
                            parent.tenantId(), parent.jobId()).orElseThrow();
                    assertThat(snapshotRead.operationSpec()).isEqualTo(spec);
                    assertThat(snapshotRead.rightsDecisionId()).isEqualTo(retained.rightsDecisionId());
                    assertThat(snapshotRead.policyDecisionId()).isEqualTo(retained.policyDecisionId());
                    assertThat(snapshotRead.consentDecisionId()).isEqualTo(retained.consentDecisionId());
                    assertThat(restarted.findProcessingAttempt(parent.tenantId(), parent.jobId(), 1))
                            .isPresent();
                    assertThat(restarted.findProcessingAttempt(parent.tenantId(), child.jobId(), 1))
                            .isPresent();
                    assertThat(restarted.findProcessingAttempt(parent.tenantId(), child.jobId(), 2))
                            .isEmpty();

                    // Exact deterministic child submission is idempotent after restart; it
                    // resolves the persisted child row and does not create another attempt.
                    assertThat(restarted.create(child, child.requestFingerprint(), null, null).jobId())
                            .isEqualTo(child.jobId());
                    assertThat(restarted.findByRequest(parent.tenantId(), childRequestId))
                            .contains(childRead);
                    assertThat(restarted.findProcessingAttempt(parent.tenantId(), child.jobId(), 2))
                            .isEmpty();
                }
            }
        }
    }

    @Test
    void fusedChildObservationsWithoutTypedArtifactCannotFinalizeAcrossStoreRestart() throws Exception {
        String bucket = bucket();
        String requestId = "request-mm-result-" + runId();
        MultimodalOperationSpec spec = spec(1);
        ProcessingJob parent = mmJob(requestId);
        Map<String, Object> fusedResult;
        ProcessingAttempt receiptAttempt;
        List<String> childJobIds = new java.util.ArrayList<>();
        List<String> childRequestIds = new java.util.ArrayList<>();
        List<Map<String, Object>> childResults = new java.util.ArrayList<>();
        var observedAt = Instant.ofEpochMilli(Instant.now().toEpochMilli());

        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                integrationEnvironment(bucket))) {
            try (PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
                store.create(parent, parent.requestFingerprint(), null, snapshot(spec));
                var parentLease = store.claim(parent, "mm-worker", Instant.now().plusSeconds(60));
                var parentStart = store.startAttempt(
                        parent, running(parent), parentLease, 1, parent.requestFingerprint());

                List<ProcessingJob> children = new java.util.ArrayList<>();
                for (MultimodalOperationSpec.ChildOperationSpec childSpec : spec.children()) {
                    String childRequestId = MultimodalOperationSpec.childRequestId(requestId, childSpec.childKey());
                    String childJobId = "job-mm-" + childSpec.childKey() + "-" + runId();
                    String providerId = childSpec.providerHint().isBlank()
                            ? "provider-" + childSpec.jobType().name().toLowerCase(java.util.Locale.ROOT)
                            : childSpec.providerHint();
                    ProcessingJob acceptedChild = new ProcessingJob(
                            childJobId, childRequestId, parent.tenantId(), parent.principalId(),
                            childSpec.artifactId(), childSpec.jobType(), providerId, JobStatus.ACCEPTED,
                            Instant.now(), null, null, Map.of(), "", 1, childSpec.artifactVersion(),
                            "d".repeat(64));
                    ProcessingJobRequest childRequest = new ProcessingJobRequest(
                            childRequestId, parent.tenantId(), parent.principalId(), requestId,
                            childSpec.artifactId(), childSpec.artifactVersion(), childSpec.jobType(),
                            providerId, childSpec.parameters());
                    SttSubmissionSnapshot sttSnapshot = SttSubmissionSnapshot.from(childRequest);
                    store.create(acceptedChild, acceptedChild.requestFingerprint(), sttSnapshot, null);
                    var childLease = store.claim(acceptedChild, "child-worker-" + childSpec.childKey(),
                            Instant.now().plusSeconds(60));
                    var childStart = store.startAttempt(acceptedChild, running(acceptedChild), childLease,
                            1, acceptedChild.requestFingerprint());
                    Map<String, Object> childResult = Map.of("text", "fixture:" + childSpec.childKey());
                    var childWithReceipt = store.recordProviderReceipt(childStart.attempt(), childLease,
                            "child-operation-" + acceptedChild.jobId(), "child-receipt-" + acceptedChild.jobId());
                    ProviderAttemptObservation childObservation = new ProviderAttemptObservation(
                            childWithReceipt.query(), AttemptFinality.SUCCEEDED,
                            childWithReceipt.providerReceiptId(), childResult, "e".repeat(64), observedAt);
                    ProcessingJob completedChild = new ProcessingJob(
                            acceptedChild.jobId(), acceptedChild.requestId(), acceptedChild.tenantId(),
                            acceptedChild.principalId(), acceptedChild.artifactId(), acceptedChild.jobType(),
                            acceptedChild.providerId(), JobStatus.COMPLETED, acceptedChild.createdAt(),
                            childStart.running().startedAt(), observedAt, childResult, "",
                            childStart.running().version() + 1, acceptedChild.expectedArtifactVersion(),
                            acceptedChild.requestFingerprint());
                    MediaLifecycleEvent childEvent = new MediaLifecycleEvent(
                            "media:mm-child-result:" + acceptedChild.jobId(), "media.job.completed",
                            acceptedChild.tenantId(), acceptedChild.principalId(), acceptedChild.requestId(),
                            acceptedChild.requestId(), "job", acceptedChild.jobId(), completedChild.version(),
                            "INTERNAL", observedAt, Map.of("jobId", acceptedChild.jobId(), "status", "COMPLETED"));
                    store.commitFinalOutcome(childStart.running(), childWithReceipt, completedChild,
                            childObservation, childEvent);
                    children.add(completedChild);
                    childJobIds.add(completedChild.jobId());
                    childRequestIds.add(completedChild.requestId());
                    childResults.add(childResult);
                }
                fusedResult = MultimodalOperationSpec.fusedResult(spec, children);
                receiptAttempt = store.recordProviderReceipt(
                        parentStart.attempt(), parentLease, "mm-operation-" + parent.jobId(),
                        "mm-receipt-" + parent.jobId());
                ProviderAttemptObservation observation = new ProviderAttemptObservation(
                        receiptAttempt.query(), AttemptFinality.SUCCEEDED, receiptAttempt.providerReceiptId(),
                        fusedResult, "f".repeat(64), observedAt);
                ProcessingJob completedParent = new ProcessingJob(
                        parent.jobId(), parent.requestId(), parent.tenantId(), parent.principalId(),
                        parent.artifactId(), parent.jobType(), parent.providerId(), JobStatus.COMPLETED,
                        parent.createdAt(), parentStart.running().startedAt(), observedAt, fusedResult, "",
                        parentStart.running().version() + 1, parent.expectedArtifactVersion(),
                        parent.requestFingerprint());
                MediaLifecycleEvent completedEvent = new MediaLifecycleEvent(
                        "media:mm-result:" + parent.jobId(), "media.job.completed", parent.tenantId(),
                        parent.principalId(), parent.requestId(), parent.requestId(), "job", parent.jobId(),
                        completedParent.version(), "INTERNAL", observedAt,
                        Map.of("jobId", parent.jobId(), "status", "COMPLETED"));
                assertThatThrownBy(() -> store.commitFinalOutcome(parentStart.running(), receiptAttempt,
                        completedParent, observation, completedEvent))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("outputVersionRefs");
                assertThat(store.find(parent.tenantId(), parent.jobId()).orElseThrow().status())
                        .isEqualTo(JobStatus.RUNNING);
                assertThat(store.findProcessingAttempt(parent.tenantId(), parent.jobId(), 1).orElseThrow().finality())
                        .isEqualTo(AttemptFinality.UNKNOWN);

                // Reusing the canonical request and spec still resolves to the same nonterminal parent.
                assertThat(store.create(parent, parent.requestFingerprint(), null, snapshot(spec)).jobId())
                        .isEqualTo(parent.jobId());

                // Keep the shared Testcontainers runtime state alive while replacing the
                // store handle; closing its final reference tears down the test database.
                PostgresqlMediaJobStore restarted = new PostgresqlMediaJobStore();
                store.close();
                try (restarted) {
                    ProcessingJob readback = restarted.findByRequest(parent.tenantId(), requestId).orElseThrow();
                    assertThat(readback.status()).isEqualTo(JobStatus.RUNNING);
                    assertThat(readback.result()).isEmpty();
                    assertThat(restarted.findProcessingAttempt(parent.tenantId(), parent.jobId(), 1)
                            .orElseThrow().finality()).isEqualTo(AttemptFinality.UNKNOWN);
                    // A fresh store handle resolves the same accepted/running identity; it does not
                    // turn inline child observations into a typed terminal result after restart.
                    ProcessingJob retryAfterLostAck = restarted.create(
                            parent, parent.requestFingerprint(), null, snapshot(spec));
                    assertThat(retryAfterLostAck.jobId()).isEqualTo(readback.jobId());
                    assertThat(retryAfterLostAck.status()).isEqualTo(JobStatus.RUNNING);
                    assertThat(retryAfterLostAck.result()).isEmpty();
                    assertThat(restarted.findMultimodalOperationSnapshot(parent.tenantId(), parent.jobId())
                            .orElseThrow().operationSpec()).isEqualTo(spec);
                    var attempt = restarted.findProcessingAttempt(parent.tenantId(), parent.jobId(), 1).orElseThrow();
                    assertThat(attempt.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
                    assertThat(attempt.providerOperationId()).isEqualTo("mm-operation-" + parent.jobId());
                    assertThat(attempt.providerReceiptId()).isEqualTo("mm-receipt-" + parent.jobId());
                    assertThat(attempt.resultDigest()).isEqualTo(sha256(fusedResult));
                    assertThat(attempt.observedAt()).isEqualTo(observedAt);
                    assertThat(restarted.findProcessingAttempt(parent.tenantId(), parent.jobId(), 2)).isEmpty();

                    for (int index = 0; index < childJobIds.size(); index++) {
                        ProcessingJob childReadback = restarted.findByRequest(
                                parent.tenantId(), childRequestIds.get(index)).orElseThrow();
                        assertThat(childReadback.jobId()).isEqualTo(childJobIds.get(index));
                        assertThat(childReadback.status()).isEqualTo(JobStatus.COMPLETED);
                        assertThat(MediaJobRequestFingerprint.canonicalJson(childReadback.result()))
                                .isEqualTo(MediaJobRequestFingerprint.canonicalJson(childResults.get(index)));
                        assertThat(childReadback.artifactId())
                                .isEqualTo(spec.children().get(index).artifactId());
                        assertThat(childReadback.expectedArtifactVersion())
                                .isEqualTo(spec.children().get(index).artifactVersion());
                        assertThat(childReadback.jobType()).isEqualTo(spec.children().get(index).jobType());
                        var childAttempt = restarted.findProcessingAttempt(
                                parent.tenantId(), childReadback.jobId(), 1).orElseThrow();
                        assertThat(childAttempt.finality()).isEqualTo(AttemptFinality.SUCCEEDED);
                        assertThat(childAttempt.requestId()).isEqualTo(childReadback.requestId());
                        assertThat(childAttempt.requestFingerprint()).isEqualTo(childReadback.requestFingerprint());
                        assertThat(childAttempt.providerOperationId())
                                .isEqualTo("child-operation-" + childReadback.jobId());
                        assertThat(childAttempt.providerReceiptId())
                                .isEqualTo("child-receipt-" + childReadback.jobId());
                        assertThat(restarted.findProcessingAttempt(
                                parent.tenantId(), childReadback.jobId(), 2)).isEmpty();
                    }
                }
            }
        }
    }

    @Test
    void snapshotIsRequiredForMultimodalAndAbsentForOtherJobTypes() throws Exception {
        try (AutoCloseable ignored = MediaAwsPostgresqlRuntimeState.installForTesting(
                     integrationEnvironment(bucket()));
             PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob mm = mmJob("request-mm-" + runId());
            assertThatThrownBy(() -> store.create(mm, mm.requestFingerprint(), null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("retained operation snapshot");

            ProcessingJob vision = new ProcessingJob(
                    "job-vis-" + runId(), "request-vis-" + runId(), "tenant-" + runId(),
                    "principal-a", "artifact-a", JobType.VISION, "provider-a",
                    JobStatus.ACCEPTED, Instant.now(), null, null, Map.of(), "", 1,
                    "", "c".repeat(64));
            store.create(vision);
            assertThat(store.findMultimodalOperationSnapshot(
                    vision.tenantId(), vision.jobId())).isEmpty();
            // A snapshot on a non-multimodal job is rejected at the fence.
            assertThatThrownBy(() -> store.create(
                    vision, vision.requestFingerprint(), null, snapshot(spec(1))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static String bucket() throws Exception {
        String bucket = "media-mm-" + UUID.randomUUID().toString().replace("-", "");
        try (S3Client client = S3Client.builder()
                .endpointOverride(LOCALSTACK.getEndpointOverride(S3))
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()) {
            client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
        return bucket;
    }

    private static Map<String, String> integrationEnvironment(String bucket) {
        Map<String, String> environment = new HashMap<>();
        environment.put("MEDIA_RUNTIME_ENVIRONMENT", "test");
        environment.put("MEDIA_POSTGRES_JDBC_URL", POSTGRES.getJdbcUrl());
        environment.put("MEDIA_POSTGRES_USER", POSTGRES.getUsername());
        environment.put("MEDIA_POSTGRES_PASSWORD_REFERENCE", "secret:env:MEDIA_MM_DB_PASSWORD");
        environment.put("MEDIA_MM_DB_PASSWORD", POSTGRES.getPassword());
        environment.put("MEDIA_POSTGRES_DRIVER", "org.postgresql.Driver");
        environment.put("MEDIA_POSTGRES_POOL_SIZE", "4");
        environment.put("MEDIA_S3_BUCKET", bucket);
        environment.put("MEDIA_S3_ENDPOINT", LOCALSTACK.getEndpointOverride(S3).toString());
        environment.put("MEDIA_S3_REGION", LOCALSTACK.getRegion());
        environment.put("MEDIA_S3_PATH_STYLE", "true");
        environment.put("MEDIA_S3_REQUEST_CHECKSUM_CALCULATION", "WHEN_REQUIRED");
        environment.put("MEDIA_S3_ACCESS_KEY_REFERENCE", "secret:env:MEDIA_MM_ACCESS");
        environment.put("MEDIA_S3_SECRET_KEY_REFERENCE", "secret:env:MEDIA_MM_SECRET");
        environment.put("MEDIA_MM_ACCESS", LOCALSTACK.getAccessKey());
        environment.put("MEDIA_MM_SECRET", LOCALSTACK.getSecretKey());
        return environment;
    }

    private static ProcessingJob mmJob(String requestId) {
        String runId = runId();
        return new ProcessingJob(
                "job-mm-" + runId, requestId, "tenant-" + runId, "principal-a",
                "artifact-src", JobType.MULTIMODAL, "provider-mm", JobStatus.ACCEPTED,
                Instant.now(), null, null, Map.of(), "", 1,
                "", SHA_B.substring(0, 40) + runId.substring(0, 24));
    }

    private static ProcessingJob childJob(ProcessingJob parent, String requestId) {
        String childRunId = runId();
        return new ProcessingJob(
                "job-vis-" + childRunId, requestId, parent.tenantId(), parent.principalId(),
                "artifact-vis", JobType.VISION, "provider-vis", JobStatus.ACCEPTED,
                Instant.now(), null, null, Map.of(), "", 1,
                "sha256:" + SHA_B, SHA_A.substring(0, 40) + childRunId.substring(0, 24));
    }

    private static ProcessingJob running(ProcessingJob accepted) {
        return new ProcessingJob(
                accepted.jobId(), accepted.requestId(), accepted.tenantId(), accepted.principalId(),
                accepted.artifactId(), accepted.jobType(), accepted.providerId(), JobStatus.RUNNING,
                accepted.createdAt(), Instant.now(), null, Map.of(), "", accepted.version() + 1,
                accepted.expectedArtifactVersion(), accepted.requestFingerprint());
    }

    private static MultimodalOperationSnapshot snapshot(MultimodalOperationSpec spec) {
        return new MultimodalOperationSnapshot(
                MultimodalOperationSnapshot.AUTHORIZED_VERSION, spec.toParametersValue(),
                "rights-1", "policy-1", "policy-v1", "consent-1", "clock-evidence-1", 0L);
    }

    private static MultimodalOperationSpec spec(int operationVersion) {
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                "media.multimodal.observe.source-grounded",
                "media.operation.capability.media-multimodal-observe-source-grounded",
                operationVersion, "artifact-src", "sha256:" + SHA_A, SHA_A,
                List.of(
                        new MultimodalOperationSpec.ChildOperationSpec("stt",
                                JobType.SPEECH_TO_TEXT, "artifact-stt", "sha256:" + SHA_B,
                                SHA_B, "", Map.of()),
                        new MultimodalOperationSpec.ChildOperationSpec("vision",
                                JobType.VISION, "artifact-vis", "sha256:" + SHA_B,
                                SHA_B, "", Map.of())),
                new MultimodalOperationSpec.SourceClockBinding(
                        "clock-evidence-1", 48_000, 0, "src-clock", 96_000),
                Map.of("purpose", "mm-observe"));
    }

    private static String runId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String sha256(Object value) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(tools.jackson.databind.json.JsonMapper.builder()
                        .addModules(tools.jackson.databind.cfg.MapperBuilder.findModules())
                        .build().writeValueAsBytes(value));
        return java.util.HexFormat.of().formatHex(digest);
    }
}
