package com.ghatana.audio.video.common.platform;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Narrow Shared Auth Gateway contract for one user-authorized Media job attempt. */
public interface WorkloadDelegationGateway {
    enum Decision { ALLOWED, DENIED, CONFLICT, EXPIRED }

    /** Expected identity fields are assertions only; Shared derives authority from the verified user bearer. */
    record CreateRequest(
            String expectedTenantId,
            String expectedPrincipalId,
            String workspaceId,
            String operationRef,
            int operationVersion,
            String operationScope,
            String jobId,
            int attempt,
            Instant expiresAt) {
        public CreateRequest {
            if (!bounded(expectedTenantId, 128) || !bounded(expectedPrincipalId, 256)
                    || !bounded(workspaceId, 128) || operationRef == null
                    || !operationRef.matches("media\\.operation\\.[A-Za-z0-9._:-]{1,192}")
                    || operationVersion < 1 || !bounded(operationScope, 128)
                    || !operationScope.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || !bounded(jobId, 128) || attempt < 1 || expiresAt == null) {
                throw new IllegalArgumentException("Invalid workload delegation create request");
            }
        }
    }

    /** Exact attempt binding used for a fresh Shared recheck before an effect boundary. */
    record ResolveRequest(
            String expectedTenantId,
            String expectedPrincipalId,
            String expectedWorkspaceId,
            String delegationRef,
            String jobId,
            int attempt,
            String operationRef,
            int operationVersion,
            String operationScope) {
        public ResolveRequest {
            if (!bounded(expectedTenantId, 128) || !bounded(expectedPrincipalId, 256)
                    || !bounded(expectedWorkspaceId, 128)
                    || !bounded(delegationRef, 256) || delegationRef.length() < 16 || !bounded(jobId, 128)
                    || attempt < 1 || operationRef == null
                    || !operationRef.matches("media\\.operation\\.[A-Za-z0-9._:-]{1,192}")
                    || operationVersion < 1 || !bounded(operationScope, 128)
                    || !operationScope.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
                throw new IllegalArgumentException("Invalid workload delegation resolve request");
            }
        }
    }

    /** Empty result means unavailable/indeterminate; callers must not dispatch on it. */
    record Outcome(
            Decision decision,
            String delegationRef,
            String jobId,
            int attempt,
            String operationRef,
            int operationVersion,
            String operationScope,
            String membershipRevision,
            Instant checkedAt,
            Instant expiresAt) {
        public Outcome {
            Objects.requireNonNull(decision, "decision");
            if (decision == Decision.ALLOWED) {
                if (!bounded(delegationRef, 256) || delegationRef.length() < 16 || !bounded(jobId, 128)
                        || attempt < 1 || operationRef == null
                        || !operationRef.matches("media\\.operation\\.[A-Za-z0-9._:-]{1,192}")
                        || operationVersion < 1 || !bounded(operationScope, 128)
                        || !operationScope.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                        || !bounded(membershipRevision, 256) || checkedAt == null || expiresAt == null
                        || !expiresAt.isAfter(checkedAt)) {
                    throw new IllegalArgumentException("Incomplete ALLOWED workload delegation outcome");
                }
            } else if (delegationRef != null || jobId != null || attempt != 0 || operationRef != null
                    || operationVersion != 0 || operationScope != null || membershipRevision != null
                    || checkedAt != null || expiresAt != null) {
                throw new IllegalArgumentException("Non-ALLOWED workload delegation contains evidence");
            }
        }

        public static Outcome denied(Decision decision) {
            if (decision != Decision.DENIED && decision != Decision.CONFLICT && decision != Decision.EXPIRED) {
                throw new IllegalArgumentException("decision must be a denial, conflict, or expiry");
            }
            return new Outcome(decision, null, null, 0, null, 0, null, null, null, null);
        }

        public boolean matches(CreateRequest request) {
            return decision == Decision.ALLOWED && request != null
                    && request.operationRef().equals(operationRef)
                    && request.operationVersion() == operationVersion
                    && request.operationScope().equals(operationScope)
                    && request.jobId().equals(jobId) && request.attempt() == attempt
                    && !expiresAt.isAfter(request.expiresAt());
        }

        public boolean matches(ResolveRequest request) {
            return decision == Decision.ALLOWED && request != null
                    && request.delegationRef().equals(delegationRef)
                    && request.jobId().equals(jobId) && request.attempt() == attempt
                    && request.operationRef().equals(operationRef)
                    && request.operationVersion() == operationVersion
                    && request.operationScope().equals(operationScope);
        }
    }

    boolean isEnabled();

    /** User token is used for this call only and must never be retained by an implementation. */
    Optional<Outcome> create(CreateRequest request, String userBearerToken);

    /** Worker token is independently verified by Shared and is never a user identity substitute. */
    Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken);

    private static boolean bounded(String value, int maximumLength) {
        return value != null && !value.isBlank() && value.equals(value.strip()) && value.length() <= maximumLength
                && value.chars().noneMatch(Character::isISOControl);
    }
}
