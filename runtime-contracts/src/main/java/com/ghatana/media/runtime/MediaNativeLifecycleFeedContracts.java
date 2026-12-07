package com.ghatana.media.runtime;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Runtime ports and immutable values for tenant/principal-scoped native lifecycle delivery. */
public final class MediaNativeLifecycleFeedContracts {
    private static final int MAX_OPAQUE_TOKEN_LENGTH = 16_384;
    /** Shared membership scope reserved for the installed lifecycle projection consumer effect. */
    public static final String LIFECYCLE_PROJECTION_APPLY_SCOPE =
            "media.operation.lifecycle-events.projection.apply.v1";

    private MediaNativeLifecycleFeedContracts() { }

    public enum Operation {
        FEED_READ("media.http.listMediaLifecycleEvents", "media.operation.lifecycle-events.read.v1"),
        CHECKPOINT_READ("media.http.getMediaLifecycleCheckpoint",
                "media.operation.lifecycle-events.checkpoint.read.v1"),
        CHECKPOINT_ACK("media.http.acknowledgeMediaLifecycleEvents",
                "media.operation.lifecycle-events.checkpoint.ack.v1"),
        TERMINAL_JOB_READBACK("media.http.getMediaJobByLifecycleRef",
                "media.operation.job.lifecycle-ref.read.v1"),
        PROJECTION_APPLY("media.lifecycle.applyProjection", LIFECYCLE_PROJECTION_APPLY_SCOPE);

        private final String operationId;
        private final String membershipScope;
        Operation(String operationId, String membershipScope) {
            this.operationId = operationId;
            this.membershipScope = membershipScope;
        }
        public String operationId() { return operationId; }
        /** Shared workspace-membership scope fixed by the server for this lifecycle endpoint. */
        public String membershipScope() { return membershipScope; }
    }

    public enum AuthorizationStatus { ALLOW, DENY, UNAVAILABLE }

    public record AuthorizationDecision(AuthorizationStatus status, String decisionId) {
        public AuthorizationDecision {
            Objects.requireNonNull(status, "status");
            decisionId = decisionId == null ? "" : decisionId.trim();
            if (status == AuthorizationStatus.ALLOW && decisionId.isBlank()) {
                throw new IllegalArgumentException("an authoritative ALLOW requires its decisionId");
            }
            if (status != AuthorizationStatus.ALLOW && !decisionId.isBlank()) {
                throw new IllegalArgumentException("non-ALLOW decision cannot carry an authority reference");
            }
        }
    }

    /**
     * Request scope assembled by the authenticated HTTP host from its retained workspace selection and a current
     * Shared membership resolution. The principal-only compatibility constructor carries no authorization evidence.
     */
    public record Scope(
            MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal,
            Long identityEpoch,
            String workspaceId,
            String operationScope,
            String membershipRevision,
            Instant checkedAt,
            Instant membershipExpiresAt) {
        public Scope {
            Objects.requireNonNull(principal, "principal");
            if (identityEpoch != null && identityEpoch < 0) {
                throw new IllegalArgumentException("identityEpoch must not be negative");
            }
            workspaceId = optional(workspaceId, "workspaceId");
            operationScope = optional(operationScope, "operationScope");
            membershipRevision = optional(membershipRevision, "membershipRevision");
        }

        /** Missing workspace evidence is preserved as unavailable and can never authorize lifecycle access. */
        public Scope(MediaSourceAuthorizationContracts.AuthenticatedPrincipal principal) {
            this(principal, null, "", "", "", null, null);
        }

        public String tenantId() { return principal.tenantId(); }
        public String principalId() { return principal.principalId(); }

        public boolean hasWorkspaceEvidence() {
            return principal.idpVerified() && identityEpoch != null && identityEpoch >= 0
                    && !workspaceId.isBlank() && !operationScope.isBlank() && !membershipRevision.isBlank()
                    && checkedAt != null && membershipExpiresAt != null;
        }

        public boolean hasCurrentMembership(Operation operation, Instant now) {
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(now, "now");
            return hasWorkspaceEvidence() && operation.membershipScope().equals(operationScope)
                    && !checkedAt.isAfter(now.plusSeconds(5))
                    && !checkedAt.plusSeconds(30).isBefore(now)
                    && membershipExpiresAt.isAfter(now);
        }
    }

    public record FeedRecord(long nativePosition, MediaNativeLifecycleFeedRecord record) {
        public FeedRecord {
            if (nativePosition < 1) throw new IllegalArgumentException("nativePosition must be positive");
            Objects.requireNonNull(record, "record");
        }
    }

    public record FeedPage(List<FeedRecord> records, long checkpointVersion,
                           String nextCursor, String deliveryReceipt) {
        public FeedPage {
            records = List.copyOf(Objects.requireNonNull(records, "records"));
            if (checkpointVersion < 0) throw new IllegalArgumentException("checkpointVersion must not be negative");
            nextCursor = optional(nextCursor, "nextCursor");
            deliveryReceipt = optional(deliveryReceipt, "deliveryReceipt");
            if (records.isEmpty() != deliveryReceipt.isBlank()) {
                throw new IllegalArgumentException("deliveryReceipt is present exactly when the page contains records");
            }
        }
    }

    public record Checkpoint(String consumerGroup, long version, long nativePosition, String cursor) {
        public Checkpoint {
            if (!"media.lifecycle.v1".equals(consumerGroup)) {
                throw new IllegalArgumentException("consumerGroup must be media.lifecycle.v1");
            }
            if (version < 0 || nativePosition < 0) throw new IllegalArgumentException("checkpoint values must not be negative");
            cursor = optional(cursor, "cursor");
            if ((nativePosition == 0) != cursor.isBlank()) {
                throw new IllegalArgumentException("checkpoint cursor must match the initial position");
            }
        }
    }

    public record CheckpointAck(long expectedVersion, String deliveryReceipt) {
        public CheckpointAck {
            if (expectedVersion < 0) throw new IllegalArgumentException("expectedVersion must not be negative");
            deliveryReceipt = required(deliveryReceipt, "deliveryReceipt");
        }
    }

    public record JobReadback(
            String aggregateRef, String jobState, long aggregateVersion, boolean terminal,
            Map<String, Object> transcodeResult) {
        public JobReadback {
            aggregateRef = required(aggregateRef, "aggregateRef");
            jobState = required(jobState, "jobState");
            if (aggregateVersion < 1) throw new IllegalArgumentException("aggregateVersion must be positive");
            transcodeResult = Map.copyOf(transcodeResult == null ? Map.of() : transcodeResult);
        }
        public JobReadback(String aggregateRef, String jobState, long aggregateVersion, boolean terminal) {
            this(aggregateRef, jobState, aggregateVersion, terminal, Map.of());
        }
    }

    public record Authorized<T>(T value, String authorityRef) {
        public Authorized {
            Objects.requireNonNull(value, "value");
            authorityRef = required(authorityRef, "authorityRef");
        }
    }

    public enum Failure { INVALID_REQUEST, NOT_FOUND, FORBIDDEN, RESET_REQUIRED, UNAVAILABLE, CONFLICT }

    public static final class FeedException extends RuntimeException {
        private final Failure failure;
        public FeedException(Failure failure, String message) { super(message); this.failure = failure; }
        public FeedException(Failure failure, String message, Throwable cause) { super(message, cause); this.failure = failure; }
        public Failure failure() { return failure; }
    }

    public interface Policy {
        AuthorizationDecision authorize(Operation operation, Scope scope, String targetScope);
        /** Policy engine configuration and health only; this does not grant a request. */
        default boolean ready() { return true; }
        /** Whether the trusted workspace/membership authorization dependency is available. */
        default boolean workspaceAuthorizationReady() { return false; }
    }

    public interface Store extends AutoCloseable {
        FeedPage pull(Scope scope, int limit, String cursor);
        Checkpoint readCheckpoint(Scope scope);
        Checkpoint acknowledge(Scope scope, CheckpointAck ack);
        /** Resolves an authorized public aggregate alias to the canonical job id; raw ids never leave this port. */
        String resolveTerminalJobPolicyTarget(Scope scope, String aggregateRef);
        JobReadback readTerminalJob(Scope scope, String aggregateRef, String canonicalJobId);
        default boolean ready() { return true; }
        @Override default void close() { }
    }

    /** Provider composition seam. A missing factory leaves the API unavailable. */
    public interface StoreFactory {
        String factoryId();
        Store create(java.util.Map<String, String> environment);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank() || value.length() > MAX_OPAQUE_TOKEN_LENGTH
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(name + " must be bounded and nonblank");
        }
        return value.trim();
    }

    private static String optional(String value, String name) {
        if (value == null || value.isBlank()) return "";
        return required(value, name);
    }
}
