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

/** Evaluates current Shared Media policy for an exact principal-owned consent mutation. */
final class MediaSharedConsentPolicy {
    static final String TARGET_TYPE = "MEDIA_CONSENT";
    private static final Duration DECISION_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration MAX_DECISION_AGE = Duration.ofSeconds(30);
    private static final Duration ALLOWED_CLOCK_SKEW = Duration.ofSeconds(5);

    record Authorization(String policyVersion, String decisionId) {
        Authorization {
            if (policyVersion == null || policyVersion.isBlank()
                    || decisionId == null || decisionId.isBlank()) {
                throw new IllegalArgumentException("Current consent authorization is incomplete");
            }
        }
    }

    static final class DeniedException extends SecurityException {
        DeniedException() { super("Current Media policy does not allow this consent mutation"); }
    }

    static final class UnavailableException extends RuntimeException {
        UnavailableException() { super("Current Media consent policy could not be verified"); }
        UnavailableException(Throwable cause) { super("Current Media consent policy could not be verified", cause); }
    }

    private final MediaSharedPolicyRuntime policyRuntime;
    private final Clock clock;

    MediaSharedConsentPolicy(MediaSharedPolicyRuntime policyRuntime, Clock clock) {
        this.policyRuntime = policyRuntime;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    Authorization authorize(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
            String operationRef,
            String permission,
            String targetId,
            String requestId,
            Map<String, String> operationFacts) {
        Objects.requireNonNull(actor, "actor");
        if (!actor.idpVerified()) {
            throw new UnavailableException();
        }
        String normalizedOperation = required(operationRef, "operationRef");
        String normalizedPermission = required(permission, "permission");
        String normalizedTarget = required(targetId, "targetId");
        String normalizedRequest = required(requestId, "requestId");
        if (policyRuntime == null || !policyRuntime.ready()) throw new UnavailableException();
        String pinnedVersion = policyRuntime.policyVersion();
        if (pinnedVersion == null || pinnedVersion.isBlank()
                || !pinnedVersion.equals(policyRuntime.snapshot().version())) {
            throw new UnavailableException();
        }
        PolicyEvaluationRequest request = request(actor, normalizedOperation, normalizedPermission,
                normalizedTarget, normalizedRequest, pinnedVersion, operationFacts);
        final PolicyDecisionRecord decision;
        try {
            var stage = policyRuntime.engine().evaluate(request);
            if (stage == null) throw new UnavailableException();
            decision = stage.toCompletableFuture().get(DECISION_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new UnavailableException(interrupted);
        } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
            if (unavailable instanceof UnavailableException exception) throw exception;
            throw new UnavailableException(unavailable);
        }
        if (!matchesCurrentDecision(decision, request, pinnedVersion)) throw new UnavailableException();
        if (decision.outcome() == PolicyDecisionOutcome.DENY) {
            if (decision.policyRefsApplied().isEmpty() || decision.matchedRules().isEmpty()) {
                throw new UnavailableException();
            }
            throw new DeniedException();
        }
        if (decision.outcome() != PolicyDecisionOutcome.ALLOW || !decision.isAuthoritative()
                || decision.policyRefsApplied().isEmpty() || decision.matchedRules().isEmpty()) {
            throw new UnavailableException();
        }
        if (!policyRuntime.ready() || !pinnedVersion.equals(policyRuntime.policyVersion())
                || !pinnedVersion.equals(policyRuntime.snapshot().version())) {
            throw new UnavailableException();
        }
        return new Authorization(pinnedVersion, decision.decisionId());
    }

    private static PolicyEvaluationRequest request(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal actor,
            String operationRef,
            String permission,
            String targetId,
            String requestId,
            String policyVersion,
            Map<String, String> operationFacts) {
        PrincipalIdentity principal = new PrincipalIdentity(actor.tenantId(), actor.principalId(), null,
                Set.of(), actor.authenticatedAt());
        java.util.LinkedHashMap<String, String> attributes = new java.util.LinkedHashMap<>();
        attributes.put("actorPrincipalId", actor.principalId());
        attributes.put("operation", operationRef);
        attributes.put("policyTargetType", TARGET_TYPE);
        attributes.put("policyTargetId", targetId);
        attributes.put("permission", permission);
        attributes.put("requestId", requestId);
        if (operationFacts != null) operationFacts.forEach((key, value) -> {
            if (key == null || key.isBlank() || value == null || value.isBlank()) {
                throw new IllegalArgumentException("Consent policy facts must be nonempty");
            }
            attributes.put(key, value);
        });
        String correlationId = requestId;
        return PolicyEvaluationRequest.builder()
                .principalId(actor.principalId())
                .tenantId(actor.tenantId())
                .actionClass("WRITE_IRREVERSIBLE")
                .targetType(TARGET_TYPE)
                .targetId(targetId)
                .criticality("HIGH")
                .reversibility("IRREVERSIBLE")
                .attributes(Map.copyOf(attributes))
                .policyVersion(policyVersion)
                .correlationId(correlationId)
                .verifiedContext(VerifiedPolicyContext.from(principal, correlationId))
                .build();
    }

    private boolean matchesCurrentDecision(
            PolicyDecisionRecord decision, PolicyEvaluationRequest request, String pinnedVersion) {
        if (decision == null || decision.decisionId() == null || decision.decisionId().isBlank()
                || !pinnedVersion.equals(request.policyVersion())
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

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim();
    }
}
