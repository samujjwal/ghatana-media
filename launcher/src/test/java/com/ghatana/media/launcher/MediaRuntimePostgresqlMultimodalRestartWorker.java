package com.ghatana.media.launcher;

import com.ghatana.media.provider.aws.PostgresqlMediaJobStore;
import com.ghatana.media.provider.aws.S3PostgresqlMediaArtifactStore;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ChildCleanupTrigger;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderAttemptContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobLease;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaJobStoreConflictException;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Separate JVMs seed and recover PostgreSQL state without sharing callbacks or runtime memory. */
public final class MediaRuntimePostgresqlMultimodalRestartWorker {
    private static final String JOB_FINGERPRINT =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String CHILD_FINGERPRINT =
            "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
    private static final String SOURCE_SHA = "a".repeat(64);
    private static final String CHILD_SHA = "b".repeat(64);
    private static final String TARGET_OPERATION_REF =
            "media.operation.capability.media-multimodal-observe-source-grounded";

    private MediaRuntimePostgresqlMultimodalRestartWorker() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 6) throw new IllegalArgumentException("mode, marker, tenant, parent, child, request required");
        String mode = args[0];
        Path marker = Path.of(args[1]);
        String tenantId = args[2];
        String parentJobId = args[3];
        String childJobId = args[4];
        String parentRequestId = args[5];
        if ("qualified-cross-modal".equals(mode)) {
            Path root = marker.getParent().resolve("qualified-cross-modal-artifacts");
            Files.createDirectories(root);
            MediaRuntimeMultimodalAdmissionTest.explicitlyQualifiedCrossModalRunsThroughCanonicalRuntimeAndReadsTypedResult(root);
            write(marker, "QUALIFIED_CROSS_MODAL_TYPED_READBACK");
            return;
        }
        switch (mode) {
            case "seed" -> seedAndWait(marker, tenantId, parentJobId, childJobId, parentRequestId, false);
            case "seed-no-dispatch" -> seedAndWait(marker, tenantId, parentJobId, childJobId, parentRequestId, true);
            case "seed-pre-receipt" -> seedCutAndWait(
                    marker, tenantId, parentJobId, childJobId, parentRequestId, false);
            case "seed-post-receipt" -> seedCutAndWait(
                    marker, tenantId, parentJobId, childJobId, parentRequestId, true);
            case "recover" -> recoverWithEmptyProviderRegistry(
                    marker, tenantId, parentJobId, childJobId, parentRequestId, false);
            case "recover-no-dispatch" -> recoverWithEmptyProviderRegistry(
                    marker, tenantId, parentJobId, childJobId, parentRequestId, true);
            case "recover-pre-receipt" -> recoverCutWithEmptyProviderRegistry(
                    marker, tenantId, parentJobId, childJobId, parentRequestId, false);
            case "recover-post-receipt" -> recoverCutWithEmptyProviderRegistry(
                    marker, tenantId, parentJobId, childJobId, parentRequestId, true);
            case "parent-cas" -> rejectStaleParentAcknowledgement(
                    marker, tenantId, parentJobId, parentRequestId);
            default -> throw new IllegalArgumentException("unsupported worker mode: " + mode);
        }
    }

    private static void rejectStaleParentAcknowledgement(
            Path marker, String tenantId, String parentJobId, String parentRequestId) throws Exception {
        Instant createdAt = Instant.ofEpochMilli(System.currentTimeMillis());
        ProcessingJob acceptedParent = new ProcessingJob(parentJobId, parentRequestId, tenantId,
                "principal-mm-runtime", "artifact-mm-source", JobType.MULTIMODAL,
                "provider-mm-fixture", JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                "sha256:" + SOURCE_SHA, JOB_FINGERPRINT, TARGET_OPERATION_REF, 1L);
        MultimodalOperationSnapshot snapshot = new MultimodalOperationSnapshot(
                MultimodalOperationSnapshot.AUTHORIZED_VERSION, spec().toParametersValue(),
                "fixture-rights", "fixture-policy", "fixture-policy-v1", "fixture-consent",
                "fixture-clock-evidence", 0L);

        try (PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            ProcessingJob staleParent = store.create(acceptedParent, JOB_FINGERPRINT, null, snapshot);
            ProcessingJob persistedAcknowledgement = new ProcessingJob(
                    staleParent.jobId(), staleParent.requestId(), staleParent.tenantId(), staleParent.principalId(),
                    staleParent.artifactId(), staleParent.jobType(), staleParent.providerId(), staleParent.status(),
                    staleParent.createdAt(), staleParent.startedAt(), staleParent.completedAt(),
                    Map.of("checkpoint", "first-acknowledgement"), staleParent.failureCode(),
                    staleParent.version() + 1, staleParent.expectedArtifactVersion(), staleParent.requestFingerprint(),
                    staleParent.canonicalTargetOperationRef(), staleParent.canonicalTargetOperationVersion());
            store.update(staleParent, persistedAcknowledgement);

            ProcessingJob competingAcknowledgement = new ProcessingJob(
                    staleParent.jobId(), staleParent.requestId(), staleParent.tenantId(), staleParent.principalId(),
                    staleParent.artifactId(), staleParent.jobType(), staleParent.providerId(), staleParent.status(),
                    staleParent.createdAt(), staleParent.startedAt(), staleParent.completedAt(),
                    Map.of("checkpoint", "stale-competing-acknowledgement"), staleParent.failureCode(),
                    staleParent.version() + 1, staleParent.expectedArtifactVersion(), staleParent.requestFingerprint(),
                    staleParent.canonicalTargetOperationRef(), staleParent.canonicalTargetOperationVersion());
            try {
                store.update(staleParent, competingAcknowledgement);
                throw new AssertionError("stale parent acknowledgement unexpectedly replaced persisted state");
            } catch (MediaJobStoreConflictException expected) {
                ProcessingJob observed = store.find(tenantId, parentJobId).orElseThrow();
                if (!"first-acknowledgement".equals(observed.result().get("checkpoint"))) {
                    throw new AssertionError("stale parent write changed the persisted acknowledgement");
                }
            }
        }
        write(marker, "STALE_PARENT_WRITE_REJECTED");
    }

    private static void seedAndWait(
            Path marker, String tenantId, String parentJobId, String childJobId, String parentRequestId, boolean noDispatch)
            throws Exception {
        String sourceArtifactId = "artifact-mm-source";
        String sourceSha = SOURCE_SHA;
        if (noDispatch) {
            var image = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
            image.setRGB(0, 0, 0xffffff);
            var encoded = new java.io.ByteArrayOutputStream();
            if (!javax.imageio.ImageIO.write(image, "png", encoded)) {
                throw new IllegalStateException("PNG fixture encoder unavailable");
            }
            byte[] input = encoded.toByteArray();
            sourceSha = java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(input));
            try (var artifacts = new S3PostgresqlMediaArtifactStore()) {
                var upload = artifacts.begin(new UploadRequest(tenantId, "principal-mm-runtime", "source.png",
                        "image/png", input.length, sourceSha, "INTERNAL", Duration.ofDays(1), Map.of()),
                        parentRequestId + "-fixture-source");
                artifacts.append(tenantId, "principal-mm-runtime", upload.uploadId(), 0, input, 1024);
                sourceArtifactId = artifacts.complete(tenantId, "principal-mm-runtime", upload.uploadId()).artifactId();
            }
        }
        MultimodalOperationSpec spec = spec(sourceArtifactId, sourceSha);
        String childRequestId = MultimodalOperationSpec.childRequestId(parentRequestId, "vision");
        Instant createdAt = Instant.ofEpochMilli(System.currentTimeMillis());
        ProcessingJob parent = new ProcessingJob(parentJobId, parentRequestId, tenantId,
                "principal-mm-runtime", sourceArtifactId, JobType.MULTIMODAL,
                noDispatch ? MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID : "provider-mm-fixture",
                JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                "sha256:" + sourceSha, JOB_FINGERPRINT, TARGET_OPERATION_REF, 1L);
        ProcessingJob child = new ProcessingJob(childJobId, childRequestId, tenantId,
                parent.principalId(), "artifact-mm-vision", JobType.VISION,
                "provider-mm-child-fixture", JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                "sha256:" + CHILD_SHA, noDispatch ? "sha256:" + CHILD_FINGERPRINT : CHILD_FINGERPRINT);
        MultimodalOperationSnapshot snapshot = new MultimodalOperationSnapshot(
                MultimodalOperationSnapshot.AUTHORIZED_VERSION, spec.toParametersValue(),
                "fixture-rights", "fixture-policy", "fixture-policy-v1", "fixture-consent",
                "fixture-clock-evidence", 0L);

        try (PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            if (noDispatch) {
                store.create(parent, JOB_FINGERPRINT, null, snapshot, new MediaLifecycleEvent(
                        "media:media.job.accepted:" + parent.jobId() + ":" + parent.version(),
                        "media.job.accepted", tenantId, parent.principalId(), parent.requestId(), parent.requestId(),
                        "processing-job", parent.jobId(), parent.version(), "INTERNAL", parent.createdAt(),
                        Map.of("jobId", parent.jobId(), "operationRef", "media.operation-slice.submit-job",
                                "admissionState", "ACCEPTED")));
            } else {
                store.create(parent, JOB_FINGERPRINT, null, snapshot);
            }
            JobLease parentLease = store.claim(parent, "mm-parent-fixture", Instant.now().plusSeconds(2));
            ProcessingJob runningParent = running(parent);
            var parentStart = store.startAttempt(parent, runningParent, parentLease, 1, JOB_FINGERPRINT);

            store.create(child, CHILD_FINGERPRINT);
            if (noDispatch) {
                store.cancelUnclaimedMultimodalChild(child, new ChildCleanupContext(
                        ChildCleanupTrigger.TIMEOUT, parentRequestId, ProviderAttemptContext.from(parentStart.attempt()),
                        childJobId, childRequestId, child.requestFingerprint(), "")).orElseThrow();
            } else {
                seedUnknownChild(store, child, childJobId, tenantId);
            }
        }
        write(marker, noDispatch ? "CHILD_NO_DISPATCH_COMMITTED" : "CHILD_UNKNOWN_COMMITTED");
        // Parent test kills this process after the durable child state transaction.
        while (true) Thread.sleep(60_000);
    }

    private static void seedUnknownChild(PostgresqlMediaJobStore store, ProcessingJob child,
                                         String childJobId, String tenantId) {
        JobLease childLease = store.claim(child, "mm-child-fixture", Instant.now().plusSeconds(120));
        var childStart = store.startAttempt(child, running(child), childLease, 1, CHILD_FINGERPRINT);
        ProcessingAttempt withFixtureReceipt = store.recordProviderReceipt(
                childStart.attempt(), childLease,
                "fixture-operation-" + childJobId, "fixture-receipt-" + childJobId);
        Instant observedAt = Instant.ofEpochMilli(System.currentTimeMillis());
        ProcessingJob unknownChild = new ProcessingJob(
                child.jobId(), child.requestId(), child.tenantId(), child.principalId(), child.artifactId(),
                child.jobType(), child.providerId(), JobStatus.OUTCOME_UNKNOWN, child.createdAt(),
                childStart.running().startedAt(), observedAt,
                Map.of("fixture", "synthetic UNKNOWN; no provider effect asserted"),
                "PROCESSING_OUTCOME_UNKNOWN", childStart.running().version() + 1,
                child.expectedArtifactVersion(), child.requestFingerprint());
        MediaLifecycleEvent event = new MediaLifecycleEvent(
                "media:mm-runtime-child:unknown:" + childJobId, "media.job.outcome_unknown", tenantId,
                child.principalId(), child.requestId(), child.requestId(), "job", childJobId,
                unknownChild.version(), "INTERNAL", observedAt,
                Map.of("status", "OUTCOME_UNKNOWN", "fixture", "synthetic"));
        store.markOutcomeUnknown(childStart.running(), withFixtureReceipt, unknownChild,
                Map.of("fixture", "synthetic child state"), event);
    }

    private static void seedCutAndWait(
            Path marker, String tenantId, String parentJobId, String childJobId, String parentRequestId,
            boolean persistReceipt) throws Exception {
        Instant createdAt = Instant.ofEpochMilli(System.currentTimeMillis());
        ProcessingJob parent = new ProcessingJob(parentJobId, parentRequestId, tenantId,
                "principal-mm-runtime", "artifact-mm-source", JobType.MULTIMODAL,
                "provider-mm-fixture", JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                "sha256:" + SOURCE_SHA, JOB_FINGERPRINT, TARGET_OPERATION_REF, 1L);
        String childRequestId = MultimodalOperationSpec.childRequestId(parentRequestId, "vision");
        ProcessingJob child = new ProcessingJob(childJobId, childRequestId, tenantId,
                parent.principalId(), "artifact-mm-vision", JobType.VISION,
                "provider-mm-child-fixture", JobStatus.ACCEPTED, createdAt, null, null, Map.of(), "", 1,
                "sha256:" + CHILD_SHA, CHILD_FINGERPRINT);
        MultimodalOperationSnapshot snapshot = new MultimodalOperationSnapshot(
                MultimodalOperationSnapshot.AUTHORIZED_VERSION, spec().toParametersValue(),
                "fixture-rights", "fixture-policy", "fixture-policy-v1", "fixture-consent",
                "fixture-clock-evidence", 0L);

        try (PostgresqlMediaJobStore store = new PostgresqlMediaJobStore()) {
            store.create(parent, JOB_FINGERPRINT, null, snapshot);
            JobLease parentLease = store.claim(parent, "mm-parent-cut-fixture", Instant.now().plusSeconds(2));
            store.startAttempt(parent, running(parent), parentLease, 1, JOB_FINGERPRINT);

            store.create(child, CHILD_FINGERPRINT);
            JobLease childLease = store.claim(child, "mm-child-cut-fixture", Instant.now().plusSeconds(120));
            var childStart = store.startAttempt(child, running(child), childLease, 1, CHILD_FINGERPRINT);
            if (persistReceipt) {
                store.recordProviderReceipt(childStart.attempt(), childLease,
                        "fixture-operation-" + childJobId, "fixture-receipt-" + childJobId);
            }
            ProcessingAttempt durableAttempt = store.findProcessingAttempt(tenantId, childJobId, 1).orElseThrow();
            boolean operationIdPresent = !durableAttempt.providerOperationId().isBlank();
            boolean receiptIdPresent = !durableAttempt.providerReceiptId().isBlank();
            if (operationIdPresent != persistReceipt || receiptIdPresent != persistReceipt) {
                throw new AssertionError("synthetic cut did not read back the expected PostgreSQL receipt state");
            }
            write(marker, persistReceipt ? "CHILD_POST_RECEIPT" : "CHILD_PRE_RECEIPT");
        }
        // Parent test kills this JVM at the durable pre-finality cut; no provider is invoked.
        while (true) Thread.sleep(60_000);
    }

    private static void recoverCutWithEmptyProviderRegistry(
            Path marker, String tenantId, String parentJobId, String childJobId, String parentRequestId,
            boolean receiptExpected) throws Exception {
        Path root = marker.getParent().resolve("media-runtime-root-" + childJobId);
        Files.createDirectories(root);
        PostgresqlMediaJobStore store = new PostgresqlMediaJobStore();
        MediaRuntime runtime = null;
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline && store.recoverableAfter(100, null).stream()
                    .noneMatch(job -> job.jobId().equals(parentJobId))) {
                Thread.sleep(25);
            }
            if (store.recoverableAfter(100, null).stream().noneMatch(job -> job.jobId().equals(parentJobId))) {
                throw new AssertionError("synthetic MM parent lease did not expire for recovery");
            }
            // An empty registry prevents any provider effect; startup can only reconcile persisted state.
            runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                            Duration.ofSeconds(30), 8, "", "", false, false, root),
                    new LocalMediaRuntimeSupport.FileArtifactStore(root), store,
                    new LocalMediaRuntimeSupport.StreamStore(), null, List.of(), List.of());
            ProcessingJob parent = runtime.job(tenantId, "principal-mm-runtime", parentJobId).orElseThrow();
            ProcessingJob child = store.find(tenantId, childJobId).orElseThrow();
            ProcessingAttempt attempt = store.findProcessingAttempt(tenantId, childJobId, 1).orElseThrow();
            if (parent.status() != JobStatus.OUTCOME_UNKNOWN
                    || !"UNKNOWN".equals(parent.result().get("providerOutcome"))
                    || !TARGET_OPERATION_REF.equals(parent.canonicalTargetOperationRef())
                    || !Long.valueOf(1L).equals(parent.canonicalTargetOperationVersion())) {
                throw new AssertionError("pre-finality child cut must recover parent as honest UNKNOWN");
            }
            if (child.status() != JobStatus.RUNNING
                    || !child.requestId().equals(MultimodalOperationSpec.childRequestId(parentRequestId, "vision"))
                    || !child.requestFingerprint().equals(CHILD_FINGERPRINT)) {
                throw new AssertionError("recovery changed the persisted running child or its request binding");
            }
            boolean operationIdPresent = !attempt.providerOperationId().isBlank();
            boolean receiptIdPresent = !attempt.providerReceiptId().isBlank();
            if (attempt.finality() != AttemptFinality.UNKNOWN
                    || operationIdPresent != receiptExpected || receiptIdPresent != receiptExpected
                    || store.findProcessingAttempt(tenantId, childJobId, 2).isPresent()) {
                throw new AssertionError("receipt checkpoint changed, finalized, or redispatched after restart");
            }
            write(marker, "CHILD_CUT_OUTCOME_UNKNOWN");
        } finally {
            if (runtime != null) runtime.close();
            else store.close();
        }
    }

    private static void recoverWithEmptyProviderRegistry(
            Path marker, String tenantId, String parentJobId, String childJobId, String parentRequestId, boolean noDispatch)
            throws Exception {
        Path root = marker.getParent().resolve("media-runtime-root");
        Files.createDirectories(root);
        PostgresqlMediaJobStore store = new PostgresqlMediaJobStore();
        MediaRuntime runtime = null;
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline && store.recoverableAfter(100, null).stream()
                    .noneMatch(job -> job.jobId().equals(parentJobId))) {
                Thread.sleep(25);
            }
            if (store.recoverableAfter(100, null).stream().noneMatch(job -> job.jobId().equals(parentJobId))) {
                throw new AssertionError("seeded MM parent lease did not expire for recovery");
            }

            // There are intentionally no processing providers/callbacks in this fresh runtime.
            // Startup must reconcile from PostgreSQL only and cannot redispatch the child.
            runtime = new MediaRuntime(
                    new MediaRuntimeConfig(true, "local", 8093, 1_024, 64, 1_024,
                            Duration.ofSeconds(30), 8, "", "", false, false, root),
                    new LocalMediaRuntimeSupport.FileArtifactStore(root),
                    store,
                    new LocalMediaRuntimeSupport.StreamStore(),
                    null,
                    List.of(),
                    List.of());
            ProcessingJob parent = runtime.job(tenantId, "principal-mm-runtime", parentJobId).orElseThrow();
            ProcessingJob child = store.find(tenantId, childJobId).orElseThrow();
            if (noDispatch) {
                if (parent.status() != JobStatus.FAILED || !"MULTIMODAL_CHILD_FAILED".equals(parent.failureCode())
                        || !"NO_EFFECT_PROVEN".equals(parent.result().get("providerOutcome"))
                        || child.status() != JobStatus.CANCELLED
                        || store.findProcessingAttempt(tenantId, childJobId, 1).isPresent()
                        || store.findProcessingAttempt(tenantId, parentJobId, 1).orElseThrow().finality()
                                != AttemptFinality.NO_EFFECT_PROVEN) {
                    throw new AssertionError("exact no-dispatch did not prove parent non-effect: " + parent.status()
                            + " " + parent.result() + " child=" + child.status());
                }
                write(marker, "PARENT_NO_EFFECT_PROVEN");
                return;
            }
            if (parent.status() != JobStatus.OUTCOME_UNKNOWN) {
                throw new AssertionError("ambiguous child must preserve parent OUTCOME_UNKNOWN; actual="
                        + parent.status());
            }
            if (!parent.requestId().equals(parentRequestId)
                    || !parent.artifactId().equals("artifact-mm-source")
                    || !parent.expectedArtifactVersion().equals("sha256:" + SOURCE_SHA)
                    || !parent.requestFingerprint().equals(JOB_FINGERPRINT)
                    || !TARGET_OPERATION_REF.equals(parent.canonicalTargetOperationRef())
                    || !Long.valueOf(1L).equals(parent.canonicalTargetOperationVersion())) {
                throw new AssertionError("recovered parent source/request binding changed across runtime restart");
            }
            if (!child.requestId().equals(MultimodalOperationSpec.childRequestId(parentRequestId, "vision"))
                    || child.status() != JobStatus.OUTCOME_UNKNOWN
                    || !child.artifactId().equals("artifact-mm-vision")
                    || !child.expectedArtifactVersion().equals("sha256:" + CHILD_SHA)
                    || !child.requestFingerprint().equals(CHILD_FINGERPRINT)) {
                throw new AssertionError("child durable request binding changed across runtime restart");
            }
            var parentAttempt = store.findProcessingAttempt(tenantId, parentJobId, 1).orElseThrow();
            var childAttempt = store.findProcessingAttempt(tenantId, childJobId, 1).orElseThrow();
            if (parentAttempt.finality() != AttemptFinality.UNKNOWN
                    || !parentAttempt.providerReceiptId().isBlank()) {
                throw new AssertionError("parent attempt finality was not preserved as ambiguous");
            }
            if (childAttempt.finality() != AttemptFinality.UNKNOWN
                    || !childAttempt.providerOperationId().equals("fixture-operation-" + childJobId)
                    || !childAttempt.providerReceiptId().equals("fixture-receipt-" + childJobId)
                    || !childAttempt.requestFingerprint().equals(CHILD_FINGERPRINT)) {
                throw new AssertionError("child attempt receipt/finality binding changed across restart");
            }
            if (store.findProcessingAttempt(tenantId, childJobId, 2).isPresent()) {
                throw new AssertionError("runtime recovery created a duplicate child attempt");
            }
            write(marker, "PARENT_OUTCOME_UNKNOWN");
        } finally {
            // Runtime owns the injected store after construction; otherwise close the
            // unattached store if preflight failed before runtime startup.
            if (runtime != null) runtime.close();
            else store.close();
        }
    }

    private static MultimodalOperationSpec spec() {
        return spec("artifact-mm-source", SOURCE_SHA);
    }

    private static MultimodalOperationSpec spec(String sourceArtifactId, String sourceSha) {
        return new MultimodalOperationSpec(
                MultimodalOperationSpec.SPEC_VERSION,
                "media.multimodal.observe.source-grounded",
                TARGET_OPERATION_REF,
                1, sourceArtifactId, "sha256:" + sourceSha, sourceSha,
                List.of(new MultimodalOperationSpec.ChildOperationSpec(
                        "vision", JobType.VISION, "artifact-mm-vision", "sha256:" + CHILD_SHA,
                        CHILD_SHA, "provider-mm-child-fixture", Map.of())),
                new MultimodalOperationSpec.SourceClockBinding(
                        "fixture-clock-evidence", 48_000, 0, "fixture-source-clock", 48_000),
                Map.of("purpose", "multimodal-restart-fixture"));
    }

    private static ProcessingJob running(ProcessingJob accepted) {
        return new ProcessingJob(accepted.jobId(), accepted.requestId(), accepted.tenantId(),
                accepted.principalId(), accepted.artifactId(), accepted.jobType(), accepted.providerId(),
                JobStatus.RUNNING, accepted.createdAt(), Instant.now(), null, Map.of(), "",
                accepted.version() + 1, accepted.expectedArtifactVersion(), accepted.requestFingerprint(),
                accepted.canonicalTargetOperationRef(), accepted.canonicalTargetOperationVersion());
    }

    private static void write(Path marker, String value) throws Exception {
        Files.writeString(marker, value, StandardCharsets.UTF_8);
    }
}
