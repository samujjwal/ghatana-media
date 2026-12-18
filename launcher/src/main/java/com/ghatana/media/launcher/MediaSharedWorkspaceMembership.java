package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.IdentityContinuationGateway;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import com.sun.net.httpserver.HttpExchange;

/**
 * Request-scoped Shared membership check for approved Media project, producer, and DEV_ONLY timeline operations.
 * The result is membership evidence only; Media still enforces exact resource ownership and its own policy checks.
 */
final class MediaSharedWorkspaceMembership {
    static final String RETURN_TARGET = "media.return.first-use.project-list.v1";
    static final String LIST_PROJECTS_SCOPE = "media.operation-slice.list-projects.v1";
    static final String CREATE_PROJECT_SCOPE = "media.operation-slice.create-project.v1";
    static final String BEGIN_UPLOAD_SCOPE = "media.operation-slice.begin-upload.v1";
    static final String APPEND_UPLOAD_CHUNK_SCOPE = "media.operation-slice.append-upload-chunk.v1";
    static final String COMPLETE_UPLOAD_SCOPE = "media.operation-slice.complete-upload.v1";
    static final String SUBMIT_JOB_SCOPE = "media.operation-slice.submit-job.v1";
    static final String CANONICAL_JOB_SUBMIT_SCOPE = "media.operation.job.submit.v1";
    static final String OPEN_STREAM_SCOPE = "media.operation.stream-session.v1";
    static final String PROJECT_TIMELINE_READ_SCOPE = "media.operation.project-timeline.read.v1";
    static final String PROJECT_TIMELINE_WRITE_SCOPE = "media.operation.project-timeline.write.v1";
    static final String PROJECT_RENDER_SCOPE = "media.operation.action.submit-render.v1";
    // Product operation scopes are separate from begin/append/complete-upload authority. The runtime requests only
    // these exact scopes before producer work; Shared must still return a current explicit grant for each one.
    static final String ARTIFACT_DERIVE_SCOPE = "media.operation.artifact.derive.v1";
    static final String TRANSCRIPTION_SUBMISSION_SCOPE = "media.operation.transcription-submission.v1";
    static final String SYNTHESIS_SCOPE = "media.operation.synthesis.v1";
    static final String CAPTION_DRAFT_WRITE_SCOPE = "media.operation.caption-draft-write.v1";
    static final String CAPTION_VERSION_WRITE_SCOPE = "media.operation.caption-version-write.v1";
    static final String VISION_ANALYSIS_SCOPE = "media.operation.vision-analysis.v1";
    static final String MULTIMODAL_ANALYSIS_SCOPE = "media.operation.multimodal-analysis.v1";
    static final String LIFECYCLE_PROJECTION_APPLY_SCOPE =
            MediaNativeLifecycleFeedContracts.LIFECYCLE_PROJECTION_APPLY_SCOPE;
    private static final Duration MAX_CHECK_AGE = Duration.ofSeconds(30);
    private static final Duration ALLOWED_CLOCK_SKEW = Duration.ofSeconds(5);
    private static final Duration MIN_CONTINUATION_LIFETIME = Duration.ofSeconds(30);
    private static final Duration MAX_CONTINUATION_LIFETIME = Duration.ofSeconds(300);

    private final IdentityContinuationGateway gateway;
    private final Clock clock;
    private final SecureRandom random;

    MediaSharedWorkspaceMembership(IdentityContinuationGateway gateway, Clock clock) {
        this(gateway, clock, new SecureRandom());
    }

    MediaSharedWorkspaceMembership(IdentityContinuationGateway gateway, Clock clock, SecureRandom random) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
    }

    boolean ready() {
        try { return gateway.isEnabled(); }
        catch (RuntimeException unavailable) { return false; }
    }

    Optional<CurrentWorkspaceMembership> checkSelectedWorkspace(
            HttpExchange exchange, String selectedWorkspaceId) {
        SelectionCheckResult result = checkSelectedWorkspaceResult(exchange, selectedWorkspaceId);
        return result instanceof SelectionAllowed allowed ? Optional.of(allowed.membership()) : Optional.empty();
    }

    SelectionCheckResult checkSelectedWorkspaceResult(HttpExchange exchange, String selectedWorkspaceId) {
        MediaSecurityFilter.VerifiedOidcBearer credential = exchange == null
                ? null : MediaSecurityFilter.verifiedOidcBearer(exchange);
        if (!gateway.isEnabled() || credential == null || credential.identityEpoch() == null
                || !validWorkspace(selectedWorkspaceId)) {
            return new SelectionUnavailable();
        }
        VerifiedIdentity identity = credential.identity();
        if (identity.assurance() != AssuranceSource.OIDC_VERIFIED || identity.tenantId().isBlank()
                || credential.token().isBlank()) {
            return new SelectionUnavailable();
        }

        Instant startedAt = clock.instant();
        byte[] nonceBytes = new byte[32];
        random.nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        String requestId = UUID.randomUUID().toString();
        AuthGatewayClient.ContinuationCreateRequest request;
        try {
            request = new AuthGatewayClient.ContinuationCreateRequest(requestId, nonce, selectedWorkspaceId,
                    List.of(LIST_PROJECTS_SCOPE), RETURN_TARGET);
        } catch (IllegalArgumentException invalid) {
            return new SelectionUnavailable();
        }

        final Optional<AuthGatewayClient.ContinuationChallenge> challengeResult;
        try { challengeResult = gateway.createContinuation(request); }
        catch (RuntimeException unavailable) { return new SelectionUnavailable(); }
        if (challengeResult.isEmpty()) return new SelectionUnavailable();
        AuthGatewayClient.ContinuationChallenge challenge = challengeResult.orElseThrow();
        Instant now = clock.instant();
        if (!requestId.equals(challenge.requestId()) || !RETURN_TARGET.equals(challenge.returnTargetRef())
                || challenge.state() != AuthGatewayClient.ContinuationState.PENDING
                || !challenge.expiresAt().isAfter(now)
                || challenge.expiresAt().isBefore(startedAt.plus(MIN_CONTINUATION_LIFETIME)
                        .minus(ALLOWED_CLOCK_SKEW))
                || challenge.expiresAt().isAfter(startedAt.plus(MAX_CONTINUATION_LIFETIME)
                        .plus(ALLOWED_CLOCK_SKEW))) {
            return new SelectionUnavailable();
        }

        final Optional<AuthGatewayClient.ContinuationOutcome> completed;
        try {
            completed = gateway.completeContinuation(
                    challenge.continuationId(), requestId, nonce, credential.token(), identity.tenantId());
        } catch (RuntimeException unavailable) { return new SelectionUnavailable(); }
        if (completed.isPresent()) {
            AuthGatewayClient.ContinuationOutcome completion = completed.orElseThrow();
            if (!matchesChallenge(completion, challenge, requestId)) return new SelectionUnavailable();
            if (completion.decision() == AuthGatewayClient.MembershipDecision.ALLOWED
                    && !matchesAllowed(completion, challenge, requestId, startedAt)) return new SelectionUnavailable();
        }

        Instant readStartedAt = clock.instant();
        final Optional<AuthGatewayClient.ContinuationOutcome> readback;
        try {
            readback = gateway.readContinuation(challenge.continuationId(), credential.token(), identity.tenantId());
        } catch (RuntimeException unavailable) { return new SelectionUnavailable(); }
        if (readback.isEmpty()) return new SelectionUnavailable();
        AuthGatewayClient.ContinuationOutcome current = readback.orElseThrow();
        if (!matchesChallenge(current, challenge, requestId)
                || (completed.isPresent() && completed.orElseThrow().receiptId() != null
                && !Objects.equals(completed.orElseThrow().receiptId(), current.receiptId()))) {
            return new SelectionUnavailable();
        }
        if (current.decision() == AuthGatewayClient.MembershipDecision.DENIED) {
            boolean completionAgrees = completed.isEmpty()
                    || completed.orElseThrow().decision() == AuthGatewayClient.MembershipDecision.DENIED;
            return completionAgrees && matchesDenied(current, challenge, requestId)
                    ? new SelectionDenied() : new SelectionUnavailable();
        }
        if (current.decision() != AuthGatewayClient.MembershipDecision.ALLOWED
                || !matchesAllowed(current, challenge, requestId, readStartedAt)
                || (completed.isPresent()
                && completed.orElseThrow().completionState() == AuthGatewayClient.ContinuationState.COMPLETED
                && completed.orElseThrow().decision() != AuthGatewayClient.MembershipDecision.ALLOWED)) {
            return new SelectionUnavailable();
        }
        return new SelectionAllowed(new CurrentWorkspaceMembership(identity.tenantId(), identity.principalId(),
                credential.identityEpoch(), selectedWorkspaceId, RETURN_TARGET, LIST_PROJECTS_SCOPE, current.receiptId(),
                current.membershipRevision(), current.checkedAt(), current.membershipExpiresAt(), clock));
    }

    /** Resolves current membership directly when an existing continuation has expired or was discarded. */
    Optional<ResolvedWorkspaceMembership> resolveCurrentSelectedWorkspace(
            HttpExchange exchange, String selectedWorkspaceId) {
        DirectResolutionResult result = resolveCurrentSelectedWorkspaceResult(exchange, selectedWorkspaceId);
        return result instanceof DirectResolutionAllowed allowed ? Optional.of(allowed.membership()) : Optional.empty();
    }

    DirectResolutionResult resolveCurrentSelectedWorkspaceResult(
            HttpExchange exchange, String selectedWorkspaceId) {
        return resolveCurrentSelectedWorkspaceResult(exchange, selectedWorkspaceId, LIST_PROJECTS_SCOPE);
    }

    /** Resolves current membership for one server-selected operation scope and retained workspace. */
    DirectResolutionResult resolveCurrentSelectedWorkspaceResult(
            HttpExchange exchange, String selectedWorkspaceId, String operationScope) {
        return resolveCurrentSelectedWorkspaceResult(exchange, selectedWorkspaceId, operationScope, null);
    }

    /** Resolves current membership with a provider request timeout clamped to the caller's monotonic budget. */
    DirectResolutionResult resolveCurrentSelectedWorkspaceResult(
            HttpExchange exchange, String selectedWorkspaceId, String operationScope,
            MediaOperationDeadline deadline) {
        return resolveCurrentSelectedWorkspaceResult(exchange, selectedWorkspaceId, operationScope, deadline, null);
    }

    DirectResolutionResult resolveCurrentSelectedWorkspaceResult(
            HttpExchange exchange, String selectedWorkspaceId, String operationScope,
            MediaOperationDeadline deadline, MediaTranscodeAdmissionMetrics metrics) {
        MediaSecurityFilter.VerifiedOidcBearer credential = exchange == null
                ? null : MediaSecurityFilter.verifiedOidcBearer(exchange);
        return resolveCurrentSelectedWorkspaceResult(credential, selectedWorkspaceId, operationScope, deadline, metrics);
    }

    DirectResolutionResult resolveCurrentSelectedWorkspaceResult(
            MediaSecurityFilter.VerifiedOidcBearer credential, String selectedWorkspaceId, String operationScope,
            MediaOperationDeadline deadline) {
        return resolveCurrentSelectedWorkspaceResult(credential, selectedWorkspaceId, operationScope, deadline, null);
    }

    private DirectResolutionResult resolveCurrentSelectedWorkspaceResult(
            MediaSecurityFilter.VerifiedOidcBearer credential, String selectedWorkspaceId, String operationScope,
            MediaOperationDeadline deadline, MediaTranscodeAdmissionMetrics metrics) {
        if (deadline != null) deadline.requireRemainingNanos();
        if (!gateway.isEnabled() || credential == null || credential.identityEpoch() == null
                || !validWorkspace(selectedWorkspaceId) || !supportedOperationScope(operationScope)) {
            return new DirectResolutionUnavailable();
        }
        VerifiedIdentity identity = credential.identity();
        if (identity.assurance() != AssuranceSource.OIDC_VERIFIED || identity.tenantId().isBlank()
                || identity.principalId().isBlank() || credential.token().isBlank()) {
            return new DirectResolutionUnavailable();
        }

        Instant startedAt = clock.instant();
        AuthGatewayClient.WorkspaceMembershipResolveRequest request;
        try {
            request = new AuthGatewayClient.WorkspaceMembershipResolveRequest(
                    selectedWorkspaceId, List.of(operationScope));
        } catch (IllegalArgumentException invalid) {
            return new DirectResolutionUnavailable();
        }
        final Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome> result;
        try {
            java.util.function.Supplier<Optional<AuthGatewayClient.WorkspaceMembershipResolutionOutcome>> resolve = () ->
                    deadline == null
                            ? gateway.resolveMembership(request, credential.token(), identity.tenantId())
                            : gateway.resolveMembership(request, credential.token(), identity.tenantId(),
                                    deadline.requireRemainingDuration());
            // Measures the client call, including HTTP, response decoding and Shared's work.
            // Local membership validation remains in the enclosing workspace-authority stage.
            result = metrics == null ? resolve.get()
                    : metrics.measure(MediaTranscodeAdmissionMetrics.Stage.AUTH_GATEWAY_ROUND_TRIP, resolve);
        } catch (RuntimeException unavailable) { return new DirectResolutionUnavailable(); }
        if (deadline != null) {
            try { deadline.requireRemainingNanos(); }
            catch (MediaOperationDeadline.DeadlineExceededException expired) {
                return new DirectResolutionUnavailable();
            }
        }
        if (result.isEmpty()) return new DirectResolutionUnavailable();
        AuthGatewayClient.WorkspaceMembershipResolutionOutcome outcome = result.orElseThrow();
        if (outcome.decision() == AuthGatewayClient.MembershipDecision.DENIED) {
            return new DirectResolutionDenied();
        }
        Instant now = clock.instant();
        if (outcome.decision() != AuthGatewayClient.MembershipDecision.ALLOWED
                || !outcome.grantedScopes().containsAll(request.requestedScopes())
                || outcome.membershipRevision() == null || outcome.membershipRevision().isBlank()
                || outcome.checkedAt() == null
                || outcome.checkedAt().isBefore(startedAt.minus(ALLOWED_CLOCK_SKEW))
                || outcome.checkedAt().isAfter(now.plus(ALLOWED_CLOCK_SKEW))
                || outcome.checkedAt().plus(MAX_CHECK_AGE).isBefore(now)
                || outcome.membershipExpiresAt() == null || !outcome.membershipExpiresAt().isAfter(now)) {
            return new DirectResolutionUnavailable();
        }
        return new DirectResolutionAllowed(new ResolvedWorkspaceMembership(identity.tenantId(), identity.principalId(),
                credential.identityEpoch(), selectedWorkspaceId, operationScope,
                outcome.membershipRevision(), outcome.checkedAt(),
                outcome.membershipExpiresAt(), clock));
    }

    private static boolean supportedOperationScope(String operationScope) {
        return LIST_PROJECTS_SCOPE.equals(operationScope)
                || CREATE_PROJECT_SCOPE.equals(operationScope)
                || BEGIN_UPLOAD_SCOPE.equals(operationScope)
                || APPEND_UPLOAD_CHUNK_SCOPE.equals(operationScope)
                || COMPLETE_UPLOAD_SCOPE.equals(operationScope)
                || SUBMIT_JOB_SCOPE.equals(operationScope)
                || CANONICAL_JOB_SUBMIT_SCOPE.equals(operationScope)
                || OPEN_STREAM_SCOPE.equals(operationScope)
                || PROJECT_TIMELINE_READ_SCOPE.equals(operationScope)
                || PROJECT_TIMELINE_WRITE_SCOPE.equals(operationScope)
                || PROJECT_RENDER_SCOPE.equals(operationScope)
                || ARTIFACT_DERIVE_SCOPE.equals(operationScope)
                || TRANSCRIPTION_SUBMISSION_SCOPE.equals(operationScope)
                || SYNTHESIS_SCOPE.equals(operationScope)
                || CAPTION_DRAFT_WRITE_SCOPE.equals(operationScope)
                || CAPTION_VERSION_WRITE_SCOPE.equals(operationScope)
                || VISION_ANALYSIS_SCOPE.equals(operationScope)
                || MULTIMODAL_ANALYSIS_SCOPE.equals(operationScope)
                || LIFECYCLE_PROJECTION_APPLY_SCOPE.equals(operationScope)
                || java.util.Arrays.stream(Operation.values())
                        .anyMatch(operation -> operation.membershipScope().equals(operationScope));
    }

    private boolean matchesAllowed(
            AuthGatewayClient.ContinuationOutcome outcome,
            AuthGatewayClient.ContinuationChallenge challenge,
            String requestId,
            Instant minimumCheckTime) {
        Instant now = clock.instant();
        return matchesChallenge(outcome, challenge, requestId)
                && outcome.completionState() == AuthGatewayClient.ContinuationState.COMPLETED
                && outcome.decision() == AuthGatewayClient.MembershipDecision.ALLOWED
                && outcome.grantedScopes().contains(LIST_PROJECTS_SCOPE)
                && outcome.receiptId() != null && !outcome.receiptId().isBlank()
                && outcome.membershipRevision() != null && !outcome.membershipRevision().isBlank()
                && outcome.checkedAt() != null
                && !outcome.checkedAt().isBefore(minimumCheckTime.minus(ALLOWED_CLOCK_SKEW))
                && !outcome.checkedAt().isAfter(now.plus(ALLOWED_CLOCK_SKEW))
                && !outcome.checkedAt().plus(MAX_CHECK_AGE).isBefore(now)
                && outcome.membershipExpiresAt() != null && outcome.membershipExpiresAt().isAfter(now)
                && outcome.continuationExpiresAt().isAfter(now)
                && challenge.expiresAt().isAfter(now);
    }

    private boolean matchesDenied(AuthGatewayClient.ContinuationOutcome outcome,
            AuthGatewayClient.ContinuationChallenge challenge, String requestId) {
        Instant now = clock.instant();
        return matchesChallenge(outcome, challenge, requestId)
                && outcome.completionState() == AuthGatewayClient.ContinuationState.COMPLETED
                && outcome.decision() == AuthGatewayClient.MembershipDecision.DENIED
                && outcome.receiptId() != null && !outcome.receiptId().isBlank()
                && outcome.continuationExpiresAt().isAfter(now)
                && challenge.expiresAt().isAfter(now);
    }

    private static boolean matchesChallenge(AuthGatewayClient.ContinuationOutcome outcome,
            AuthGatewayClient.ContinuationChallenge challenge, String requestId) {
        return challenge.continuationId().equals(outcome.continuationId())
                && requestId.equals(outcome.requestId())
                && RETURN_TARGET.equals(outcome.returnTargetRef());
    }

    private static boolean validWorkspace(String workspaceId) {
        return workspaceId != null && !workspaceId.isBlank() && workspaceId.equals(workspaceId.strip())
                && workspaceId.length() <= 128 && workspaceId.chars().noneMatch(Character::isISOControl);
    }

    sealed interface SelectionCheckResult permits SelectionAllowed, SelectionDenied, SelectionUnavailable { }
    record SelectionAllowed(CurrentWorkspaceMembership membership) implements SelectionCheckResult { }
    record SelectionDenied() implements SelectionCheckResult { }
    record SelectionUnavailable() implements SelectionCheckResult { }

    sealed interface DirectResolutionResult permits DirectResolutionAllowed, DirectResolutionDenied,
            DirectResolutionUnavailable { }
    record DirectResolutionAllowed(ResolvedWorkspaceMembership membership) implements DirectResolutionResult { }
    record DirectResolutionDenied() implements DirectResolutionResult { }
    record DirectResolutionUnavailable() implements DirectResolutionResult { }

    /** One-shot evidence bound to the exact identity, workspace, return target and operation scope. */
    static final class CurrentWorkspaceMembership {
        private final String tenantId;
        private final String principalId;
        private final Long identityEpoch;
        private final String workspaceId;
        private final String returnTargetRef;
        private final String operationScope;
        private final String receiptId;
        private final String membershipRevision;
        private final Instant checkedAt;
        private final Instant membershipExpiresAt;
        private final Clock clock;
        private final AtomicBoolean consumed = new AtomicBoolean();

        private CurrentWorkspaceMembership(
                String tenantId, String principalId, Long identityEpoch, String workspaceId, String returnTargetRef,
                String operationScope, String receiptId, String membershipRevision, Instant checkedAt,
                Instant membershipExpiresAt, Clock clock) {
            this.tenantId = tenantId;
            this.principalId = principalId;
            this.identityEpoch = identityEpoch;
            this.workspaceId = workspaceId;
            this.returnTargetRef = returnTargetRef;
            this.operationScope = operationScope;
            this.receiptId = receiptId;
            this.membershipRevision = membershipRevision;
            this.checkedAt = checkedAt;
            this.membershipExpiresAt = membershipExpiresAt;
            this.clock = clock;
        }

        boolean consumeForProjectList(VerifiedIdentity identity, String selectedWorkspaceId, Long identityEpoch) {
            if (!consumed.compareAndSet(false, true) || identity == null || identityEpoch == null) return false;
            Instant now = clock.instant();
            return identity.assurance() == AssuranceSource.OIDC_VERIFIED
                    && tenantId.equals(identity.tenantId()) && principalId.equals(identity.principalId())
                    && this.identityEpoch.equals(identityEpoch)
                    && workspaceId.equals(selectedWorkspaceId)
                    && RETURN_TARGET.equals(returnTargetRef) && LIST_PROJECTS_SCOPE.equals(operationScope)
                    && checkedAt != null && !checkedAt.isAfter(now.plus(ALLOWED_CLOCK_SKEW))
                    && !checkedAt.plus(MAX_CHECK_AGE).isBefore(now) && membershipExpiresAt.isAfter(now)
                    && receiptId != null && !receiptId.isBlank()
                    && membershipRevision != null && !membershipRevision.isBlank();
        }

        String workspaceId() { return workspaceId; }
        String operationScope() { return operationScope; }
        String membershipRevision() { return membershipRevision; }
        Long identityEpoch() { return identityEpoch; }
        Instant checkedAt() { return checkedAt; }
        Instant membershipExpiresAt() { return membershipExpiresAt; }
        String receiptId() { return receiptId; }

        @Override public String toString() {
            return "CurrentWorkspaceMembership[workspaceId=" + workspaceId + ", operationScope="
                    + operationScope + ", decision=ALLOWED, evidence=redacted]";
        }
    }

    /** One-shot direct-resolution evidence; this intentionally has no continuation receipt or return target. */
    static final class ResolvedWorkspaceMembership {
        private final String tenantId;
        private final String principalId;
        private final Long identityEpoch;
        private final String workspaceId;
        private final String operationScope;
        private final String membershipRevision;
        private final Instant checkedAt;
        private final Instant membershipExpiresAt;
        private final Clock clock;
        private final AtomicBoolean consumed = new AtomicBoolean();

        private ResolvedWorkspaceMembership(
                String tenantId, String principalId, Long identityEpoch, String workspaceId, String operationScope,
                String membershipRevision, Instant checkedAt, Instant membershipExpiresAt, Clock clock) {
            this.tenantId = tenantId;
            this.principalId = principalId;
            this.identityEpoch = identityEpoch;
            this.workspaceId = workspaceId;
            this.operationScope = operationScope;
            this.membershipRevision = membershipRevision;
            this.checkedAt = checkedAt;
            this.membershipExpiresAt = membershipExpiresAt;
            this.clock = clock;
        }

        boolean consumeForProjectList(VerifiedIdentity identity, String selectedWorkspaceId, Long identityEpoch) {
            return consumeForOperation(identity, selectedWorkspaceId, identityEpoch, LIST_PROJECTS_SCOPE);
        }

        boolean consumeForOperation(VerifiedIdentity identity, String selectedWorkspaceId, Long identityEpoch,
                                    String expectedOperationScope) {
            if (!consumed.compareAndSet(false, true) || identity == null || identityEpoch == null) return false;
            Instant now = clock.instant();
            return identity.assurance() == AssuranceSource.OIDC_VERIFIED
                    && tenantId.equals(identity.tenantId()) && principalId.equals(identity.principalId())
                    && this.identityEpoch.equals(identityEpoch)
                    && workspaceId.equals(selectedWorkspaceId)
                    && operationScope.equals(expectedOperationScope)
                    && checkedAt != null && !checkedAt.isAfter(now.plus(ALLOWED_CLOCK_SKEW))
                    && !checkedAt.plus(MAX_CHECK_AGE).isBefore(now) && membershipExpiresAt.isAfter(now)
                    && membershipRevision != null && !membershipRevision.isBlank();
        }

        String workspaceId() { return workspaceId; }
        String operationScope() { return operationScope; }
        String membershipRevision() { return membershipRevision; }
        Long identityEpoch() { return identityEpoch; }
        Instant checkedAt() { return checkedAt; }
        Instant membershipExpiresAt() { return membershipExpiresAt; }

        @Override public String toString() {
            return "ResolvedWorkspaceMembership[workspaceId=" + workspaceId + ", operationScope="
                    + operationScope + ", decision=ALLOWED, evidence=redacted]";
        }
    }
}
