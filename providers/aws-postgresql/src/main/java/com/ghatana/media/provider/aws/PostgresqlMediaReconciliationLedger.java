package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaAttemptId;
import com.ghatana.media.runtime.MediaJobRequestFingerprint;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptExecutionKind;
import com.ghatana.media.runtime.MediaRuntimeContracts.AttemptFinality;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingAttempt;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Internal T04 persistence. The caller owns current authorization and the transaction. */
final class PostgresqlMediaReconciliationLedger {
    private static final long MAX_WIRE_VERSION = 9_007_199_254_740_991L;
    private static final Set<String> UNKNOWN_REASONS = Set.of(
            "PROVIDER_OUTCOME_UNKNOWN", "RIGHTS_OR_CONSENT_DENIED", "UNAVAILABLE", "UNKNOWN_OUTCOME");

    private PostgresqlMediaReconciliationLedger() { }

    record ClaimRequest(String tenantId, String principalId, String jobId, String requestId,
                        long expectedJobVersion, MediaTranscodeSubmissionSnapshot acceptedSnapshot,
                        ProcessingAttempt recoveredAttempt) {
        ClaimRequest {
            if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}")
                    || expectedJobVersion < 1 || expectedJobVersion >= MAX_WIRE_VERSION) {
                throw new IllegalArgumentException("Invalid reconciliation request identity or job version");
            }
            Objects.requireNonNull(acceptedSnapshot, "acceptedSnapshot");
            Objects.requireNonNull(recoveredAttempt, "recoveredAttempt");
            if (!acceptedSnapshot.tenantId().equals(tenantId) || !acceptedSnapshot.principalId().equals(principalId)
                    || !acceptedSnapshot.jobId().equals(jobId) || requestId.equals(acceptedSnapshot.originalSubmitRequestId())
                    || !recoveredAttempt.tenantId().equals(tenantId) || !recoveredAttempt.jobId().equals(jobId)
                    || !recoveredAttempt.requestId().equals(acceptedSnapshot.originalSubmitRequestId())
                    || recoveredAttempt.executionKind() != AttemptExecutionKind.PROVIDER
                    || (recoveredAttempt.finality() != AttemptFinality.UNKNOWN
                        && recoveredAttempt.finality() != AttemptFinality.SUCCEEDED)
                    || recoveredAttempt.providerOperationId().isBlank() || recoveredAttempt.providerReceiptId().isBlank()) {
                throw new IllegalArgumentException("Reconciliation request does not bind the exact recovered transcode");
            }
        }
    }

    record Claim(String receiptRef, String fenceRef, long fenceEpoch, String requestFingerprint,
                 String acceptedSnapshotRef, String resolvedAttemptId, long expectedJobVersion,
                 long reconcilingJobVersion, String outcome, boolean current, boolean replayed) { }

    record TerminalPackage(String uploadId, MediaArtifactVersionReference artifact, String sha256,
                           String currentRightsDecisionRef) {
        TerminalPackage {
            Objects.requireNonNull(artifact, "artifact");
            if (uploadId == null || uploadId.isBlank() || uploadId.length() > 255
                    || sha256 == null || !sha256.matches("[0-9a-f]{64}")
                    || currentRightsDecisionRef == null || currentRightsDecisionRef.isBlank()
                    || currentRightsDecisionRef.length() > 512) {
                throw new IllegalArgumentException("Exact reconciled package and current rights reference are required");
            }
        }
    }

    record CompletedReceipt(Claim claim, TerminalPackage output, long terminalJobVersion, String packageRegistrationReceiptRef,
                            String outputManifestRef, String outputManifestDigest, String t05TransitionRef,
                            String terminalJobRevisionRef, String terminalReadbackRef) { }

    private record Job(String status, long version, long epoch, String snapshotJson, String providerId, String resultJson) { }

    private record CommandBinding(String snapshotRef, String attemptId, String fingerprint) { }

    static Claim claim(Connection connection, ObjectMapper mapper, ClaimRequest request) throws SQLException {
        Objects.requireNonNull(request, "request");
        requireTransaction(connection);
        Job job = lockJob(connection, request);
        CommandBinding binding = bindCommand(mapper, request, job);
        var accepted = request.acceptedSnapshot();
        var recovered = request.recoveredAttempt();
        String snapshotRef = binding.snapshotRef();
        String attemptId = binding.attemptId();
        String fingerprint = binding.fingerprint();
        Claim previous = findReplay(connection, request, job, binding);
        if (previous != null) {
            lockExactAttempt(connection, request, job.providerId(), attemptId,
                    "COMPLETED".equals(job.status()) ? AttemptFinality.SUCCEEDED : AttemptFinality.UNKNOWN);
            return previous;
        }

        if (!"OUTCOME_UNKNOWN".equals(job.status()) || job.version() != request.expectedJobVersion()) {
            throw new IllegalStateException("Reconciliation job version is stale or not OUTCOME_UNKNOWN");
        }
        requireSupersedable(connection, request, job.epoch());
        lockExactAttempt(connection, request, job.providerId(), attemptId, AttemptFinality.UNKNOWN);
        long epoch = Math.incrementExact(job.epoch());
        long version = Math.incrementExact(job.version());
        String identity = UUID.randomUUID().toString();
        String fenceRef = "media-job-reconciliation-fence:v1:" + identity;
        String receiptRef = "media-job-reconciliation-receipt:v1:" + identity;
        long now = databaseTime(connection);
        try (var update = connection.prepareStatement("""
                UPDATE media_processing_jobs
                   SET version=?, reconciliation_fence_epoch=?
                 WHERE tenant_id=? AND principal_id=? AND job_id=? AND status='OUTCOME_UNKNOWN'
                   AND version=? AND reconciliation_fence_epoch=?
                """)) {
            update.setLong(1, version);
            update.setLong(2, epoch);
            update.setString(3, request.tenantId());
            update.setString(4, request.principalId());
            update.setString(5, request.jobId());
            update.setLong(6, job.version());
            update.setLong(7, job.epoch());
            if (update.executeUpdate() != 1) throw new IllegalStateException("Reconciliation job changed before claim");
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO media_job_reconciliation_ledger
                    (tenant_id, principal_id, job_id, reconciliation_request_id, reconciliation_request_fingerprint,
                     expected_job_version, accepted_request_snapshot_ref, original_submit_request_id,
                     original_submission_fingerprint, resolved_attempt_id, attempt_number, reconciliation_fence_ref,
                     fence_epoch, reconciling_job_revision_ref, reconciliation_receipt_ref, outcome,
                     provider_receipt_ref, t04_transition_ref, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECONCILING', ?, ?, ?, ?)
                """)) {
            insert.setString(1, request.tenantId());
            insert.setString(2, request.principalId());
            insert.setString(3, request.jobId());
            insert.setString(4, request.requestId());
            insert.setString(5, fingerprint);
            insert.setLong(6, request.expectedJobVersion());
            insert.setString(7, snapshotRef);
            insert.setString(8, accepted.originalSubmitRequestId());
            insert.setString(9, accepted.originalSubmissionFingerprint());
            insert.setString(10, attemptId);
            insert.setInt(11, recovered.attemptNumber());
            insert.setString(12, fenceRef);
            insert.setLong(13, epoch);
            insert.setString(14, "media-job-revision:v1:" + request.jobId() + ":" + version);
            insert.setString(15, receiptRef);
            insert.setString(16, recovered.providerReceiptId());
            insert.setString(17, "media-job/T04:" + identity);
            insert.setLong(18, now);
            insert.setLong(19, now);
            insert.executeUpdate();
        }
        return new Claim(receiptRef, fenceRef, epoch, fingerprint, snapshotRef, attemptId,
                request.expectedJobVersion(), version, "RECONCILING", true, false);
    }

    static Claim recordUnknown(Connection connection, ObjectMapper mapper, ClaimRequest request, Claim claim,
                               String reasonCode) throws SQLException {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(claim, "claim");
        requireTransaction(connection);
        if (reasonCode == null || !UNKNOWN_REASONS.contains(reasonCode)) {
            throw new IllegalArgumentException("Invalid reconciliation UNKNOWN reason");
        }

        Job job = lockJob(connection, request);
        CommandBinding binding = bindCommand(mapper, request, job);
        Claim persisted = findReplay(connection, request, job, binding);
        if (persisted == null || !persisted.current() || !sameClaim(persisted, claim)
                || !Set.of("RECONCILING", "UNKNOWN_OUTCOME").contains(persisted.outcome())) {
            throw new IllegalStateException("Exact reconciliation claim is no longer current");
        }
        lockExactAttempt(connection, request, job.providerId(), binding.attemptId(), AttemptFinality.UNKNOWN);

        long now = databaseTime(connection);
        try (var update = connection.prepareStatement("""
                UPDATE media_job_reconciliation_ledger
                   SET outcome='UNKNOWN_OUTCOME', updated_at=GREATEST(updated_at,?)
                 WHERE tenant_id=? AND principal_id=? AND job_id=? AND reconciliation_request_id=?
                   AND reconciliation_fence_ref=? AND fence_epoch=? AND outcome IN ('RECONCILING','UNKNOWN_OUTCOME')
                """)) {
            update.setLong(1, now);
            update.setString(2, request.tenantId());
            update.setString(3, request.principalId());
            update.setString(4, request.jobId());
            update.setString(5, request.requestId());
            update.setString(6, persisted.fenceRef());
            update.setLong(7, persisted.fenceEpoch());
            if (update.executeUpdate() != 1) throw new IllegalStateException("Reconciliation claim changed");
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO media_job_reconciliation_observations
                    (tenant_id, principal_id, job_id, reconciliation_request_id, observation_sequence,
                     observation_json, observed_at)
                SELECT ?, ?, ?, ?, COALESCE(MAX(observation_sequence),0)+1, ?, ?
                  FROM media_job_reconciliation_observations
                 WHERE tenant_id=? AND principal_id=? AND job_id=? AND reconciliation_request_id=?
                """)) {
            insert.setString(1, request.tenantId());
            insert.setString(2, request.principalId());
            insert.setString(3, request.jobId());
            insert.setString(4, request.requestId());
            insert.setString(5, mapper.writeValueAsString(Map.of("outcome", "UNKNOWN_OUTCOME", "reasonCode", reasonCode)));
            insert.setLong(6, now);
            insert.setString(7, request.tenantId());
            insert.setString(8, request.principalId());
            insert.setString(9, request.jobId());
            insert.setString(10, request.requestId());
            if (insert.executeUpdate() != 1) throw new IllegalStateException("Reconciliation observation was not recorded");
        }
        return new Claim(persisted.receiptRef(), persisted.fenceRef(), persisted.fenceEpoch(), persisted.requestFingerprint(),
                persisted.acceptedSnapshotRef(), persisted.resolvedAttemptId(), persisted.expectedJobVersion(),
                persisted.reconcilingJobVersion(), "UNKNOWN_OUTCOME", true, false);
    }

    /** Read-only lost-ack recovery for the same owner-authorized reconciliation command. */
    static Optional<CompletedReceipt> readCompleted(Connection connection, ObjectMapper mapper, ClaimRequest request)
            throws SQLException {
        requireTransaction(connection);
        Job job = lockJob(connection, request);
        CommandBinding binding = bindCommand(mapper, request, job);
        Claim persisted = findReplay(connection, request, job, binding);
        if (persisted == null || !"COMPLETED".equals(persisted.outcome())) return Optional.empty();

        TerminalPackage output;
        try (var query = connection.prepareStatement("""
                SELECT u.upload_id, o.artifact_id, o.artifact_version_id, o.artifact_sha256,
                       r.current_rights_decision_ref
                FROM media_job_reconciliation_ledger r
                JOIN media_processing_attempt_outputs o ON o.tenant_id=r.tenant_id AND o.job_id=r.job_id
                    AND o.attempt_number=r.attempt_number
                JOIN media_upload_sessions u ON u.tenant_id=r.tenant_id AND u.principal_id=r.principal_id
                    AND u.artifact_id=o.artifact_id AND u.delivery_package_registration=true
                WHERE r.tenant_id=? AND r.principal_id=? AND r.job_id=? AND r.reconciliation_request_id=?
                    AND u.idempotency_key=?
                """)) {
            query.setString(1, request.tenantId());
            query.setString(2, request.principalId());
            query.setString(3, request.jobId());
            query.setString(4, request.requestId());
            query.setString(5, "reconciliation-output:" + binding.attemptId().substring("media-attempt-v1:".length()));
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("Completed reconciliation package cannot be recovered");
                output = new TerminalPackage(row.getString("upload_id"),
                        new MediaArtifactVersionReference(row.getString("artifact_id"), row.getString("artifact_version_id")),
                        row.getString("artifact_sha256"), row.getString("current_rights_decision_ref"));
                if (row.next()) throw new IllegalStateException("Completed reconciliation has ambiguous package bindings");
            }
        }
        return Optional.of(verifyCompleted(connection, mapper, request, job, binding, persisted, persisted, output, false));
    }

    /** Read-only same-command T04 readback; unresolved receipts never include a package output. */
    static Optional<Claim> readCurrent(Connection connection, ObjectMapper mapper, ClaimRequest request)
            throws SQLException {
        requireTransaction(connection);
        Job job = lockJob(connection, request);
        CommandBinding binding = bindCommand(mapper, request, job);
        Claim persisted = findReplay(connection, request, job, binding);
        if (persisted == null || !persisted.current() || "COMPLETED".equals(persisted.outcome())) {
            return Optional.empty();
        }
        return Optional.of(persisted);
    }

    static CompletedReceipt recordCompleted(Connection connection, ObjectMapper mapper, ClaimRequest request, Claim claim,
                                            TerminalPackage output) throws SQLException {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(output, "output");
        requireTransaction(connection);

        Job job = lockJob(connection, request);
        CommandBinding binding = bindCommand(mapper, request, job);
        Claim persisted = findReplay(connection, request, job, binding);
        return verifyCompleted(connection, mapper, request, job, binding, persisted, claim, output, true);
    }

    private static CompletedReceipt verifyCompleted(Connection connection, ObjectMapper mapper, ClaimRequest request,
            Job job, CommandBinding binding, Claim persisted, Claim claim, TerminalPackage output, boolean allowWrite)
            throws SQLException {
        if (persisted == null || !sameClaim(persisted, claim) || persisted.fenceEpoch() != job.epoch()
                || !"COMPLETED".equals(job.status()) || job.version() != Math.incrementExact(claim.reconcilingJobVersion())
                || job.version() > MAX_WIRE_VERSION
                || !("COMPLETED".equals(persisted.outcome()) || allowWrite
                        && Set.of("RECONCILING", "UNKNOWN_OUTCOME").contains(persisted.outcome()))) {
            throw new IllegalStateException("Exact T05 terminal job is not bound to the reconciliation claim");
        }

        lockExactAttempt(connection, request, job.providerId(), binding.attemptId(), AttemptFinality.SUCCEEDED);
        verifyTerminalPackage(connection, mapper, request, job, binding.attemptId(), output);
        String packageReceipt = "media-transcode-package-registration:v1:" + output.uploadId();
        String manifestDigest = "sha256:" + sha256(MediaJobRequestFingerprint.canonicalJson(List.of(Map.of(
                "artifactVersionRef", output.artifact().canonicalRef(), "sha256", output.sha256()))));
        String manifestRef = "media-transcode-output-manifest:v1:" + manifestDigest.substring("sha256:".length());
        String t05Ref = "media-job/T05:" + persisted.fenceRef();
        String terminalRevision = "media-job-revision:v1:" + request.jobId() + ":" + job.version();
        String readbackRef = "media-job-terminal-readback:v1:" + sha256(MediaJobRequestFingerprint.canonicalJson(Map.of(
                "tenantId", request.tenantId(), "principalId", request.principalId(), "jobRevisionRef", terminalRevision,
                "attemptId", binding.attemptId(), "providerReceiptRef", request.recoveredAttempt().providerReceiptId(),
                "packageReceiptRef", packageReceipt, "outputManifestDigest", manifestDigest,
                "reconciliationFenceRef", persisted.fenceRef())));

        if (!"COMPLETED".equals(persisted.outcome())) {
            long now = databaseTime(connection);
            try (var update = connection.prepareStatement("""
                    UPDATE media_job_reconciliation_ledger SET outcome='COMPLETED', current_rights_decision_ref=?,
                        package_registration_receipt_ref=?, output_manifest_ref=?, output_manifest_digest=?,
                        t05_transition_ref=?, terminal_job_revision_ref=?, terminal_readback_ref=?, updated_at=GREATEST(updated_at,?)
                    WHERE tenant_id=? AND principal_id=? AND job_id=? AND reconciliation_request_id=?
                        AND reconciliation_fence_ref=? AND fence_epoch=? AND outcome IN ('RECONCILING','UNKNOWN_OUTCOME')
                    """)) {
                update.setString(1, output.currentRightsDecisionRef());
                update.setString(2, packageReceipt);
                update.setString(3, manifestRef);
                update.setString(4, manifestDigest);
                update.setString(5, t05Ref);
                update.setString(6, terminalRevision);
                update.setString(7, readbackRef);
                update.setLong(8, now);
                update.setString(9, request.tenantId());
                update.setString(10, request.principalId());
                update.setString(11, request.jobId());
                update.setString(12, request.requestId());
                update.setString(13, persisted.fenceRef());
                update.setLong(14, persisted.fenceEpoch());
                if (update.executeUpdate() != 1) throw new IllegalStateException("Reconciliation receipt changed before T05");
            }
        }
        Claim completed = findReplay(connection, request, job, binding);
        if (completed == null || !sameClaim(persisted, completed) || !"COMPLETED".equals(completed.outcome())) {
            throw new IllegalStateException("Completed reconciliation receipt is unavailable for exact readback");
        }
        verifyTerminalReceipt(connection, request, completed, output.currentRightsDecisionRef(), packageReceipt,
                manifestRef, manifestDigest, t05Ref, terminalRevision, readbackRef);
        return new CompletedReceipt(completed, output, job.version(), packageReceipt, manifestRef, manifestDigest,
                t05Ref, terminalRevision, readbackRef);
    }

    private static void verifyTerminalPackage(Connection connection, ObjectMapper mapper, ClaimRequest request,
                                              Job job, String attemptId, TerminalPackage output) throws SQLException {
        String canonicalRef = output.artifact().canonicalRef();
        var result = mapper.readTree(job.resultJson());
        var expectedTypedResult = mapper.valueToTree(Map.of(
                "operationRef", "media.deliver.transcode", "artifactType", "DELIVERY_PACKAGE",
                "result", Map.of("kind", "DELIVERY_PACKAGE", "artifactVersionRef", canonicalRef)));
        if (!result.path("outputVersionRefs").equals(mapper.valueToTree(List.of(canonicalRef)))
                || !result.path("transcodeResult").equals(expectedTypedResult)) {
            throw new IllegalStateException("Terminal transcode result does not identify the exact delivery package");
        }

        try (var query = connection.prepareStatement("""
                SELECT a.outputs_recorded, o.artifact_id, o.artifact_version_id, o.artifact_sha256
                FROM media_processing_attempts a
                LEFT JOIN media_processing_attempt_outputs o
                  ON o.tenant_id=a.tenant_id AND o.job_id=a.job_id AND o.attempt_number=a.attempt_number
                WHERE a.tenant_id=? AND a.job_id=? AND a.attempt_number=?
                """)) {
            query.setString(1, request.tenantId());
            query.setString(2, request.jobId());
            query.setInt(3, request.recoveredAttempt().attemptNumber());
            try (var row = query.executeQuery()) {
                if (!row.next() || !row.getBoolean("outputs_recorded")
                        || !output.artifact().artifactId().equals(row.getString("artifact_id"))
                        || !output.artifact().versionId().equals(row.getString("artifact_version_id"))
                        || !output.sha256().equals(row.getString("artifact_sha256")) || row.next()) {
                    throw new IllegalStateException("Terminal transcode attempt lacks the exact complete output manifest");
                }
            }
        }
        try (var query = connection.prepareStatement("""
                SELECT a.artifact_id FROM media_upload_sessions u JOIN media_artifacts a
                  ON a.tenant_id=u.tenant_id AND a.artifact_id=u.artifact_id AND a.principal_id=u.principal_id
                WHERE u.tenant_id=? AND u.principal_id=? AND u.upload_id=? AND u.status='COMPLETED'
                  AND u.delivery_package_registration=true AND u.idempotency_key=?
                  AND a.artifact_id=? AND a.version_id=? AND a.sha256=? AND a.scan_status='CLEAN'
                  AND a.registration_scope=u.upload_id AND u.expected_sha256=a.sha256
                  AND u.expected_size_bytes=a.size_bytes AND u.content_type=a.content_type
                FOR UPDATE OF u,a
                """)) {
            query.setString(1, request.tenantId());
            query.setString(2, request.principalId());
            query.setString(3, output.uploadId());
            query.setString(4, "reconciliation-output:" + attemptId.substring("media-attempt-v1:".length()));
            query.setString(5, output.artifact().artifactId());
            query.setString(6, output.artifact().versionId());
            query.setString(7, output.sha256());
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("Exact delivery package registration is unavailable");
            }
        }
    }

    private static void verifyTerminalReceipt(Connection connection, ClaimRequest request, Claim completed, String rightsRef,
                                              String packageRef, String manifestRef, String manifestDigest,
                                              String transitionRef, String terminalRevision, String readbackRef)
            throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT current_rights_decision_ref, package_registration_receipt_ref, output_manifest_ref,
                       output_manifest_digest, t05_transition_ref, terminal_job_revision_ref, terminal_readback_ref
                FROM media_job_reconciliation_ledger
                WHERE tenant_id=? AND principal_id=? AND job_id=? AND reconciliation_request_id=?
                      AND reconciliation_fence_ref=? AND fence_epoch=? AND outcome='COMPLETED'
                """)) {
            query.setString(1, request.tenantId());
            query.setString(2, request.principalId());
            query.setString(3, request.jobId());
            query.setString(4, request.requestId());
            query.setString(5, completed.fenceRef());
            query.setLong(6, completed.fenceEpoch());
            try (var row = query.executeQuery()) {
                if (!row.next() || !rightsRef.equals(row.getString(1)) || !packageRef.equals(row.getString(2))
                        || !manifestRef.equals(row.getString(3)) || !manifestDigest.equals(row.getString(4))
                        || !transitionRef.equals(row.getString(5)) || !terminalRevision.equals(row.getString(6))
                        || !readbackRef.equals(row.getString(7))) {
                    throw new IllegalStateException("Completed reconciliation receipt differs from exact terminal readback");
                }
            }
        }
    }

    private static boolean sameClaim(Claim persisted, Claim supplied) {
        return persisted.receiptRef().equals(supplied.receiptRef())
                && persisted.fenceRef().equals(supplied.fenceRef()) && persisted.fenceEpoch() == supplied.fenceEpoch()
                && persisted.requestFingerprint().equals(supplied.requestFingerprint())
                && persisted.acceptedSnapshotRef().equals(supplied.acceptedSnapshotRef())
                && persisted.resolvedAttemptId().equals(supplied.resolvedAttemptId())
                && persisted.expectedJobVersion() == supplied.expectedJobVersion()
                && persisted.reconcilingJobVersion() == supplied.reconcilingJobVersion();
    }

    private static void requireTransaction(Connection connection) throws SQLException {
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("Reconciliation requires a caller-owned transaction");
        }
    }

    private static CommandBinding bindCommand(ObjectMapper mapper, ClaimRequest request, Job job) {
        var accepted = request.acceptedSnapshot();
        String snapshotRef = snapshotRef(mapper, job.snapshotJson(), accepted);
        String attemptId = MediaAttemptId.fromPersistedKey(
                request.tenantId(), request.jobId(), request.recoveredAttempt().attemptNumber());
        String fingerprint = MediaJobRequestFingerprint.computeReconciliation(
                request.tenantId(), request.principalId(), request.jobId(), request.requestId(),
                request.expectedJobVersion(), snapshotRef, accepted.originalSubmitRequestId(),
                accepted.originalSubmissionFingerprint(), attemptId);
        return new CommandBinding(snapshotRef, attemptId, fingerprint);
    }

    private static Job lockJob(Connection connection, ClaimRequest request) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT status, version, reconciliation_fence_epoch, transcode_submission_snapshot, provider_id, result_json
                  FROM media_processing_jobs
                 WHERE tenant_id=? AND principal_id=? AND job_id=? AND request_id=? AND request_fingerprint=?
                   AND job_type='TRANSCODE' AND canonical_target_operation_ref=? AND canonical_target_operation_version=?
                 FOR UPDATE
                """)) {
            var accepted = request.acceptedSnapshot();
            query.setString(1, request.tenantId());
            query.setString(2, request.principalId());
            query.setString(3, request.jobId());
            query.setString(4, accepted.originalSubmitRequestId());
            query.setString(5, accepted.originalSubmissionFingerprint());
            query.setString(6, accepted.targetOperationRef());
            query.setLong(7, accepted.targetOperationVersion());
            try (var row = query.executeQuery()) {
                if (!row.next() || row.getString(4) == null) {
                    throw new IllegalStateException("Exact accepted transcode job is unavailable");
                }
                return new Job(row.getString(1), row.getLong(2), row.getLong(3), row.getString(4), row.getString(5),
                        row.getString(6));
            }
        }
    }

    private static String snapshotRef(ObjectMapper mapper, String json, MediaTranscodeSubmissionSnapshot expected) {
        if (!expected.equals(mapper.readValue(json, MediaTranscodeSubmissionSnapshot.class))) {
            throw new IllegalStateException("Exact accepted transcode snapshot changed");
        }
        String canonical = MediaJobRequestFingerprint.canonicalJson(mapper.readValue(json, Object.class));
        return "media-transcode-submission-snapshot:v1:" + sha256(canonical);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static Claim findReplay(Connection connection, ClaimRequest request, Job job, CommandBinding binding)
            throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT reconciliation_receipt_ref, reconciliation_fence_ref, fence_epoch,
                       reconciliation_request_fingerprint, provider_receipt_ref, expected_job_version,
                       accepted_request_snapshot_ref, resolved_attempt_id, outcome
                  FROM media_job_reconciliation_ledger
                 WHERE tenant_id=? AND principal_id=? AND job_id=? AND reconciliation_request_id=?
                """)) {
            query.setString(1, request.tenantId());
            query.setString(2, request.principalId());
            query.setString(3, request.jobId());
            query.setString(4, request.requestId());
            try (var row = query.executeQuery()) {
                if (!row.next()) return null;
                long expected = row.getLong("expected_job_version");
                if (!binding.fingerprint().equals(row.getString("reconciliation_request_fingerprint"))
                        || !binding.snapshotRef().equals(row.getString("accepted_request_snapshot_ref"))
                        || !binding.attemptId().equals(row.getString("resolved_attempt_id"))
                        || !request.recoveredAttempt().providerReceiptId().equals(row.getString("provider_receipt_ref"))
                        || expected != request.expectedJobVersion()) {
                    throw new IllegalStateException("Reconciliation request identity was reused with a different binding");
                }
                long epoch = row.getLong("fence_epoch");
                String outcome = row.getString("outcome");
                long reconcilingVersion = Math.incrementExact(expected);
                boolean current = epoch == job.epoch() && job.version() == reconcilingVersion
                        && "OUTCOME_UNKNOWN".equals(job.status())
                        && ("RECONCILING".equals(outcome) || "UNKNOWN_OUTCOME".equals(outcome));
                return new Claim(row.getString("reconciliation_receipt_ref"), row.getString("reconciliation_fence_ref"),
                        epoch, binding.fingerprint(), binding.snapshotRef(), binding.attemptId(), expected,
                        reconcilingVersion, outcome, current, true);
            }
        }
    }

    private static void requireSupersedable(Connection connection, ClaimRequest request, long epoch) throws SQLException {
        if (epoch == 0) return;
        try (var query = connection.prepareStatement("""
                SELECT outcome FROM media_job_reconciliation_ledger
                 WHERE tenant_id=? AND principal_id=? AND job_id=? AND fence_epoch=?
                """)) {
            query.setString(1, request.tenantId());
            query.setString(2, request.principalId());
            query.setString(3, request.jobId());
            query.setLong(4, epoch);
            try (var row = query.executeQuery()) {
                if (!row.next() || !"UNKNOWN_OUTCOME".equals(row.getString(1))) {
                    throw new IllegalStateException("Current reconciliation cannot be superseded");
                }
            }
        }
    }

    private static void lockExactAttempt(Connection connection, ClaimRequest request, String providerId,
                                         String attemptId, AttemptFinality requiredFinality) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT attempt_number, request_id, provider_id, request_fingerprint, fencing_token,
                       state, provider_operation_id, provider_receipt_id, execution_kind,
                       transcode_effect_started ->> 'attemptId' AS effect_attempt_id,
                       transcode_effect_started ->> 'fencingToken' AS effect_fencing_token,
                       transcode_effect_started ->> 'providerRef' AS effect_provider_ref,
                       transcode_effect_started ->> 'requestFingerprint' AS effect_request_fingerprint
                  FROM media_processing_attempts WHERE tenant_id=? AND job_id=? FOR UPDATE
                """)) {
            query.setString(1, request.tenantId());
            query.setString(2, request.jobId());
            try (var row = query.executeQuery()) {
                if (!row.next() || !matchesRecoveredAttempt(row, request, providerId, attemptId, requiredFinality)
                        || row.next()) {
                    throw new IllegalStateException("Exact recovered post-effect transcode attempt is unavailable");
                }
            }
        }
    }

    private static boolean matchesRecoveredAttempt(ResultSet row, ClaimRequest request, String providerId,
                                                   String attemptId, AttemptFinality requiredFinality) throws SQLException {
        ProcessingAttempt expected = request.recoveredAttempt();
        return row.getInt("attempt_number") == expected.attemptNumber()
                && expected.requestId().equals(row.getString("request_id"))
                && expected.providerId().equals(providerId) && expected.providerId().equals(row.getString("provider_id"))
                && expected.requestFingerprint().equals(row.getString("request_fingerprint"))
                && row.getLong("fencing_token") == expected.fencingToken()
                && (requiredFinality != AttemptFinality.UNKNOWN || expected.finality() == AttemptFinality.UNKNOWN)
                && (requiredFinality == AttemptFinality.UNKNOWN ? "OUTCOME_UNKNOWN" : "SUCCEEDED")
                        .equals(row.getString("state"))
                && expected.providerOperationId().equals(row.getString("provider_operation_id"))
                && expected.providerReceiptId().equals(row.getString("provider_receipt_id"))
                && "PROVIDER".equals(row.getString("execution_kind"))
                && attemptId.equals(row.getString("effect_attempt_id"))
                && Long.toString(expected.fencingToken()).equals(row.getString("effect_fencing_token"))
                && expected.providerId().equals(row.getString("effect_provider_ref"))
                && request.acceptedSnapshot().originalSubmissionFingerprint()
                        .equals(row.getString("effect_request_fingerprint"));
    }

    private static long databaseTime(Connection connection) throws SQLException {
        try (var query = connection.prepareStatement("SELECT clock_timestamp()"); var row = query.executeQuery()) {
            if (!row.next()) throw new SQLException("Database did not return reconciliation claim time");
            return row.getTimestamp(1).toInstant().toEpochMilli();
        }
    }
}
