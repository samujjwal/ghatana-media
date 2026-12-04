package com.ghatana.media.launcher;

import com.ghatana.governance.PolicyDecisionOutcome;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEngine;
import com.ghatana.governance.PolicyEvaluationRequest;
import com.ghatana.governance.PolicyReasonCode;
import com.ghatana.governance.VerifiedPolicyContext;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.CanonicalProjectListContext;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListObserved;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListRecord;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListResult;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.ProjectListUnknown;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.VerifiedIdentity;
import com.ghatana.security.identity.PrincipalIdentity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Current per-row READ policy fence for the owner-defined canonical project-list query. */
final class MediaSharedProjectListPolicy {
    private static final String OPERATION = "media.operation-slice.inspect-project";
    private static final String TARGET_TYPE = "MEDIA_PROJECT";
    private static final Duration PAGE_EVALUATION_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MAX_DECISION_AGE = Duration.ofSeconds(30);
    private static final Duration ALLOWED_CLOCK_SKEW = Duration.ofSeconds(5);

    private final MediaSharedPolicyRuntime policyRuntime;
    private final Clock clock;

    MediaSharedProjectListPolicy(MediaSharedPolicyRuntime policyRuntime, Clock clock) {
        this.policyRuntime = policyRuntime;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    ProjectListResult authorizePage(
            VerifiedIdentity identity,
            long identityEpoch,
            CanonicalProjectListContext membership,
            ProjectListResult result) {
        if (!(result instanceof ProjectListObserved observed)) {
            return result instanceof ProjectListUnknown unknown ? unknown : unavailable("QUERY_UNAVAILABLE");
        }
        if (identity == null || identity.assurance() != AssuranceSource.OIDC_VERIFIED
                || membership == null || identityEpoch < 0
                || !identity.tenantId().equals(membership.tenantId())
                || !identity.principalId().equals(membership.principalId())
                || identityEpoch != membership.identityEpoch()
                || !membership.workspaceId().equals(observed.workspaceId())
                || !membership.tenantId().equals(observed.tenantId())
                || !membership.principalId().equals(observed.principalId())) {
            return unavailable("AUTHORITY_UNAVAILABLE");
        }
        if (policyRuntime == null || !policyRuntime.ready()) return unavailable("AUTHORITY_UNAVAILABLE");
        String pagePolicyVersion = policyRuntime.policyVersion();
        if (pagePolicyVersion == null || pagePolicyVersion.isBlank()
                || !pagePolicyVersion.equals(policyRuntime.snapshot().version())) {
            return unavailable("AUTHORITY_UNAVAILABLE");
        }

        List<Evaluation> evaluations = new ArrayList<>(observed.records().size());
        try {
            for (ProjectListRecord row : observed.records()) {
                if (!membership.workspaceId().equals(row.workspaceId())) return unavailable("QUERY_UNAVAILABLE");
                PolicyEvaluationRequest request = request(identity, identityEpoch, membership, row,
                        pagePolicyVersion);
                CompletionStage<PolicyDecisionRecord> stage = policyRuntime.engine().evaluate(request);
                if (stage == null) return unavailable("AUTHORITY_UNAVAILABLE");
                evaluations.add(new Evaluation(row, request, stage.toCompletableFuture()));
            }
        } catch (RuntimeException unavailable) {
            return unavailable("AUTHORITY_UNAVAILABLE");
        }

        try {
            CompletableFuture<?>[] pending = evaluations.stream()
                    .map(Evaluation::future).toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(pending).get(PAGE_EVALUATION_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return unavailable("AUTHORITY_UNAVAILABLE");
        } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
            return unavailable("AUTHORITY_UNAVAILABLE");
        }

        List<ProjectListRecord> visible = new ArrayList<>(observed.records().size());
        for (Evaluation evaluation : evaluations) {
            final PolicyDecisionRecord decision;
            try { decision = evaluation.future().join(); }
            catch (RuntimeException unavailable) { return unavailable("AUTHORITY_UNAVAILABLE"); }
            if (!matchesCurrentDecision(decision, evaluation.request(), pagePolicyVersion)) {
                return unavailable("QUERY_UNAVAILABLE");
            }
            if (decision.outcome() == PolicyDecisionOutcome.ALLOW) {
                if (!decision.isAuthoritative()) return unavailable("QUERY_UNAVAILABLE");
                visible.add(evaluation.row());
            } else if (decision.outcome() != PolicyDecisionOutcome.DENY
                    || !decision.reasonCodes().contains(PolicyReasonCode.POLICY_DENIED)
                    || decision.policyRefsApplied().isEmpty() || decision.matchedRules().isEmpty()) {
                // A no-match DENY is not a current project visibility decision.
                return unavailable("QUERY_UNAVAILABLE");
            }
        }
        if (!policyRuntime.ready() || !pagePolicyVersion.equals(policyRuntime.policyVersion())
                || !pagePolicyVersion.equals(policyRuntime.snapshot().version())) {
            return unavailable("AUTHORITY_UNAVAILABLE");
        }
        return new ProjectListObserved(observed.operationRef(), observed.outcome(), observed.tenantId(),
                observed.principalId(), observed.workspaceId(), observed.queryFingerprint(), observed.snapshotRef(),
                observed.observedAt(), visible, observed.nextPageToken());
    }

    private PolicyEvaluationRequest request(
            VerifiedIdentity identity,
            long identityEpoch,
            CanonicalProjectListContext membership,
            ProjectListRecord row,
            String policyVersion) {
        String correlationId = UUID.randomUUID().toString();
        PrincipalIdentity principal = new PrincipalIdentity(identity.tenantId(), identity.principalId(), null,
                Set.of(), identity.authenticatedAt());
        Map<String, String> attributes = Map.of(
                "actorPrincipalId", identity.principalId(),
                "identityEpoch", Long.toString(identityEpoch),
                "workspaceId", membership.workspaceId(),
                "membershipRevision", membership.membershipRevision(),
                "operation", OPERATION,
                "policyTargetType", TARGET_TYPE,
                "policyTargetId", row.projectId(),
                "headRevisionId", row.headRevisionId());
        return PolicyEvaluationRequest.builder()
                .principalId(identity.principalId())
                .tenantId(identity.tenantId())
                .actionClass("READ")
                .targetType(TARGET_TYPE)
                .targetId(row.projectId())
                .criticality("HIGH")
                .reversibility("REVERSIBLE")
                .attributes(attributes)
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

    private static ProjectListUnknown unavailable(String reason) {
        return new ProjectListUnknown("media.operation-slice.list-projects", "UNKNOWN_OBSERVATION", reason);
    }

    private record Evaluation(
            ProjectListRecord row,
            PolicyEvaluationRequest request,
            CompletableFuture<PolicyDecisionRecord> future) { }
}
