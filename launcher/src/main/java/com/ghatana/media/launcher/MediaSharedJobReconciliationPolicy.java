package com.ghatana.media.launcher;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.security.identity.PrincipalIdentity;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Resolves fresh Shared policy for one exact recovered-output package finalization. */
final class MediaSharedJobReconciliationPolicy {
    static final String OPERATION = "media.operation-slice.reconcile-job-outcome";
    static final String PERMISSION = "media:job:reconcile";
    static final String TARGET_TYPE = "MEDIA_JOB";
    static final String PURPOSE = "recovered-output package-finalization purpose";

    private static final Duration EVALUATION_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration MAX_DECISION_AGE = Duration.ofSeconds(30);
    private static final Duration ALLOWED_CLOCK_SKEW = Duration.ofSeconds(5);
    private static final java.util.regex.Pattern CORRELATION_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~:-]{0,127}");

    record Authorization(String policyVersion, String decisionId) {
        Authorization {
            if (policyVersion == null || policyVersion.isBlank()
                    || decisionId == null || decisionId.isBlank()) {
                throw new IllegalArgumentException("Current job reconciliation authorization is incomplete");
            }
        }
    }

    static final class DeniedException extends SecurityException {
        DeniedException() {
            super("Current Media policy does not allow recovered-output package finalization for this job");
        }
    }

    static final class UnavailableException extends RuntimeException {
        UnavailableException() {
            super("Current Media job reconciliation policy is unavailable or cannot be verified");
        }

        UnavailableException(Throwable cause) {
            super("Current Media job reconciliation policy is unavailable or cannot be verified", cause);
        }
    }

    private final MediaSharedPolicyRuntime policyRuntime;
    private final Clock clock;

    MediaSharedJobReconciliationPolicy(MediaSharedPolicyRuntime policyRuntime, Clock clock) {
        this.policyRuntime = policyRuntime;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Resolves current authority for the authenticated actor and exact job. The optional expected version pins
     * rechecks to the same owner-provisioned policy snapshot used at command admission.
     */
    Authorization requireCurrent(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String jobId,
            String correlationId,
            String expectedPolicyVersion) {
        Objects.requireNonNull(authenticated, "authenticated");
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("Reconciliation jobId must be an opaque job ID");
        }
        if (correlationId == null || !CORRELATION_ID.matcher(correlationId).matches()) {
            throw new IllegalArgumentException("Reconciliation correlationId must be an opaque request ID");
        }
        if (policyRuntime == null || !policyRuntime.ready()) throw new UnavailableException();

        String pinnedVersion = policyRuntime.policyVersion();
        if (pinnedVersion == null || pinnedVersion.isBlank()
                || !pinnedVersion.equals(policyRuntime.snapshot().version())
                || (expectedPolicyVersion != null && !expectedPolicyVersion.equals(pinnedVersion))) {
            throw new UnavailableException();
        }

        PolicyEvaluationRequest request = request(authenticated, jobId, correlationId, pinnedVersion);
        final PolicyDecisionRecord decision;
        try {
            var result = policyRuntime.engine().evaluate(request);
            if (result == null) throw new UnavailableException();
            decision = result.toCompletableFuture().get(EVALUATION_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new UnavailableException(interrupted);
        } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
            if (unavailable instanceof UnavailableException exception) throw exception;
            throw new UnavailableException(unavailable);
        }

        if (!matchesCurrentDecision(decision, request, pinnedVersion)) throw new UnavailableException();
        if (decision.outcome() == PolicyDecisionOutcome.DENY) throw new DeniedException();
        if (decision.outcome() != PolicyDecisionOutcome.ALLOW || !decision.isAuthoritative()) {
            throw new UnavailableException();
        }
        if (!policyRuntime.ready() || !pinnedVersion.equals(policyRuntime.policyVersion())
                || !pinnedVersion.equals(policyRuntime.snapshot().version())) {
            throw new UnavailableException();
        }
        return new Authorization(pinnedVersion, decision.decisionId());
    }

    private PolicyEvaluationRequest request(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
            String jobId,
            String correlationId,
            String policyVersion) {
        PrincipalIdentity principal = new PrincipalIdentity(authenticated.tenantId(), authenticated.principalId(),
                null, Set.of(), authenticated.authenticatedAt());
        Map<String, String> attributes = Map.of(
                "actorPrincipalId", authenticated.principalId(),
                "operation", OPERATION,
                "policyTargetType", TARGET_TYPE,
                "policyTargetId", jobId,
                "jobId", jobId,
                "permission", PERMISSION,
                "purpose", PURPOSE);
        return PolicyEvaluationRequest.builder()
                .principalId(authenticated.principalId())
                .tenantId(authenticated.tenantId())
                .actionClass("WRITE_IRREVERSIBLE")
                .targetType(TARGET_TYPE)
                .targetId(jobId)
                .criticality("HIGH")
                .reversibility("IRREVERSIBLE")
                .attributes(attributes)
                .policyVersion(policyVersion)
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(principal, correlationId))
                .build();
    }

    private boolean matchesCurrentDecision(
            PolicyDecisionRecord decision, PolicyEvaluationRequest request, String pinnedVersion) {
        if (decision == null || decision.decisionId() == null || decision.decisionId().isBlank()
                || !pinnedVersion.equals(decision.policyVersion())
                || decision.decidedAt() == null
                || decision.decidedAt().isAfter(clock.instant().plus(ALLOWED_CLOCK_SKEW))
                || decision.decidedAt().plus(MAX_DECISION_AGE).isBefore(clock.instant())
                || (decision.expiresAt() != null && !decision.expiresAt().isAfter(clock.instant()))) {
            return false;
        }
        var context = decision.context();
        return context != null && context.isTrusted()
                && request.principalId().equals(context.principalId())
                && request.tenantId().equals(context.tenantId())
                && request.actionClass().equals(context.actionClass())
                && request.targetType().equals(context.targetType())
                && Objects.equals(request.targetId(), context.targetId())
                && Objects.equals(request.toolId(), context.toolId())
                && request.criticality().equals(context.criticality())
                && request.reversibility().equals(context.reversibility())
                && request.attributes().equals(context.attributes())
                && Objects.equals(request.correlationId(), context.correlationId())
                && Objects.equals(request.verifiedContext(), context.verifiedContext());
    }
}
