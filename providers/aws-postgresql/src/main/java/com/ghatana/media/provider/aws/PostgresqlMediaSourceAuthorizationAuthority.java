package com.ghatana.media.provider.aws;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactVersion;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaRuntimeContracts.RenderSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRecorderRenderContracts.SourceRightsDecisionRef;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationOrigin;
import com.ghatana.media.runtime.MediaRightsConsentContracts.AttestationRecord;
import com.ghatana.media.runtime.MediaRightsConsentContracts.Scope;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRightsConsentAuthority;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceAuthorizationMetrics;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.SourceRecord;
import com.ghatana.media.runtime.internal.MediaPolicyEngineAware;
import com.ghatana.security.identity.PrincipalIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Canonical Media source-authorization authority over durable PostgreSQL source records plus the
 * current Shared {@link PolicyEngine}.
 *
 * <p>{@code resolve} reads the authenticated source-owner record for the exact immutable artifact
 * version, checks operation/purpose/region/retention scope and current revocation, then evaluates
 * a verified Shared policy request and durably records the issued decision. {@code revalidate}
 * re-reads the source record, the issued decision, and a fresh policy evaluation; any revocation,
 * epoch advance, expiry, or policy change fails closed. No caller-supplied flag, environment
 * variable, or provenance template can produce {@code ALLOWED} without a registered record and an
 * authoritative Shared ALLOW.
 *
 * @doc.type class
 * @doc.purpose Resolve and revalidate source-version-bound Media processing authorization
 * @doc.layer provider
 * @doc.pattern Provider, PolicyConsumer
 */
public final class PostgresqlMediaSourceAuthorizationAuthority
        implements MediaSourceAuthorizationContracts.Authority, MediaPolicyEngineAware, MediaSourceAuthorizationMetrics {
    private static final Logger audit = LoggerFactory.getLogger("media.auditTrail");
    private static final String AUTHORITY_ID = "postgresql-media-source-authorization";
    private static final Duration POLICY_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MAX_DECISION_TTL = Duration.ofMinutes(30);

    private final MediaAwsPostgresqlRuntimeState state;
    private final AtomicReference<PolicyBinding> policyBinding = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<Observer> observers = new CopyOnWriteArrayList<>();

    @Override public Binding bind(Observer observer) {
        Objects.requireNonNull(observer, "observer");
        if (closed.get()) return () -> { };
        observers.add(observer);
        if (closed.get()) observers.remove(observer);
        return () -> observers.remove(observer);
    }

    private void elapsed(Stage stage, long started) {
        long nanos = System.nanoTime() - started;
        for (Observer observer : observers) {
            try { observer.elapsed(stage, nanos); } catch (RuntimeException ignored) { }
        }
    }

    private <T> T measure(Stage stage, Supplier<T> operation) {
        long started = System.nanoTime();
        try { return operation.get(); } finally { elapsed(stage, started); }
    }

    /** ServiceLoader fallback; runtime composition must inject its managed Shared PolicyEngine. */
    public PostgresqlMediaSourceAuthorizationAuthority() {
        this(MediaAwsPostgresqlRuntimeState.acquire(), null, null);
    }

    /** Legacy constructor retained for source compatibility; it cannot authorize without runtime binding. */
    public PostgresqlMediaSourceAuthorizationAuthority(PolicyEngine policyEngine) {
        this(MediaAwsPostgresqlRuntimeState.acquire(), null, null);
    }

    /** Creates an authority pinned to the exact current consumer-owned policy snapshot. */
    public PostgresqlMediaSourceAuthorizationAuthority(PolicyEngine policyEngine, String policyVersion) {
        this(MediaAwsPostgresqlRuntimeState.acquire(), null, null);
        try {
            configurePolicyEngine(policyEngine, policyVersion);
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    PostgresqlMediaSourceAuthorizationAuthority(
            MediaAwsPostgresqlRuntimeState state, PolicyEngine policyEngine) {
        this(state, policyEngine, null);
    }

    PostgresqlMediaSourceAuthorizationAuthority(
            MediaAwsPostgresqlRuntimeState state, PolicyEngine policyEngine, String policyVersion) {
        this.state = state;
        if (policyEngine != null) {
            policyBinding.set(new PolicyBinding(policyEngine, policyVersion));
        }
    }

    @Override
    public void configurePolicyEngine(PolicyEngine engine, String policyVersion) {
        Objects.requireNonNull(engine, "engine");
        if (policyVersion == null || policyVersion.isBlank()) {
            throw new IllegalArgumentException("exact policyVersion is required");
        }
        if (!engine.isOpen()) throw new IllegalStateException("Shared policy engine must be open before injection");
        if (!policyBinding.compareAndSet(null, new PolicyBinding(engine, policyVersion))) {
            throw new IllegalStateException("Shared policy engine configuration is one-shot");
        }
    }

    @Override public String authorityId() { return AUTHORITY_ID; }

    @Override
    public MediaSourceAuthorizationContracts.Decision resolve(
            MediaSourceAuthorizationContracts.Request request,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated(authenticated, request)) {
            return decision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        try {
            SourceRecord record;
            long readStarted = System.nanoTime();
            // Reuse one autocommit checkout for the initial reads. Release it before invoking
            // Shared policy; issuance independently locks and rechecks the source and consent.
            try (Connection connection = state.connection()) {
                record = readRecord(connection, request.tenantId(), request.artifactId(),
                        request.sourceVersionId(), false);
                if (record == null) return decision(MediaSourceAuthorizationContracts.Status.DENIED);
                MediaSourceAuthorizationContracts.Status scope = scopeStatus(record, request, Instant.now());
                if (scope != MediaSourceAuthorizationContracts.Status.ALLOWED) return decision(scope);
                MediaSourceAuthorizationContracts.Status consent = currentConsentStatus(
                        connection, record, request, Instant.now(), false);
                if (consent != MediaSourceAuthorizationContracts.Status.ALLOWED) return decision(consent);
            } catch (SQLException failure) {
                throw new IllegalStateException("Media source record read is unavailable", failure);
            } finally {
                elapsed(Stage.SOURCE_READ, readStarted);
            }

            PolicyCheck sourceCheck = evaluateAndRequireAllow(
                    request, record, authenticated, PolicyTarget.SOURCE_ARTIFACT);
            if (sourceCheck.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return decision(sourceCheck.status());
            }
            PolicyDecisionRecord sourcePolicy = sourceCheck.decision();
            PolicyDecisionRecord projectPolicy = null;
            if (request.useMode() != MediaSourceAuthorizationContracts.UseMode.PROCESSING) {
                PolicyCheck projectCheck = evaluateAndRequireAllow(
                        request, record, authenticated, PolicyTarget.PROJECT);
                if (projectCheck.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                    return decision(projectCheck.status());
                }
                projectPolicy = projectCheck.decision();
                if (!sourcePolicy.policyVersion().equals(projectPolicy.policyVersion())) {
                    return decision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
                }
            }
            PolicyDecisionRecord finalProjectPolicy = projectPolicy;
            return measure(Stage.ISSUE, () -> issue(request, record, sourcePolicy, finalProjectPolicy));
        } catch (IllegalStateException unavailable) {
            return decision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    @Override
    public MediaSourceAuthorizationContracts.Decision revalidate(
            MediaSourceAuthorizationContracts.Request request,
            MediaSourceAuthorizationContracts.Evidence expectedEvidence,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        ensureOpen();
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(expectedEvidence, "expectedEvidence");
        Objects.requireNonNull(authenticated, "authenticated");
        if (!authenticated(authenticated, request)) {
            return decision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        try {
            var initial = measure(Stage.EVIDENCE_READ, () -> readCurrentEvidence(request, expectedEvidence));
            if (initial.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return decision(initial.status());
            }
            PolicyCheck sourceCheck = evaluateAndRequireAllow(
                    request, initial.source(), authenticated, PolicyTarget.SOURCE_ARTIFACT);
            if (sourceCheck.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return decision(sourceCheck.status());
            }
            PolicyDecisionRecord sourcePolicy = sourceCheck.decision();
            if (!expectedEvidence.policyVersion().equals(sourcePolicy.policyVersion())) {
                return decision(MediaSourceAuthorizationContracts.Status.STALE);
            }
            PolicyDecisionRecord projectPolicy = null;
            if (request.useMode() != MediaSourceAuthorizationContracts.UseMode.PROCESSING) {
                PolicyCheck projectCheck = evaluateAndRequireAllow(
                        request, initial.source(), authenticated, PolicyTarget.PROJECT);
                if (projectCheck.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                    return decision(projectCheck.status());
                }
                projectPolicy = projectCheck.decision();
                if (!sourcePolicy.policyVersion().equals(projectPolicy.policyVersion())) {
                    return decision(MediaSourceAuthorizationContracts.Status.STALE);
                }
            }
            // Shared evaluation can take time. A durable revocation or expiry observed while it
            // was in flight takes precedence over that evaluation's ALLOW.
            var current = measure(Stage.EVIDENCE_READ, () -> readCurrentEvidence(request, expectedEvidence));
            if (current.status() != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return decision(current.status());
            }
            if (!initial.source().equals(current.source())) {
                return decision(MediaSourceAuthorizationContracts.Status.STALE);
            }
            return new MediaSourceAuthorizationContracts.Decision(
                    MediaSourceAuthorizationContracts.Status.ALLOWED,
                    canonicalEvidence(request, current.source(), current.decision()));
        } catch (IllegalStateException unavailable) {
            return decision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    /** Holds this provider's source and issued decision locks through the caller's recorder publication commit. */
    static Instant lockRecorderSourceEpoch(
            Connection connection, String principalId, SourceRightsDecisionRef evidence) throws SQLException {
        if (!AUTHORITY_ID.equals(evidence.authorityId())) return Instant.MAX;

        if (!evidence.verifiedAt().equals(Instant.ofEpochMilli(evidence.verifiedAt().toEpochMilli()))
                || !evidence.expiresAt().equals(Instant.ofEpochMilli(evidence.expiresAt().toEpochMilli()))) {
            throw new IllegalStateException("recorder source decision timestamps differ from provider precision");
        }

        var exact = evidence.exactSourceArtifactVersionRef();
        long sourceExpiry;
        String owner;
        // Source revocation locks the source row before updating its issued decision rows.
        try (PreparedStatement readSource = connection.prepareStatement("""
                SELECT source.source_owner_id,source.expires_at
                  FROM media_source_records source
                  JOIN media_artifacts artifact
                    ON artifact.tenant_id=source.tenant_id AND artifact.artifact_id=source.artifact_id
                   AND artifact.version_id=source.source_version AND artifact.sha256=source.source_sha256
                 WHERE source.tenant_id=? AND source.artifact_id=? AND source.source_version=?
                   AND source.principal_id=? AND source.revocation_epoch=? AND source.revoked_at IS NULL
                   AND artifact.principal_id=source.principal_id
                 FOR UPDATE OF source
                """)) {
            readSource.setString(1, exact.tenantId());
            readSource.setString(2, exact.artifactId());
            readSource.setString(3, exact.versionId());
            readSource.setString(4, principalId);
            readSource.setLong(5, evidence.revocationEpoch());
            try (ResultSet row = readSource.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("recorder source epoch is absent or no longer current");
                owner = row.getString(1);
                sourceExpiry = row.getLong(2);
            }
        }
        try (PreparedStatement readDecision = connection.prepareStatement("""
                SELECT decision_id
                  FROM media_source_rights_decisions
                 WHERE tenant_id=? AND decision_id=? AND artifact_id=? AND source_version=?
                   AND principal_id=? AND source_owner_id=? AND operation=? AND purpose=? AND revocation_epoch=?
                   AND decided_at=? AND expires_at=? AND revoked_at IS NULL
                 FOR UPDATE
                """)) {
            readDecision.setString(1, exact.tenantId());
            readDecision.setString(2, evidence.decisionId());
            readDecision.setString(3, exact.artifactId());
            readDecision.setString(4, exact.versionId());
            readDecision.setString(5, principalId);
            readDecision.setString(6, owner);
            readDecision.setString(7, RenderSubmissionSnapshot.OPERATION_REF);
            readDecision.setString(8, evidence.purpose());
            readDecision.setLong(9, evidence.revocationEpoch());
            readDecision.setLong(10, evidence.verifiedAt().toEpochMilli());
            readDecision.setLong(11, evidence.expiresAt().toEpochMilli());
            try (ResultSet row = readDecision.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("recorder source decision is absent or no longer current");
            }
        }
        return Instant.ofEpochMilli(sourceExpiry);
    }

    private record CurrentEvidence(MediaSourceAuthorizationContracts.Status status, SourceRecord source,
                                   DecisionRow decision) {
        CurrentEvidence(MediaSourceAuthorizationContracts.Status status) { this(status, null, null); }
    }

    private CurrentEvidence readCurrentEvidence(MediaSourceAuthorizationContracts.Request request,
                                                MediaSourceAuthorizationContracts.Evidence expected) {
        // Keep the original autocommit statement ordering and decision lock. Each pass uses
        // a new checkout, and neither pass holds a connection across Shared policy evaluation.
        try (Connection connection = state.connection()) {
            DecisionRow row = readDecisionForUpdate(connection, request.tenantId(), expected.decisionId());
            if (row == null) return new CurrentEvidence(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            SourceRecord source = readRecord(connection, request.tenantId(), request.artifactId(),
                    request.sourceVersionId(), false);
            if (source == null) return new CurrentEvidence(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
            if (!row.matchesIssuedContext(request, expected) || !row.matchesSource(request, expected, source)) {
                return new CurrentEvidence(MediaSourceAuthorizationContracts.Status.DENIED);
            }
            if (row.revokedAt() != null || source.revoked() || source.revocationEpoch() != row.revocationEpoch()) {
                return new CurrentEvidence(MediaSourceAuthorizationContracts.Status.REVOKED);
            }
            Instant now = Instant.now();
            if (!row.expiresAt().isAfter(now) || source.expiredAt(now)) {
                return new CurrentEvidence(MediaSourceAuthorizationContracts.Status.STALE);
            }
            if (scopeStatus(source, request, now) != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                return new CurrentEvidence(MediaSourceAuthorizationContracts.Status.DENIED);
            }
            var consent = currentConsentStatus(connection, source, request, now, false);
            return consent == MediaSourceAuthorizationContracts.Status.ALLOWED
                    ? new CurrentEvidence(consent, source, row) : new CurrentEvidence(consent);
        } catch (SQLException failure) {
            throw new IllegalStateException("Media source-rights evidence read is unavailable", failure);
        }
    }

    @Override
    public MediaSourceAuthorizationContracts.Decision revalidatePersistedDecision(
            SourceRightsDecisionRef expectedReference,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (expectedReference == null || authenticated == null) {
            return decision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
        var sourceRef = expectedReference.exactSourceArtifactVersionRef();
        if (!authenticated.tenantId().equals(sourceRef.tenantId())) {
            return decision(MediaSourceAuthorizationContracts.Status.DENIED);
        }
        try {
            ensureOpen();
            if (!AUTHORITY_ID.equals(expectedReference.authorityId())) {
                return decision(MediaSourceAuthorizationContracts.Status.DENIED);
            }
            DecisionRow stored = readDecisionForUpdate(authenticated.tenantId(), expectedReference.decisionId());
            if (stored == null) return decision(MediaSourceAuthorizationContracts.Status.DENIED);
            if (!stored.decisionId().equals(expectedReference.decisionId())
                    || !stored.artifactId().equals(sourceRef.artifactId())
                    || !stored.sourceVersion().equals(sourceRef.versionId())
                    || !stored.principalId().equals(authenticated.principalId())
                    || !RenderSubmissionSnapshot.OPERATION_REF.equals(stored.operation())
                    || !stored.purpose().equals(expectedReference.purpose())
                    || !stored.decidedAt().equals(expectedReference.verifiedAt())
                    || !stored.expiresAt().equals(expectedReference.expiresAt())
                    || stored.revocationEpoch() != expectedReference.revocationEpoch()) {
                return decision(MediaSourceAuthorizationContracts.Status.DENIED);
            }

            SourceRecord record = readRecord(
                    authenticated.tenantId(), stored.artifactId(), stored.sourceVersion());
            if (record == null) return decision(MediaSourceAuthorizationContracts.Status.DENIED);
            MediaSourceAuthorizationContracts.Request originalRequest =
                    new MediaSourceAuthorizationContracts.Request(
                            authenticated.tenantId(), stored.principalId(), stored.artifactId(),
                            ArtifactVersion.fromSha256(record.sourceSha256()), record.sourceSha256(),
                            stored.operation(), stored.purpose(), stored.providerId(), stored.providerVersion(),
                            stored.boundary(), stored.region(), stored.retention(), stored.sourceVersion());
            MediaSourceAuthorizationContracts.Evidence originalEvidence =
                    canonicalEvidence(originalRequest, record, stored);
            if (!matches(expectedReference, originalEvidence)) {
                return decision(MediaSourceAuthorizationContracts.Status.DENIED);
            }
            return revalidate(originalRequest, originalEvidence, authenticated);
        } catch (RuntimeException unavailable) {
            return decision(MediaSourceAuthorizationContracts.Status.UNAVAILABLE);
        }
    }

    /** Reads the registered source scope and current revocation for one immutable source version. */
    /** Locks the exact current source, issued decision and any consent through the caller's commit. */
    Instant lockCurrentEvidence(Connection connection, MediaSourceAuthorizationContracts.Request request,
                                MediaSourceAuthorizationContracts.Evidence evidence) throws SQLException {
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("Source evidence requires a caller-owned transaction");
        }
        SourceRecord source = readRecord(connection, request.tenantId(), request.artifactId(),
                request.sourceVersionId(), true);
        DecisionRow decision = readDecisionForUpdate(connection, request.tenantId(), evidence.decisionId());
        Instant now = Instant.now();
        if (source == null || decision == null || decision.revokedAt() != null
                || decision.decidedAt().isAfter(now) || !decision.expiresAt().isAfter(now)
                || scopeStatus(source, request, now) != MediaSourceAuthorizationContracts.Status.ALLOWED
                || !decision.matches(request, evidence, source)
                || currentConsentStatus(connection, source, request, now, true)
                        != MediaSourceAuthorizationContracts.Status.ALLOWED) {
            throw new SecurityException("Exact source evidence is unavailable or no longer current");
        }
        Instant expiresAt = source.expiresAt().isBefore(decision.expiresAt()) ? source.expiresAt() : decision.expiresAt();
        if (!expiresAt.isAfter(Instant.now())) {
            throw new SecurityException("Exact source evidence expired during commit revalidation");
        }
        return expiresAt;
    }

    private SourceRecord readRecord(String tenantId, String artifactId, String sourceVersion) {
        try (Connection connection = state.connection()) {
            return readRecord(connection, tenantId, artifactId, sourceVersion, false);
        } catch (SQLException failure) {
            throw new IllegalStateException("Media source record read is unavailable", failure);
        }
    }

    private static SourceRecord readRecord(Connection connection, String tenantId, String artifactId,
                                           String sourceVersion, boolean lock) throws SQLException {
        return readRecord(connection, tenantId, artifactId, sourceVersion, lock ? " FOR UPDATE" : "");
    }

    private static SourceRecord readRecord(Connection connection, String tenantId, String artifactId,
                                           String sourceVersion, String lockClause) throws SQLException {
        String sql = """
                SELECT source_sha256,principal_id,source_owner_id,source_workspace_id,source_kind,human_consent_disposition,
                       consent_decision_id,allowed_operations_csv,allowed_purposes_csv,
                       allowed_operation_purpose_pairs_csv,allowed_regions_csv,
                       allowed_provider_retentions_csv,source_clock_evidence_ref,provenance_ref,
                       registered_by,registered_at,expires_at,revocation_epoch,revoked_at,license_attestation_id
                  FROM media_source_records
                 WHERE tenant_id=? AND artifact_id=? AND source_version=?
                """ + lockClause;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, artifactId);
            statement.setString(3, sourceVersion);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return null;
                return PostgresqlMediaSourceRightsAdministration.readRecord(row, tenantId, artifactId, sourceVersion);
            }
        }
    }

    private static MediaSourceAuthorizationContracts.Status scopeStatus(
            SourceRecord record,
            MediaSourceAuthorizationContracts.Request request,
            Instant now) {
        if (record.revoked()) return MediaSourceAuthorizationContracts.Status.REVOKED;
        if (record.expiredAt(now)) return MediaSourceAuthorizationContracts.Status.STALE;
        boolean scoped = record.principalId().equals(request.principalId())
                && record.sourceVersion().equals(request.sourceVersionId())
                && record.sourceSha256().equals(request.sourceSha256())
                && record.allowedOperations().contains(request.operation().toLowerCase(java.util.Locale.ROOT))
                && record.allowedPurposes().contains(request.purpose().toLowerCase(java.util.Locale.ROOT))
                && record.allowedOperationPurposePairs().contains(
                        new OperationPurposePair(request.operation(), request.purpose()))
                && (record.allowedRegions().contains("*")
                        || record.allowedRegions().contains(
                                request.processingRegion().toLowerCase(java.util.Locale.ROOT)))
                && record.allowedProviderRetentions().contains(request.providerRetention());
        if (request.useMode() == MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE) {
            var project = request.projectReferenceBinding();
            scoped &= !record.sourceWorkspaceId().isBlank()
                    && record.sourceWorkspaceId().equals(project.sourceWorkspaceId());
        } else if (request.useMode()
                == MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING) {
            var project = request.workspaceProcessingBinding();
            scoped &= !record.sourceWorkspaceId().isBlank()
                    && record.sourceWorkspaceId().equals(project.sourceWorkspaceId());
        }
        return scoped
                ? MediaSourceAuthorizationContracts.Status.ALLOWED
                : MediaSourceAuthorizationContracts.Status.DENIED;
    }

    /** Human/third-party source scope is checked against the live consent row, not its label. */
    private MediaSourceAuthorizationContracts.Status currentConsentStatus(
            Connection connection, SourceRecord record,
            MediaSourceAuthorizationContracts.Request request, Instant now, boolean lockForDecision) {
        if (record.sourceKind() == MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN) {
            return MediaSourceAuthorizationContracts.Status.ALLOWED;
        }
        if (record.sourceKind() == MediaSourceAuthorizationContracts.SourceKind.LICENSED_NONHUMAN) {
            if ("TRANSCODE".equalsIgnoreCase(request.operation())
                    && (request.processingBoundary() != ProcessingBoundary.LOCAL
                        || !"local-ffmpeg-transcode".equals(request.providerId())
                        || !"local-ffmpeg-transcode-v1".equals(request.providerVersion())
                        || !"local".equals(request.processingRegion())
                        || request.providerRetention() != com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.TRANSIENT)) {
                return MediaSourceAuthorizationContracts.Status.DENIED;
            }
            try {
                return currentVerifiedLicenseStatus(connection, record, request, now, lockForDecision);
            } catch (SQLException failure) {
                throw new IllegalStateException("Current verified-license lookup is unavailable", failure);
            }
        }
        if (record.humanConsentDisposition()
                        != MediaSourceAuthorizationContracts.HumanConsentDisposition.REQUIRED
                || record.consentDecisionId().isBlank()) {
            return MediaSourceAuthorizationContracts.Status.DENIED;
        }
        String sql = """
                SELECT purposes_csv,allowed_regions_csv,external_processing_allowed,
                       granted_at,expires_at,revoked_at
                  FROM media_consents
                 WHERE tenant_id=? AND consent_id=? AND principal_id=?
                """;
        try (PreparedStatement statement = connection.prepareStatement(
                sql + (lockForDecision ? " FOR SHARE" : ""))) {
            statement.setString(1, request.tenantId());
            statement.setString(2, record.consentDecisionId());
            statement.setString(3, request.principalId());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return MediaSourceAuthorizationContracts.Status.DENIED;
                long grantedAt = row.getLong("granted_at");
                Long expiresAt = nullableLong(row, "expires_at");
                Long revokedAt = nullableLong(row, "revoked_at");
                if (revokedAt != null) return MediaSourceAuthorizationContracts.Status.REVOKED;
                if (grantedAt > now.toEpochMilli() || expiresAt != null && expiresAt <= now.toEpochMilli()) {
                    return MediaSourceAuthorizationContracts.Status.STALE;
                }
                if (!containsScope(row.getString("purposes_csv"), request.purpose())
                        || !containsScope(row.getString("allowed_regions_csv"), request.processingRegion())
                        || request.processingBoundary() == ProcessingBoundary.EXTERNAL
                                && !row.getBoolean("external_processing_allowed")
                        // The persisted consent contract does not carry retention permission.
                        // It cannot authorize a retaining provider by implication.
                        || request.providerRetention() != ProviderDataRetention.NONE) {
                    return MediaSourceAuthorizationContracts.Status.DENIED;
                }
                return MediaSourceAuthorizationContracts.Status.ALLOWED;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Current source consent lookup is unavailable", failure);
        }
    }

    /** A licensed source-use grant remains subordinate to its exact revocable license attestation. */
    private static MediaSourceAuthorizationContracts.Status currentVerifiedLicenseStatus(
            Connection connection, SourceRecord source, MediaSourceAuthorizationContracts.Request request,
            Instant now, boolean lockForDecision) throws SQLException {
        String attestationId = source.licenseAttestationId();
        if (attestationId.isBlank()) return MediaSourceAuthorizationContracts.Status.DENIED;
        if (lockForDecision
                && PostgresqlMediaRightsAttestationStore.lock(connection, request.tenantId(), attestationId) == null) {
            return MediaSourceAuthorizationContracts.Status.DENIED;
        }
        AttestationRecord record = PostgresqlMediaRightsAttestationStore
                .find(connection, request.tenantId(), attestationId).orElse(null);
        if (record == null) return MediaSourceAuthorizationContracts.Status.DENIED;
        if (record.revocation() != null) return MediaSourceAuthorizationContracts.Status.REVOKED;
        var attestation = record.attestation();
        if (attestation.origin() == AttestationOrigin.DERIVED_LICENSE) {
            String purpose = request.purpose().toLowerCase(java.util.Locale.ROOT);
            if (!attestation.tenantId().equals(source.tenantId())
                    || !attestation.attestationId().equals(attestationId)
                    || !attestation.artifactId().equals(source.artifactId())
                    || !attestation.artifactVersion().equals(source.sourceVersion())
                    || !attestation.contentSha256().equals(source.sourceSha256())
                    || !attestation.attestingPrincipalId().equals(source.registeredBy())
                    || !MediaSourceRightsAdministration.derivedSourceOwner(attestationId).equals(source.sourceOwnerId())
                    || !source.provenanceRef().equals("derived-license:" + attestationId)
                    || !derivedArtifactBinding(connection, source.tenantId(), source.principalId(), source.artifactId(),
                            source.sourceVersion(), source.sourceSha256(), source.sourceWorkspaceId(), now, lockForDecision)) {
                return MediaSourceAuthorizationContracts.Status.DENIED;
            }
            if (!source.expiresAt().isAfter(now) || attestation.expiredAt(now)) {
                return MediaSourceAuthorizationContracts.Status.STALE;
            }
            return derivedLicenseCurrent(connection, record, purpose, now, lockForDecision)
                    ? MediaSourceAuthorizationContracts.Status.ALLOWED : MediaSourceAuthorizationContracts.Status.DENIED;
        }
        VerifiedLicenseProvenance license = attestation.verifiedLicenseProvenance();
        if (attestation.origin() != AttestationOrigin.VERIFIED_LICENSE
                || !attestation.tenantId().equals(source.tenantId())
                || !attestation.attestationId().equals(attestationId)
                || !attestation.artifactId().equals(source.artifactId())
                || !attestation.artifactVersion().equals(source.sourceVersion())
                || !attestation.contentSha256().equals(source.sourceSha256())
                || !attestation.scopes().contains(Scope.PROCESSING)
                || !attestation.attestingPrincipalId().equals(source.registeredBy())
                || license == null
                || !license.preparedArtifactSha256().equals(source.sourceSha256())
                || !license.artifactOwnerPrincipalId().equals(source.principalId())
                || !license.workspaceId().equals(source.sourceWorkspaceId())
                || !license.sourceOwner().equals(source.sourceOwnerId())) {
            return MediaSourceAuthorizationContracts.Status.DENIED;
        }
        if (attestation.expiredAt(now) || !source.expiresAt().isAfter(now)) {
            return MediaSourceAuthorizationContracts.Status.STALE;
        }
        return license.allowedProcessingPurposes().contains(request.purpose().toLowerCase(java.util.Locale.ROOT))
                ? MediaSourceAuthorizationContracts.Status.ALLOWED
                : MediaSourceAuthorizationContracts.Status.DENIED;
    }

    static boolean derivedLicenseCurrent(Connection connection, AttestationRecord record, String purpose,
                                         Instant now, boolean lock) {
        return MediaRightsConsentAuthority.currentDerivedLicenseAllows(record, purpose, now, (tenant, id) -> {
            try {
                if (lock && PostgresqlMediaRightsAttestationStore.lock(connection, tenant, id) == null) return java.util.Optional.empty();
                var found = PostgresqlMediaRightsAttestationStore.find(connection, tenant, id);
                if (found.isPresent() && found.orElseThrow().attestation().origin() == AttestationOrigin.VERIFIED_LICENSE
                        && !currentNonhumanLicenseSource(connection, found.orElseThrow(), now, lock)) {
                    return java.util.Optional.empty();
                }
                return found;
            } catch (SQLException failure) {
                throw new IllegalStateException("derived license lineage is unavailable", failure);
            }
        });
    }

    // A publisher license alone does not establish that a human consent requirement is absent.
    // Only the existing licensed-source registrar can establish that disposition for each leaf.
    private static boolean currentNonhumanLicenseSource(Connection connection, AttestationRecord record,
                                                        Instant now, boolean lock) throws SQLException {
        var attestation = record.attestation();
        var license = attestation.verifiedLicenseProvenance();
        if (license == null) return false;
        String sql = "SELECT 1 FROM media_source_records WHERE tenant_id=? AND artifact_id=? AND source_version=?"
                + " AND source_sha256=? AND principal_id=? AND source_workspace_id=? AND source_owner_id=?"
                + " AND license_attestation_id=? AND registered_by=? AND source_kind='LICENSED_NONHUMAN'"
                + " AND human_consent_disposition='NOT_APPLICABLE_HUMAN_CONSENT' AND revoked_at IS NULL AND expires_at>?"
                + (lock ? " FOR SHARE" : "");
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, attestation.tenantId()); query.setString(2, attestation.artifactId());
            query.setString(3, attestation.artifactVersion()); query.setString(4, attestation.contentSha256());
            query.setString(5, license.artifactOwnerPrincipalId()); query.setString(6, license.workspaceId());
            query.setString(7, license.sourceOwner()); query.setString(8, attestation.attestationId());
            query.setString(9, attestation.attestingPrincipalId()); query.setLong(10, now.toEpochMilli());
            try (ResultSet row = query.executeQuery()) { return row.next() && !row.next(); }
        }
    }

    static boolean derivedArtifactBinding(Connection connection, String tenant, String principal, String artifact,
            String version, String sha256, String workspace, Instant now, boolean lock) throws SQLException {
        String sql = "SELECT 1 FROM media_artifacts WHERE tenant_id=? AND principal_id=? AND artifact_id=?"
                + " AND version_id=? AND sha256=? AND workspace_id=? AND expires_at>?" + (lock ? " FOR SHARE" : "");
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, tenant); query.setString(2, principal); query.setString(3, artifact);
            query.setString(4, version); query.setString(5, sha256); query.setString(6, workspace);
            query.setLong(7, now.toEpochMilli());
            try (ResultSet row = query.executeQuery()) { return row.next() && !row.next(); }
        }
    }

    private static boolean containsScope(String csv, String requested) {
        if (csv == null || requested == null) return false;
        String normalized = requested.trim().toLowerCase(java.util.Locale.ROOT);
        return !normalized.isBlank() && java.util.Arrays.stream(csv.split(","))
                .map(value -> value.trim().toLowerCase(java.util.Locale.ROOT))
                .anyMatch(value -> value.equals("*") || value.equals(normalized));
    }

    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    /** Issues a durable rights decision only while the source record is still current. */
    private MediaSourceAuthorizationContracts.Decision issue(
            MediaSourceAuthorizationContracts.Request request,
            SourceRecord observed,
            PolicyDecisionRecord policy,
            PolicyDecisionRecord projectPolicy) {
        // Persisted timestamps use epoch milliseconds. Issue the returned evidence at that
        // same precision so later revalidation can compare it to the durable decision exactly.
        Instant now = Instant.ofEpochMilli(Instant.now().toEpochMilli());
        Instant expiresAt = observed.expiresAt().isBefore(now.plus(MAX_DECISION_TTL))
                ? observed.expiresAt() : now.plus(MAX_DECISION_TTL);
        expiresAt = Instant.ofEpochMilli(expiresAt.toEpochMilli());
        if (!expiresAt.isAfter(now)) {
            return decision(MediaSourceAuthorizationContracts.Status.STALE);
        }
        String decisionId = UUID.randomUUID().toString();
        try (Connection connection = state.connection()) {
            connection.setAutoCommit(false);
            try {
                // Issuance only reads the source. A shared row lock permits concurrent decisions
                // for the same immutable source while still fencing UPDATE/DELETE revocation
                // through the decision commit. Commit-time effect fencing remains exclusive.
                SourceRecord current = readRecord(connection, request.tenantId(), request.artifactId(),
                        request.sourceVersionId(), " FOR SHARE");
                if (current == null) {
                    connection.rollback();
                    return decision(MediaSourceAuthorizationContracts.Status.DENIED);
                }
                if (current.revocationEpoch() != observed.revocationEpoch() || current.revoked()) {
                    connection.rollback();
                    return decision(MediaSourceAuthorizationContracts.Status.REVOKED);
                }
                if (current.expiredAt(now) || scopeStatus(current, request, now)
                        != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                    connection.rollback();
                    return decision(MediaSourceAuthorizationContracts.Status.DENIED);
                }
                MediaSourceAuthorizationContracts.Status consent = currentConsentStatus(
                        connection, current, request, now, true);
                if (consent != MediaSourceAuthorizationContracts.Status.ALLOWED) {
                    connection.rollback();
                    return decision(consent);
                }
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO media_source_rights_decisions
                          (tenant_id,decision_id,artifact_id,source_version,principal_id,source_owner_id,
                           operation,purpose,provider_id,provider_version,processing_boundary,
                           processing_region,provider_retention,policy_decision_id,policy_version,
                           revocation_epoch,decided_at,expires_at,revoked_at,use_mode,workspace_id,source_workspace_id,
                           project_id,expected_head_revision_id,project_revision_id,timeline_id,
                           timeline_semantic_version_id,project_policy_decision_id)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL,?,?,?,?,?,?,?,?,?)
                        """)) {
                    insert.setString(1, request.tenantId());
                    insert.setString(2, decisionId);
                    insert.setString(3, request.artifactId());
                    insert.setString(4, request.sourceVersionId());
                    insert.setString(5, request.principalId());
                    insert.setString(6, current.sourceOwnerId());
                    insert.setString(7, request.operation());
                    insert.setString(8, request.purpose());
                    insert.setString(9, request.providerId());
                    insert.setString(10, request.providerVersion());
                    insert.setString(11, request.processingBoundary().name());
                    insert.setString(12, request.processingRegion());
                    insert.setString(13, request.providerRetention().name());
                    insert.setString(14, policy.decisionId());
                    insert.setString(15, policy.policyVersion());
                    insert.setLong(16, current.revocationEpoch());
                    insert.setLong(17, now.toEpochMilli());
                    insert.setLong(18, expiresAt.toEpochMilli());
                    ProjectContext projectContext = projectContext(request);
                    insert.setString(19, request.useMode().name());
                    insert.setString(20, projectContext == null ? "" : projectContext.workspaceId());
                    insert.setString(21, projectContext == null ? "" : projectContext.sourceWorkspaceId());
                    insert.setString(22, projectContext == null ? "" : projectContext.projectId());
                    insert.setString(23, projectContext == null ? "" : projectContext.expectedHeadRevisionId());
                    insert.setString(24, projectContext == null ? "" : projectContext.projectRevisionId());
                    insert.setString(25, projectContext == null ? "" : projectContext.timelineId());
                    insert.setString(26, projectContext == null ? "" : projectContext.timelineSemanticVersionId());
                    insert.setString(27, projectPolicy == null ? "" : projectPolicy.decisionId());
                    insert.executeUpdate();
                }
                connection.commit();
            } catch (RuntimeException | SQLException failure) {
                try { connection.rollback(); }
                catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException("Media source-rights decision write is unavailable", failure);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Media source-rights decision transaction is unavailable", failure);
        }
        audit.info(
                "MEDIA_SOURCE_AUTHORIZED tenantId={} artifactId={} sourceVersion={} decisionId={} policyDecisionId={} correlationFree",
                request.tenantId(), request.artifactId(), request.sourceVersionId(), decisionId,
                policy.decisionId());
        return new MediaSourceAuthorizationContracts.Decision(
                MediaSourceAuthorizationContracts.Status.ALLOWED,
                evidence(request, observed, policy, projectPolicy, decisionId, now, expiresAt));
    }

    private static MediaSourceAuthorizationContracts.Evidence evidence(
            MediaSourceAuthorizationContracts.Request request,
            SourceRecord record,
            PolicyDecisionRecord policy,
            PolicyDecisionRecord projectPolicy,
            String decisionId,
            Instant verifiedAt,
            Instant expiresAt) {
        return new MediaSourceAuthorizationContracts.Evidence(
                AUTHORITY_ID, decisionId, request.tenantId(), request.principalId(),
                record.sourceOwnerId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), request.purpose(), request.providerId(),
                request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), record.allowedOperations(), record.allowedRegions(),
                record.allowedProviderRetentions(), decisionId, policy.decisionId(),
                projectPolicy == null ? "" : projectPolicy.decisionId(), policy.policyVersion(),
                record.sourceKind(), record.humanConsentDisposition(),
                record.consentDecisionId(), record.sourceClockEvidenceRef(), record.revocationEpoch(),
                verifiedAt, expiresAt, request.sourceVersionId(), request.useMode(),
                request.projectReferenceBinding(), request.workspaceProcessingBinding(), record.licenseAttestationId());
    }

    private record DecisionRow(
            String decisionId, String artifactId, String sourceVersion, String principalId,
            String sourceOwnerId, String operation, String purpose, String providerId,
            String providerVersion, ProcessingBoundary boundary, String region,
            ProviderDataRetention retention, String policyDecisionId, String projectPolicyDecisionId,
            String policyVersion, MediaSourceAuthorizationContracts.UseMode useMode,
            MediaSourceAuthorizationContracts.ProjectReferenceBinding projectReferenceBinding,
            MediaSourceAuthorizationContracts.WorkspaceProcessingBinding workspaceProcessingBinding,
            long revocationEpoch, Instant decidedAt, Instant expiresAt, Instant revokedAt) {
        boolean matches(
                MediaSourceAuthorizationContracts.Request request,
                MediaSourceAuthorizationContracts.Evidence evidence,
                SourceRecord record) {
            return matchesIssuedContext(request, evidence) && matchesSource(request, evidence, record)
                    && revocationEpoch == record.revocationEpoch();
        }

        boolean matchesIssuedContext(MediaSourceAuthorizationContracts.Request request,
                                     MediaSourceAuthorizationContracts.Evidence evidence) {
            return artifactId.equals(request.artifactId())
                    && sourceVersion.equals(request.sourceVersionId())
                    && principalId.equals(request.principalId())
                    && operation.equals(request.operation())
                    && purpose.equals(request.purpose())
                    && providerId.equals(request.providerId())
                    && providerVersion.equals(request.providerVersion())
                    && boundary == request.processingBoundary()
                    && region.equals(request.processingRegion())
                    && retention == request.providerRetention()
                    && useMode == request.useMode()
                    && Objects.equals(projectReferenceBinding, request.projectReferenceBinding())
                    && Objects.equals(workspaceProcessingBinding, request.workspaceProcessingBinding())
                    && AUTHORITY_ID.equals(evidence.authorityId())
                    && decisionId.equals(evidence.decisionId())
                    && decisionId.equals(evidence.rightsDecisionId())
                    && request.tenantId().equals(evidence.tenantId())
                    && sourceOwnerId.equals(evidence.sourceOwnerId())
                    && evidence.matches(request)
                    && policyDecisionId.equals(evidence.policyDecisionId())
                    && projectPolicyDecisionId.equals(evidence.projectPolicyDecisionId())
                    && policyVersion.equals(evidence.policyVersion())
                    && revocationEpoch == evidence.revocationEpoch()
                    && decidedAt.equals(evidence.verifiedAt())
                    && expiresAt.equals(evidence.expiresAt());
        }

        boolean matchesSource(MediaSourceAuthorizationContracts.Request request,
                              MediaSourceAuthorizationContracts.Evidence evidence, SourceRecord record) {
            return record.sourceVersion().equals(sourceVersion)
                    && record.sourceSha256().equals(request.sourceSha256())
                    && sourceOwnerId.equals(record.sourceOwnerId())
                    && evidence.allowedOperations().equals(record.allowedOperations())
                    && evidence.allowedRegions().equals(record.allowedRegions())
                    && evidence.allowedProviderRetentions().equals(record.allowedProviderRetentions())
                    && evidence.sourceKind() == record.sourceKind()
                    && evidence.humanConsentDisposition() == record.humanConsentDisposition()
                    && evidence.consentDecisionId().equals(record.consentDecisionId())
                    && evidence.licenseAttestationId().equals(record.licenseAttestationId())
                    && evidence.sourceClockEvidenceRef().equals(record.sourceClockEvidenceRef());
        }
    }

    private static MediaSourceAuthorizationContracts.Evidence canonicalEvidence(
            MediaSourceAuthorizationContracts.Request request,
            SourceRecord record,
            DecisionRow decision) {
        return new MediaSourceAuthorizationContracts.Evidence(
                AUTHORITY_ID, decision.decisionId(), request.tenantId(), request.principalId(),
                decision.sourceOwnerId(), request.artifactId(), request.sourceVersion(),
                request.sourceSha256(), request.operation(), request.purpose(), request.providerId(),
                request.providerVersion(), request.processingBoundary(), request.processingRegion(),
                request.providerRetention(), record.allowedOperations(), record.allowedRegions(),
                record.allowedProviderRetentions(), decision.decisionId(), decision.policyDecisionId(),
                decision.projectPolicyDecisionId(), decision.policyVersion(),
                record.sourceKind(), record.humanConsentDisposition(),
                record.consentDecisionId(), record.sourceClockEvidenceRef(), decision.revocationEpoch(),
                decision.decidedAt(), decision.expiresAt(), request.sourceVersionId(), decision.useMode(),
                decision.projectReferenceBinding(), decision.workspaceProcessingBinding(), record.licenseAttestationId());
    }

    private static boolean matches(
            SourceRightsDecisionRef reference,
            MediaSourceAuthorizationContracts.Evidence evidence) {
        var source = reference.exactSourceArtifactVersionRef();
        return AUTHORITY_ID.equals(reference.authorityId())
                && reference.decisionId().equals(evidence.decisionId())
                && source.tenantId().equals(evidence.tenantId())
                && source.artifactId().equals(evidence.artifactId())
                && source.versionId().equals(evidence.sourceVersionId())
                && reference.purpose().equals(evidence.purpose())
                && reference.verifiedAt().equals(evidence.verifiedAt())
                && reference.expiresAt().equals(evidence.expiresAt())
                && reference.revocationEpoch() == evidence.revocationEpoch();
    }

    private DecisionRow readDecisionForUpdate(String tenantId, String decisionId) {
        try (Connection connection = state.connection()) {
            return readDecisionForUpdate(connection, tenantId, decisionId);
        } catch (SQLException failure) {
            throw new IllegalStateException("Media source-rights decision read is unavailable", failure);
        }
    }

    private static DecisionRow readDecisionForUpdate(Connection connection, String tenantId, String decisionId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                     SELECT decision_id,artifact_id,source_version,principal_id,source_owner_id,
                            operation,purpose,provider_id,provider_version,processing_boundary,
                            processing_region,provider_retention,policy_decision_id,policy_version,
                            revocation_epoch,decided_at,expires_at,revoked_at,use_mode,workspace_id,source_workspace_id,
                            project_id,expected_head_revision_id,project_revision_id,timeline_id,
                            timeline_semantic_version_id,project_policy_decision_id
                       FROM media_source_rights_decisions
                      WHERE tenant_id=? AND decision_id=? FOR UPDATE
                     """)) {
            statement.setString(1, tenantId);
            statement.setString(2, decisionId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return null;
                long revoked = row.getLong("revoked_at");
                Instant revokedAt = row.wasNull() ? null : Instant.ofEpochMilli(revoked);
                return new DecisionRow(
                        row.getString("decision_id"), row.getString("artifact_id"),
                        row.getString("source_version"), row.getString("principal_id"),
                        row.getString("source_owner_id"), row.getString("operation"),
                        row.getString("purpose"), row.getString("provider_id"),
                        row.getString("provider_version"),
                        ProcessingBoundary.valueOf(row.getString("processing_boundary")),
                        row.getString("processing_region"),
                        ProviderDataRetention.valueOf(row.getString("provider_retention")),
                        row.getString("policy_decision_id"), row.getString("project_policy_decision_id"),
                        row.getString("policy_version"),
                        MediaSourceAuthorizationContracts.UseMode.valueOf(row.getString("use_mode")),
                        projectReferenceBinding(row), workspaceProcessingBinding(row),
                        row.getLong("revocation_epoch"),
                        Instant.ofEpochMilli(row.getLong("decided_at")),
                        Instant.ofEpochMilli(row.getLong("expires_at")),
                        revokedAt);
            }
        }
    }

    private static MediaSourceAuthorizationContracts.ProjectReferenceBinding projectReferenceBinding(ResultSet row)
            throws SQLException {
        if (!MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE.name()
                .equals(row.getString("use_mode"))) {
            return null;
        }
        return new MediaSourceAuthorizationContracts.ProjectReferenceBinding(
                row.getString("source_workspace_id"), row.getString("workspace_id"), row.getString("project_id"),
                row.getString("expected_head_revision_id"), row.getString("project_revision_id"),
                row.getString("timeline_id"), row.getString("timeline_semantic_version_id"));
    }

    private static MediaSourceAuthorizationContracts.WorkspaceProcessingBinding workspaceProcessingBinding(
            ResultSet row) throws SQLException {
        if (!MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING.name()
                .equals(row.getString("use_mode"))) {
            return null;
        }
        return new MediaSourceAuthorizationContracts.WorkspaceProcessingBinding(
                row.getString("source_workspace_id"), row.getString("workspace_id"), row.getString("project_id"),
                row.getString("expected_head_revision_id"), row.getString("project_revision_id"),
                row.getString("timeline_id"), row.getString("timeline_semantic_version_id"));
    }

    private record ProjectContext(String sourceWorkspaceId, String workspaceId, String projectId,
                                  String expectedHeadRevisionId, String projectRevisionId, String timelineId,
                                  String timelineSemanticVersionId) { }

    private static ProjectContext projectContext(MediaSourceAuthorizationContracts.Request request) {
        if (request.useMode() == MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE) {
            var context = request.projectReferenceBinding();
            return new ProjectContext(context.sourceWorkspaceId(), context.workspaceId(), context.projectId(),
                    context.expectedHeadRevisionId(), context.projectRevisionId(), context.timelineId(),
                    context.timelineSemanticVersionId());
        }
        if (request.useMode() == MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING) {
            var context = request.workspaceProcessingBinding();
            return new ProjectContext(context.sourceWorkspaceId(), context.workspaceId(), context.projectId(),
                    context.expectedHeadRevisionId(), context.projectRevisionId(), context.timelineId(),
                    context.timelineSemanticVersionId());
        }
        return null;
    }

    /**
     * The request is trusted only when the authenticated ingress credential names the same
     * tenant and principal and was not minted with a future-dated verification time.
     */
    private static boolean authenticated(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            MediaSourceAuthorizationContracts.Request request) {
        return authenticated.tenantId().equals(request.tenantId())
                && authenticated.principalId().equals(request.principalId())
                && !authenticated.authenticatedAt()
                        .isAfter(Instant.now().plus(Duration.ofMinutes(1)));
    }

    private enum PolicyTarget { SOURCE_ARTIFACT, PROJECT }

    private record PolicyCheck(MediaSourceAuthorizationContracts.Status status, PolicyDecisionRecord decision) { }

    private PolicyCheck evaluateAndRequireAllow(
            MediaSourceAuthorizationContracts.Request request,
            SourceRecord record,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            PolicyTarget target) {
        PolicyEvaluationRequest evaluation = policyEvaluationRequest(request, record, authenticated, target);
        PolicyDecisionRecord decision = measure(target == PolicyTarget.PROJECT ? Stage.PROJECT_POLICY : Stage.SOURCE_POLICY,
                () -> evaluatePolicy(evaluation));
        if (decision == null) {
            return new PolicyCheck(MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
        if (decision.outcome() == PolicyDecisionOutcome.DENY) {
            if (policyVersionMismatch(decision, evaluation)) {
                return new PolicyCheck(MediaSourceAuthorizationContracts.Status.STALE, null);
            }
            return new PolicyCheck(MediaSourceAuthorizationContracts.Status.DENIED, null);
        }
        if (!authoritativeAllow(decision, authenticated, evaluation)) {
            return new PolicyCheck(MediaSourceAuthorizationContracts.Status.UNAVAILABLE, null);
        }
        return new PolicyCheck(MediaSourceAuthorizationContracts.Status.ALLOWED, decision);
    }

    private PolicyEvaluationRequest policyEvaluationRequest(
            MediaSourceAuthorizationContracts.Request request,
            SourceRecord record,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            PolicyTarget target) {
        String correlationId = UUID.randomUUID().toString();
        // The Shared verified context derives from the ingress-authenticated credential with
        // its real verification time, never from a request identity re-minted here.
        PrincipalIdentity principal = new PrincipalIdentity(
                authenticated.tenantId(), authenticated.principalId(), null, Set.of(),
                authenticated.authenticatedAt());
        PolicyBinding binding = policyBinding.get();
        boolean localReference = request.useMode()
                == MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE;
        boolean workspaceProcessing = request.useMode()
                == MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING;
        String targetType = target == PolicyTarget.PROJECT ? "MEDIA_PROJECT" : "MEDIA_SOURCE_ARTIFACT";
        String targetId = target == PolicyTarget.PROJECT
                ? (localReference ? request.projectReferenceBinding().projectId()
                        : request.workspaceProcessingBinding().projectId())
                : request.artifactId();
        String actionClass = switch (target) {
            case PROJECT -> localReference ? "WRITE_REVERSIBLE" : "WRITE_IRREVERSIBLE";
            case SOURCE_ARTIFACT -> localReference || workspaceProcessing
                    && request.processingBoundary() == ProcessingBoundary.LOCAL ? "READ" : "CALL_EXTERNAL";
        };
        PolicyEvaluationRequest.Builder builder = PolicyEvaluationRequest.builder()
                .principalId(request.principalId())
                .tenantId(request.tenantId())
                .actionClass(actionClass)
                .targetType(targetType)
                .targetId(targetId)
                .criticality("HIGH")
                .reversibility(localReference ? "REVERSIBLE" : "IRREVERSIBLE")
                .attributes(policyAttributes(request, record, authenticated.principalId(), targetType, targetId))
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(principal, correlationId));
        if (binding != null && binding.policyVersion() != null) builder.policyVersion(binding.policyVersion());
        return builder.build();
    }

    private PolicyDecisionRecord evaluatePolicy(PolicyEvaluationRequest evaluation) {
        PolicyBinding binding = policyBinding.get();
        if (binding == null) return null;
        java.util.concurrent.CompletableFuture<PolicyDecisionRecord> result = null;
        CompletionStage<PolicyDecisionRecord> stage;
        try {
            stage = binding.engine().evaluate(evaluation);
            if (stage == null) return null;
            result = stage.toCompletableFuture();
            return result.get(POLICY_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            if (result != null) result.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException timeout) {
            if (result != null) result.cancel(true);
            return null;
        } catch (ExecutionException | RuntimeException failure) {
            return null;
        }
    }

    private static Map<String, String> policyAttributes(
            MediaSourceAuthorizationContracts.Request request,
            SourceRecord record,
            String authenticatedPrincipalId,
            String targetType,
            String targetId) {
        java.util.Map<String, String> attributes = new java.util.LinkedHashMap<>();
        boolean localReference = request.useMode()
                == MediaSourceAuthorizationContracts.UseMode.LOCAL_METADATA_REFERENCE;
        boolean workspaceProcessing = request.useMode()
                == MediaSourceAuthorizationContracts.UseMode.WORKSPACE_BOUND_PROCESSING;
        attributes.put("actorPrincipalId", authenticatedPrincipalId);
        attributes.put("operation", request.operation());
        attributes.put("policyTargetType", targetType);
        attributes.put("policyTargetId", targetId);
        attributes.put("sourceVersion", request.sourceVersionId());
        attributes.put("sourceSha256", request.sourceSha256());
        attributes.put("purpose", request.purpose());
        attributes.put("processingRegion", request.processingRegion());
        attributes.put("providerRetention", request.providerRetention().name());
        // A PROCESSING request has no caller-supplied workspace field. When the exact durable source
        // record has workspace attribution, carry that trusted value into policy evaluation so an
        // owner-authorized template can bind the real workspace without relying on request headers.
        if (!record.sourceWorkspaceId().isBlank()) {
            attributes.put("workspaceId", record.sourceWorkspaceId());
            attributes.put("sourceWorkspaceId", record.sourceWorkspaceId());
        }
        if (!request.providerId().isBlank()) attributes.put("providerId", request.providerId());
        if (!request.providerVersion().isBlank()) attributes.put("providerVersion", request.providerVersion());
        attributes.put("processingBoundary", request.processingBoundary().name());
        attributes.put("provenanceRef", record.provenanceRef());
        if (request.useMode() != MediaSourceAuthorizationContracts.UseMode.PROCESSING) {
            attributes.put("effectMode", request.useMode().name());
            if (localReference) {
                var context = request.projectReferenceBinding();
                attributes.put("workspaceId", targetType.equals("MEDIA_SOURCE_ARTIFACT")
                        ? context.sourceWorkspaceId() : context.workspaceId());
                attributes.put("sourceWorkspaceId", context.sourceWorkspaceId());
                attributes.put("projectWorkspaceId", context.workspaceId());
                attributes.put("projectId", context.projectId());
                attributes.put("expectedHeadRevisionId", context.expectedHeadRevisionId());
                attributes.put("projectRevisionId", context.projectRevisionId());
                attributes.put("timelineId", context.timelineId());
                attributes.put("timelineSemanticVersionId", context.timelineSemanticVersionId());
            } else if (workspaceProcessing) {
                var context = request.workspaceProcessingBinding();
                attributes.put("workspaceId", targetType.equals("MEDIA_SOURCE_ARTIFACT")
                        ? context.sourceWorkspaceId() : context.workspaceId());
                attributes.put("sourceWorkspaceId", context.sourceWorkspaceId());
                attributes.put("projectWorkspaceId", context.workspaceId());
                attributes.put("projectId", context.projectId());
                attributes.put("expectedHeadRevisionId", context.expectedHeadRevisionId());
                attributes.put("projectRevisionId", context.projectRevisionId());
                attributes.put("timelineId", context.timelineId());
                attributes.put("timelineSemanticVersionId", context.timelineSemanticVersionId());
            }
        }
        if (!record.consentDecisionId().isBlank()) {
            attributes.put("consentReference", record.consentDecisionId());
        } else {
            attributes.put("consentDisposition", record.humanConsentDisposition().name());
        }
        attributes.put("revocationEpoch", Long.toString(record.revocationEpoch()));
        return Map.copyOf(attributes);
    }

    private static boolean authoritativeAllow(
            PolicyDecisionRecord decision,
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            PolicyEvaluationRequest evaluation) {
        if (decision.outcome() != PolicyDecisionOutcome.ALLOW || !decision.isAuthoritative()
                || decision.policyVersion() == null || decision.policyVersion().isBlank()) {
            return false;
        }
        var context = decision.context();
        if (context == null || !context.isTrusted()
                || !context.principalId().equals(authenticated.principalId())
                || !context.tenantId().equals(authenticated.tenantId())
                || context.verifiedContext() == null) {
            return false;
        }
        var verified = context.verifiedContext();
        return verified.principalId().equals(authenticated.principalId())
                && verified.tenantId().equals(authenticated.tenantId())
                && matchesPolicyEvaluation(decision, evaluation);
    }

    /** A trusted ALLOW must attest to this exact policy request, not only the same identity. */
    static boolean matchesPolicyEvaluation(
            PolicyDecisionRecord decision, PolicyEvaluationRequest request) {
        if (!matchesPolicyEvaluationContext(decision, request)) return false;
        var context = decision.context();
        return request.policyVersion() == null || request.policyVersion().isBlank()
                || request.policyVersion().equals(decision.policyVersion());
    }

    private static boolean matchesPolicyEvaluationContext(
            PolicyDecisionRecord decision, PolicyEvaluationRequest request) {
        if (decision == null || request == null || decision.context() == null) return false;
        var context = decision.context();
        return context.isTrusted()
                && context.principalId().equals(request.principalId())
                && context.tenantId().equals(request.tenantId())
                && context.actionClass().equals(request.actionClass())
                && context.targetType().equals(request.targetType())
                && Objects.equals(context.targetId(), request.targetId())
                && Objects.equals(context.toolId(), request.toolId())
                && context.criticality().equals(request.criticality())
                && context.reversibility().equals(request.reversibility())
                && context.attributes().equals(request.attributes())
                && Objects.equals(context.correlationId(), request.correlationId())
                && Objects.equals(context.verifiedContext(), request.verifiedContext());
    }

    /** A Shared current-snapshot mismatch is stale only when its denial binds this exact request context. */
    private static boolean policyVersionMismatch(
            PolicyDecisionRecord decision, PolicyEvaluationRequest request) {
        return decision.outcome() == PolicyDecisionOutcome.DENY
                && decision.reasonCodes().contains(com.ghatana.governance.PolicyReasonCode.POLICY_VERSION_MISMATCH)
                && request.policyVersion() != null && !request.policyVersion().isBlank()
                && decision.policyVersion() != null
                && !request.policyVersion().equals(decision.policyVersion())
                && matchesPolicyEvaluationContext(decision, request);
    }

    private static MediaSourceAuthorizationContracts.Decision decision(
            MediaSourceAuthorizationContracts.Status status) {
        return new MediaSourceAuthorizationContracts.Decision(status, null);
    }

    @Override
    public boolean ready() {
        PolicyBinding binding = policyBinding.get();
        if (closed.get() || binding == null || !state.ready()) return false;
        try {
            if (!binding.engine().isOpen()) return false;
        } catch (RuntimeException unavailable) {
            return false;
        }
        try (Connection connection = state.connection();
             PreparedStatement records = connection.prepareStatement(
                     "SELECT tenant_id FROM media_source_records WHERE 1=0");
             PreparedStatement decisions = connection.prepareStatement(
                     "SELECT tenant_id FROM media_source_rights_decisions WHERE 1=0");
             PreparedStatement consents = connection.prepareStatement(
                     "SELECT tenant_id FROM media_consents WHERE 1=0");
             var recordResult = records.executeQuery();
             var decisionResult = decisions.executeQuery();
             var consentResult = consents.executeQuery()) {
            return true;
        } catch (Exception failure) {
            return false;
        }
    }

    @Override
    public boolean productionEligible() {
        PolicyBinding binding = policyBinding.get();
        if (closed.get() || binding == null || !state.productionEligible()) return false;
        try { return binding.engine().isOpen(); }
        catch (RuntimeException unavailable) { return false; }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        observers.clear();
        state.release();
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("Media source authorization authority is closed");
        if (!state.configured()) {
            throw new IllegalStateException("Media source authorization authority is not configured");
        }
    }

    /** Source-use authorization follows its own tenant/principal/version contract; membership is operation-specific. */
    private record PolicyBinding(PolicyEngine engine, String policyVersion) { }
}
